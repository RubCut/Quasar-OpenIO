#include "effect_abi.h"
#include "loader.h"
#include "stock_identity.h"
#include <errno.h>
#include <limits.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>

struct mono {
    struct effect_interface_s *interface; /* effect_handle_t indirection, ABI first. */
    atomic_flag busy;
    effect_config_t config;
    bool configured, enabled;
    int32_t io;
};
struct ownership {
    effect_handle_t handle;
    struct mono *local; /* NULL means stock owns the exact returned handle. */
    bool releasing;
    struct ownership *next;
};
static pthread_mutex_t journal_lock=PTHREAD_MUTEX_INITIALIZER;
static struct ownership *journal;
static struct effect_interface_s mono_interface;

static void defaults(struct mono *m) {
    memset(&m->config,0,sizeof(m->config));
    buffer_config_t *in=&m->config.inputCfg,*out=&m->config.outputCfg;
    in->samplingRate=out->samplingRate=48000;
    in->channels=out->channels=INPUT_MONO;
    in->format=out->format=PCM16;
    in->mask=out->mask=EFFECT_CONFIG_ALL;
    in->accessMode=EFFECT_BUFFER_ACCESS_READ;
    out->accessMode=EFFECT_BUFFER_ACCESS_WRITE;
    m->configured=m->enabled=false;
}
static struct mono *context(effect_handle_t h) {
    return h && *h==&mono_interface?(struct mono *)(void *)h:NULL;
}
static bool provider(const buffer_config_t *c) {
    return c->bufferProvider.getBuffer || c->bufferProvider.releaseBuffer || c->bufferProvider.cookie;
}
static int merge(buffer_config_t *dst, const buffer_config_t *src) {
    if (src->mask&~EFFECT_CONFIG_ALL) return -EINVAL;
    if (src->mask&EFFECT_CONFIG_BUFFER) {dst->buffer=src->buffer;dst->bufferProvider=src->bufferProvider;}
    if (src->mask&EFFECT_CONFIG_SMP_RATE) dst->samplingRate=src->samplingRate;
    if (src->mask&EFFECT_CONFIG_CHANNELS) dst->channels=src->channels;
    if (src->mask&EFFECT_CONFIG_FORMAT) dst->format=src->format;
    if (src->mask&EFFECT_CONFIG_ACC_MODE) dst->accessMode=src->accessMode;
    return 0;
}
static int configure(struct mono *m, const effect_config_t *requested) {
    const unsigned required=EFFECT_CONFIG_ALL&~EFFECT_CONFIG_BUFFER;
    if (!m->configured && ((requested->inputCfg.mask&required)!=required ||
                          (requested->outputCfg.mask&required)!=required)) return -EINVAL;
    effect_config_t c=m->config;
    if (merge(&c.inputCfg,&requested->inputCfg) || merge(&c.outputCfg,&requested->outputCfg)) return -EINVAL;
    const buffer_config_t *in=&c.inputCfg,*out=&c.outputCfg;
    if (in->format!=PCM16 || out->format!=PCM16 || in->channels!=out->channels ||
        (in->channels!=INPUT_MONO && in->channels!=INDEX_MONO) ||
        in->samplingRate!=out->samplingRate || (in->samplingRate!=16000 && in->samplingRate!=48000) ||
        in->accessMode!=EFFECT_BUFFER_ACCESS_READ ||
        (out->accessMode!=EFFECT_BUFFER_ACCESS_WRITE && out->accessMode!=EFFECT_BUFFER_ACCESS_ACCUMULATE) ||
        provider(in) || provider(out) ||
        (in->buffer.frameCount && out->buffer.frameCount && in->buffer.frameCount!=out->buffer.frameCount))
        return -EINVAL;
    m->config=c;m->configured=true;
    return 0;
}
static bool status_space(uint32_t *size, void *data) { return size && *size>=sizeof(int32_t) && data; }
static int status_reply(uint32_t *size, void *data, int32_t status) {
    memcpy(data,&status,sizeof(status));*size=sizeof(status);return 0;
}
static int32_t mono_command(effect_handle_t h, uint32_t cmd, uint32_t size, void *data,
                            uint32_t *reply_size, void *reply) {
    struct mono *m=context(h);
    if (!m || atomic_flag_test_and_set_explicit(&m->busy,memory_order_acquire)) return -EINVAL;
    int rc=-EINVAL;
    switch (cmd) {
    case EFFECT_CMD_INIT:
        if (size || !status_space(reply_size,reply)) break;
        defaults(m);rc=status_reply(reply_size,reply,0);break;
    case EFFECT_CMD_SET_CONFIG:
        if (size!=sizeof(effect_config_t) || !data || !status_space(reply_size,reply)) break;
        {effect_config_t c;memcpy(&c,data,sizeof(c));rc=status_reply(reply_size,reply,configure(m,&c));}
        break;
    case EFFECT_CMD_GET_CONFIG:
        if (size || !reply_size || *reply_size<sizeof(m->config) || !reply) break;
        memcpy(reply,&m->config,sizeof(m->config));*reply_size=sizeof(m->config);rc=0;break;
    case EFFECT_CMD_ENABLE:
        if (size || !status_space(reply_size,reply)) break;
        if (!m->configured) rc=status_reply(reply_size,reply,-EINVAL);
        else if (m->enabled) rc=status_reply(reply_size,reply,-ENOSYS);
        else {m->enabled=true;rc=status_reply(reply_size,reply,0);}
        break;
    case EFFECT_CMD_DISABLE:
        if (size || !status_space(reply_size,reply)) break;
        if (!m->enabled) rc=status_reply(reply_size,reply,-ENOSYS);
        else {m->enabled=false;rc=status_reply(reply_size,reply,0);}
        break;
    case EFFECT_CMD_RESET:
        if (size) break;
        /* Stateless passthrough: no audio memory or configuration is altered. */
        if (reply_size) *reply_size=0;
        rc=0;break;
    case EFFECT_CMD_SET_DEVICE:
    case EFFECT_CMD_SET_INPUT_DEVICE:
    case EFFECT_CMD_SET_AUDIO_SOURCE:
    case EFFECT_CMD_SET_AUDIO_MODE:
        if (size!=sizeof(uint32_t) || !data) break;
        /* Framework notifications only, never a HAL/settings/backend call. */
        if (reply_size) *reply_size=0;
        rc=0;break;
    case EFFECT_CMD_SET_CONFIG_REVERSE:
        if (size!=sizeof(effect_config_t) || !data || !status_space(reply_size,reply)) break;
        rc=status_reply(reply_size,reply,-ENOSYS);break;
    case EFFECT_CMD_OFFLOAD:
        if (size!=8 || !data || !status_space(reply_size,reply)) break;
        {uint8_t offload;int32_t io;memcpy(&offload,data,1);memcpy(&io,(uint8_t *)data+4,4);
         rc=status_reply(reply_size,reply,offload || io!=m->io?-ENOSYS:0);}
        break;
    default: break; /* No proprietary params, volume, or reverse backend. */
    }
    atomic_flag_clear_explicit(&m->busy,memory_order_release);
    return rc;
}
static int32_t mono_process(effect_handle_t h, audio_buffer_t *in, audio_buffer_t *out) {
    struct mono *m=context(h);
    if (!m || atomic_flag_test_and_set_explicit(&m->busy,memory_order_acquire)) return -EINVAL;
    int rc=-EINVAL;
    if (!m->configured) goto done;
    if (!in) in=&m->config.inputCfg.buffer;
    if (!out) out=&m->config.outputCfg.buffer;
    if (!in->raw || !out->raw || !in->frameCount || in->frameCount!=out->frameCount ||
        in->frameCount>SIZE_MAX/sizeof(int16_t)) goto done;
    size_t bytes=in->frameCount*sizeof(int16_t);
    uintptr_t a=(uintptr_t)in->raw,b=(uintptr_t)out->raw;
    if ((a|b)&(_Alignof(int16_t)-1) || bytes>UINTPTR_MAX-a || bytes>UINTPTR_MAX-b) goto done;
    bool accumulate=m->config.outputCfg.accessMode==EFFECT_BUFFER_ACCESS_ACCUMULATE;
    /* No partial overlap; accumulating in-place would also corrupt input. */
    if (a==b) {if (accumulate) goto done;}
    else {
        if (a<b+bytes && b<a+bytes) goto done;
        if (!accumulate) memcpy(out->raw,in->raw,bytes);
        else for (size_t i=0;i<in->frameCount;i++) {
            int32_t sample=(int32_t)in->s16[i]+out->s16[i];
            out->s16[i]=(int16_t)(sample>INT16_MAX?INT16_MAX:sample<INT16_MIN?INT16_MIN:sample);
        }
    }
    rc=m->enabled?0:-ENODATA; /* Drain still copies; AF may stop after -ENODATA. */
done:
    atomic_flag_clear_explicit(&m->busy,memory_order_release);
    return rc;
}
static int32_t mono_descriptor(effect_handle_t h, effect_descriptor_t *d) {
    if (!context(h) || !d) return -EINVAL;
    memcpy(d,stock_descriptor_bytes,sizeof(*d));return 0;
}
static struct effect_interface_s mono_interface={mono_process,mono_command,mono_descriptor,NULL};

static int32_t create(const effect_uuid_t *uuid, int32_t session, int32_t io, effect_handle_t *out) {
    const audio_effect_library_t *stock=stock_library();
    if (!stock) return -ENODEV; /* Also required for virtual handles: never fake-all. */
    struct ownership *entry=calloc(1,sizeof(*entry));
    if (!entry) return -ENOMEM;
    if (uuid && !memcmp(uuid,&vqe_uuid,sizeof(*uuid)) && is_verified_virtual(io)) {
        if (!out) {free(entry);return -EINVAL;}
        struct mono *m=calloc(1,sizeof(*m));
        if (!m) {free(entry);return -ENOMEM;}
        m->interface=&mono_interface;m->io=io;
        atomic_flag_clear(&m->busy);defaults(m);
        entry->local=m;*out=(effect_handle_t)(void *)m;
    } else {
        int rc=stock->create_effect(uuid,session,io,out);
        if (rc) {free(entry);return rc;}
        if (!out || !*out) {free(entry);return -ENODEV;}
    }
    entry->handle=*out;
    pthread_mutex_lock(&journal_lock);
    entry->next=journal;journal=entry;
    pthread_mutex_unlock(&journal_lock);
    return 0;
}
static int32_t release(effect_handle_t handle) {
    const audio_effect_library_t *stock=stock_library();
    if (!stock) return -ENODEV;
    pthread_mutex_lock(&journal_lock);
    struct ownership *e=journal;
    while (e && e->handle!=handle) e=e->next;
    if (!e || e->releasing) {pthread_mutex_unlock(&journal_lock);return -EINVAL;}
    e->releasing=true;
    pthread_mutex_unlock(&journal_lock);
    /* No journal/primary locks across vendor code. Local release never reaches stock. */
    int rc=e->local?0:stock->release_effect(handle);
    pthread_mutex_lock(&journal_lock);
    if (!rc) {
        struct ownership **link=&journal;
        while (*link!=e) link=&(*link)->next;
        *link=e->next;
    } else e->releasing=false;
    pthread_mutex_unlock(&journal_lock);
    if (!rc) {free(e->local);free(e);}
    return rc;
}
static int32_t descriptor(const effect_uuid_t *uuid, effect_descriptor_t *out) {
    const audio_effect_library_t *stock=stock_library();
    return stock?stock->get_descriptor(uuid,out):-ENODEV;
}
EXPORT audio_effect_library_t AELI={
    AUDIO_EFFECT_LIBRARY_TAG,EFFECT_LIBRARY_API_VERSION,
    "OpenIO optional virtual-input effect proxy","OpenIO",create,release,descriptor
};
