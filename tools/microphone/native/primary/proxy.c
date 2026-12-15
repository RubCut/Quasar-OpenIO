#define _GNU_SOURCE
#include "hal_abi.h"
#include "tap.h"
#include "interpose.h"
#include "lease.h"
#include "effect_gate.h"
#ifdef HOST_TEST
#include "hosthooks.h"
#endif
#include <dlfcn.h>
#include <errno.h>
#include <limits.h>
#include <fcntl.h>
#include <linux/input.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <time.h>
#include <unistd.h>

#ifndef DELIVERY_CHANNEL
#define DELIVERY_CHANNEL 0u
#endif
_Static_assert(DELIVERY_CHANNEL<16,"selected physical channel");
_Static_assert(ATOMIC_INT_LOCK_FREE==2 && ATOMIC_BOOL_LOCK_FREE==2,"bounded atomic gate");
#define ARRAY_SIZE(a) (sizeof(a)/sizeof((a)[0]))
#define NS UINT64_C(1000000000)
/* One original built-in owner + one synthetic descriptor. No UID decision is
 * made here: this ABI has no trustworthy client UID argument. */
struct virtual_input {
    struct input api;
    pthread_mutex_t lock;
    uint32_t rate, lost;
    int32_t io, patch;
    atomic_bool active;
    uint64_t deadline, frames, capture_ns;
    int16_t fir[63];
    unsigned fir_pos, phase;
    unsigned fir_epoch;
    bool pending; /* admin: reserved during the effect capability callback. */
};
static pthread_mutex_t admin=PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t gate=PTHREAD_MUTEX_INITIALIZER;
static struct audio_device *device;
static struct audio_device stock;
static struct virtual_input *virtual;
static atomic_int live_virtual_io=ATOMIC_VAR_INIT(-1);
/* Effect proxy ABI v1: no mutex, pointers, UID inference, or framework callback.
 * The caller must resolve this in this exact loaded primary proxy instance. */
__attribute__((visibility("default")))
int openio_mic_is_virtual_input(int32_t io_handle) {
    return io_handle>0 && atomic_load_explicit(&live_virtual_io,memory_order_acquire)==io_handle;
}
static struct { struct input *stream; bool builtin; } delegates[8];
static int32_t stock_patches[32];
/* Retain exact IDs until device close to isolate late callbacks. Android usually
 * assigns increasing handles, but a gap can belong to a stock input or patch.
 * Only accessed under admin, never on the PCM read path. */
struct handle_history { int32_t *ids; size_t count, capacity; };
static struct handle_history virtual_ios, virtual_patches;
static uint32_t next_patch=0x60000001;

static size_t handle_index(const struct handle_history *h,int32_t id) {
    size_t lo=0,hi=h->count;
    while(lo<hi) {
        size_t mid=lo+(hi-lo)/2;
        if(h->ids[mid]<id)lo=mid+1;else hi=mid;
    }
    return lo;
}
static bool remembered(const struct handle_history *h,int32_t id) {
    size_t i=handle_index(h,id);
    return i<h->count && h->ids[i]==id;
}
static int remember(struct handle_history *h,int32_t id) {
    size_t i=handle_index(h,id);
    if(i<h->count && h->ids[i]==id)return -EINVAL;
    if(h->count==h->capacity) {
        if(h->capacity>SIZE_MAX/2/sizeof(*h->ids))return -ENOMEM;
        size_t capacity=h->capacity?2*h->capacity:64;
        int32_t *ids=realloc(h->ids,capacity*sizeof(*ids));
        if(!ids)return -ENOMEM;
        h->ids=ids;h->capacity=capacity;
    }
    if(i<h->count)memmove(h->ids+i+1,h->ids+i,(h->count-i)*sizeof(*h->ids));
    h->ids[i]=id;h->count++;
    return 0;
}
static void clear_history(struct handle_history *h) {
    free(h->ids);*h=(struct handle_history){0};
}
static bool builtin_open, gate_closed;
static uint64_t epoch;
static void *stock_dso; /* Retained for process lifetime: callbacks may be live. */
static struct tap source=TAP_INITIALIZER;
static pcm_reader real_pcm_read;
static struct input *selected;
static ssize_t (*selected_read)(struct input *,void *,size_t);
static int (*selected_standby)(struct stream *);
static _Thread_local struct input *reading;
static _Thread_local bool saw_primary;
static atomic_uintptr_t previous_pcm=ATOMIC_VAR_INIT(0);
static struct lease_gate trial;
static struct effect_gate isolation=EFFECT_GATE_INITIALIZER(EFFECT_CANONICAL_PATH,DELIVERY_LEASE_DIR,0);
#ifdef HOST_TEST
static int mock_switch;
static const char *mock_lease_directory=DELIVERY_LEASE_DIR;
static struct effect_gate *mock_isolation=&isolation;
#else
static int switch_fd=-1;
#endif

static uint64_t now_ns(void) {
    struct timespec t;
    if (clock_gettime(CLOCK_MONOTONIC,&t)) return 0;
    return (uint64_t)t.tv_sec*NS+(uint64_t)t.tv_nsec;
}
static void sleep_until(uint64_t deadline) {
    struct timespec t={(time_t)(deadline/NS),(long)(deadline%NS)};
    while (clock_nanosleep(CLOCK_MONOTONIC,TIMER_ABSTIME,&t,NULL)==EINTR) {}
}
static bool mono_config(const struct audio_config *c) {
    return c && c->format==PCM16 && c->channels==MONO &&
           (c->rate==48000 || c->rate==16000);
}
static struct virtual_input *vi(const struct stream *s) {
    return (struct virtual_input *)(void *)s;
}
static void reset_fir(struct virtual_input *v) {
    memset(v->fir,0,sizeof(v->fir));
    v->fir_pos=v->phase=0;
    v->fir_epoch=atomic_load(&source.epoch);
}
static void reset_queue(struct virtual_input *v) {
    tap_invalidate(&source);reset_fir(v);
}
static uint32_t sample_rate(const struct stream *s) { return vi(s)->rate; }
static uint32_t channels(const struct stream *s) { (void)s; return MONO; }
static uint32_t format(const struct stream *s) { (void)s; return PCM16; }
static int set_rate(struct stream *s, uint32_t r) { return r==vi(s)->rate?0:-EINVAL; }
static int set_format(struct stream *s, uint32_t f) { (void)s; return f==PCM16?0:-EINVAL; }
static uint32_t stream_device(const struct stream *s) { (void)s; return BUILTIN; }
static int set_stream_device(struct stream *s, uint32_t d) {
    (void)s; return d==BUILTIN?0:-EINVAL;
}
static size_t buffer_size(const struct stream *s) { return vi(s)->rate/100*2; }
static int standby(struct stream *s) {
    struct virtual_input *v=vi(s);
    pthread_mutex_lock(&v->lock);
    reset_queue(v); v->deadline=0;
    pthread_mutex_unlock(&v->lock);
    return 0;
}
static int stream_dump(const struct stream *s, int fd) { (void)s;(void)fd;return 0; }
static int effect(const struct stream *s, void *e) { (void)s;(void)e;return -ENOSYS; }
static int gain_set(struct input *s,float x) { (void)s;return x==1.0f?0:-ENOSYS; }
static int active_mics(const struct input *s,void *p,size_t *n) {
    (void)s;(void)p; if(n)*n=0; return -ENOSYS;
}
/* Descriptive AudioFlinger notifications carry no permission or routing
 * authority. This mono input has no track-specific hardware configuration. */
static void sink_metadata(struct input *s,const struct sink_metadata *metadata) {
    (void)s;(void)metadata;
}
static int stream_parameters(struct stream *s,const char *kv) {
    (void)s;
    if (!kv) return -EINVAL;
    char *copy=strdup(kv), *save=NULL;
    if (!copy) return -ENOMEM;
    int rc=0;
    for(char *t=strtok_r(copy,";",&save);t;t=strtok_r(NULL,";",&save)) {
        char *eq=strchr(t,'=');
        if(!eq) { rc=-EINVAL;break; }
        *eq++=0; char *end=NULL; errno=0;
        unsigned long x=strtoul(eq,&end,0);
        if(errno || !*eq || *end || x>UINT32_MAX ||
           (strcmp(t,"routing") && strcmp(t,"input_source")) ||
           (!strcmp(t,"routing") && x!=BUILTIN && x!=0) ||
           (!strcmp(t,"input_source") && x!=1)) { rc=-EINVAL;break; }
    }
    free(copy); return rc;
}
static char *stream_get_parameters(const struct stream *s,const char *keys) {
    (void)s;(void)keys;
    /* Static profile: no dynamic probing or hardware parameter queries. */
    return strdup("");
}
/* Caller holds gate. Drain event transitions as well as sampling current state:
 * mute->unmute between two reads must invalidate audio queued before mute. */
static int hardware_gate(void) {
#ifdef HOST_TEST
    return mock_switch;
#else
    if(switch_fd<0) {
        int fd=open("/dev/input/event0",O_RDONLY|O_NONBLOCK|O_CLOEXEC|O_NOFOLLOW);
        unsigned long bits=0;struct stat st;
        if(fd<0)return -1;
        if(fstat(fd,&st) || !S_ISCHR(st.st_mode) || major(st.st_rdev)!=13 ||
           ioctl(fd,EVIOCGBIT(EV_SW,sizeof(bits)),&bits)<0 || !(bits&(1ul<<14))) {
            close(fd);return -1;
        }
        switch_fd=fd;tap_invalidate(&source);
    }
    for(unsigned i=0;i<32;i++) {
        struct input_event e[16];ssize_t n=read(switch_fd,e,sizeof(e));
        if(n<0 && errno==EAGAIN)break;
        if(n<0 && errno==EINTR)continue;
        if(n<=0 || n%(ssize_t)sizeof(e[0]))goto bad;
        for(size_t j=0;j<(size_t)n/sizeof(e[0]);j++)
            if((e[j].type==EV_SW && e[j].code==14) ||
               (e[j].type==EV_SYN && e[j].code==SYN_DROPPED))tap_invalidate(&source);
        if(i==31)goto bad;
    }
    unsigned long bits=0;
    if(ioctl(switch_fd,EVIOCGSW(sizeof(bits)),&bits)<0)goto bad;
    return (int)((bits>>14)&1ul);
bad:
    close(switch_fd);switch_fd=-1;return -1;
#endif
}
static bool allow_delivery(void) {
    bool changed=false;
    bool leased=lease_check(&trial,now_ns(),&changed);
    if(changed)tap_invalidate(&source);
    bool muted=true;
    bool allow=leased && !gate_closed && stock.get_mic_mute &&
        !stock.get_mic_mute(device,&muted) && !muted && hardware_gate()==0;
    tap_block(&source,!allow);
    return allow;
}
/* Only dereference private layout while inside the known stock stream's read
 * callback on the same thread. open/close never creates a second physical owner. */
static uintptr_t private_pcm(struct input *s) {
    uintptr_t p=0;
#ifdef HOST_TEST
    p=(uintptr_t)((struct mock_input *)s)->pcm;
#else
    memcpy(&p,(uint8_t *)s+0x8c,4);
#endif
    return p;
}
static int pcm_read_hook(void *pcm,void *buffer,unsigned bytes) {
    int entry_errno=errno;
    unsigned stamp=atomic_load(&source.epoch);
    bool candidate=reading && reading==selected && private_pcm(reading)==(uintptr_t)pcm;
    if(candidate && atomic_exchange(&previous_pcm,(uintptr_t)pcm)!=(uintptr_t)pcm) {
        tap_invalidate(&source);stamp=atomic_load(&source.epoch);
    }
    errno=entry_errno;
    int rc=real_pcm_read(pcm,buffer,bytes);
    int saved_errno=errno;
    if(candidate) {
        saw_primary=true;
        uint32_t cfg[5];
#ifdef HOST_TEST
        memcpy(cfg,((struct mock_input *)reading)->config,sizeof(cfg));
#else
        memcpy(cfg,(uint8_t *)reading+0x64,sizeof(cfg));
#endif
        if(rc || !bytes || bytes%32 || cfg[0]!=16 || cfg[1]!=48000 || cfg[4]!=0 ||
           private_pcm(reading)!=(uintptr_t)pcm ||
           !tap_publish(&source,buffer,bytes/32,DELIVERY_CHANNEL,stamp,now_ns()))
            tap_invalidate(&source);
    }
    errno=saved_errno;return rc;
}
static ssize_t stock_read_wrapper(struct input *s,void *buffer,size_t bytes) {
    int saved_errno=errno;
    /* A physical producer remains active between virtual AudioRecord sessions.
     * Observe renewals there too: otherwise a fresh same-generation lease is
     * rejected against the expired snapshot from the previous virtual read. */
    pthread_mutex_lock(&gate);
    (void)allow_delivery();
    pthread_mutex_unlock(&gate);
    struct input *parent=reading;bool parent_seen=saw_primary;
    reading=s;saw_primary=false;
    errno=saved_errno;
    ssize_t rc=selected_read(s,buffer,bytes);
    saved_errno=errno;
    if(!saw_primary || rc<0)tap_invalidate(&source);
    reading=parent;saw_primary=parent_seen;
    errno=saved_errno;return rc;
}
static int stock_standby_wrapper(struct stream *s) {
    tap_invalidate(&source);
    int rc=selected_standby(s);int saved_errno=errno;
    previous_pcm=0;tap_invalidate(&source);errno=saved_errno;return rc;
}
/* Generated offline: 63-tap windowed-sinc, 7kHz cutoff at 48kHz, Q30.
 * Only needed for mono16 HAL capability implied by the shared rate list.
 * Default MIC16 still follows the vendor remote route upstream. */
#include "fir_coeffs.h"
static bool decimate(struct virtual_input *v,int16_t in,int16_t *out) {
    v->fir[v->fir_pos]=in;
    v->fir_pos=(v->fir_pos+1)%63;
    if(++v->phase<3) return false;
    v->phase=0;
    int64_t acc=0;
    for(unsigned j=0;j<63;j++) acc+=(int64_t)fir_coeffs[j]*v->fir[(v->fir_pos+62-j)%63];
    int64_t x=acc/INT64_C(1073741824);
    if(x>INT16_MAX)x=INT16_MAX;
    if(x<INT16_MIN)x=INT16_MIN;
    *out=(int16_t)x;return true;
}
static ssize_t input_read(struct input *s,void *buffer,size_t bytes) {
    struct virtual_input *v=(struct virtual_input *)s;
    if(!buffer || bytes%2 || bytes>v->rate/10*2) return -EINVAL;
    if(!bytes) return 0;
    pthread_mutex_lock(&v->lock);
    memset(buffer,0,bytes);
    uint64_t begin=now_ns(), duration=(bytes/2)*NS/v->rate;
    if(!begin) { pthread_mutex_unlock(&v->lock);return -EIO; }
    if(v->deadline<begin || v->deadline>begin+NS/10) v->deadline=begin;
    v->deadline+=duration;
    pthread_mutex_lock(&gate);
    uint64_t stamp=epoch;
    bool allowed=allow_delivery() && atomic_load(&v->active);
    unsigned tap_epoch=atomic_load(&source.epoch);
    pthread_mutex_unlock(&gate);
    int16_t temp[4800]; /* max 100ms at 48k; caller is untouched until gate check */
    size_t done=0, want=bytes/2;
    uint64_t oldest=0;
    bool complete=allowed;
    while(allowed && done<want) {
        int16_t samples[480];
        size_t need=v->rate==48000?want-done:3*(want-done);
        if(need>480) need=480;
        unsigned block_epoch;
        uint64_t block_time;
        size_t n=tap_take(&source,samples,need,now_ns(),&block_epoch,&block_time);
        if(n && (!oldest || block_time<oldest))oldest=block_time;
        if(block_epoch!=tap_epoch) {
            complete=false;memset(samples,0,sizeof(samples));break;
        }
        if(v->fir_epoch!=block_epoch) {
            memset(v->fir,0,sizeof(v->fir));v->fir_pos=v->phase=0;
            v->fir_epoch=block_epoch;
        }
        if(!n) {
            uint64_t now=now_ns();
            if(!now || now>=v->deadline) {complete=false;break;}
            sleep_until(now+((v->deadline-now<1000000)?v->deadline-now:1000000));
            continue;
        }
        for(size_t j=0;j<n;j++) {
            if(v->rate==48000) temp[done++]=samples[j];
            else if(decimate(v,samples[j],&temp[done])) done++;
        }
        memset(samples,0,sizeof(samples));
    }
    sleep_until(v->deadline);
    pthread_mutex_lock(&gate);
    bool unmuted=allow_delivery();
    uint64_t delivery_time=now_ns();
    allowed=complete && done==want && stamp==epoch && unmuted &&
            atomic_load(&v->active) && oldest && delivery_time>=oldest &&
            delivery_time-oldest<=TAP_STALE_NS && tap_current(&source,tap_epoch,delivery_time);
    if(allowed) memcpy(buffer,temp,bytes);
    /* pcm_read errors invalidate without waiting for this consumer's lock. */
    if(tap_epoch!=atomic_load(&source.epoch)) {memset(buffer,0,bytes);allowed=false;}
    pthread_mutex_unlock(&gate);
    /* Empty reads must not invalidate every in-flight 64ms physical read.
     * Gate/error/lifecycle paths already invalidate their source generation. */
    if(!allowed) { reset_fir(v);v->lost+=(uint32_t)want; }
    memset(temp,0,sizeof(temp));
    v->frames+=want;v->capture_ns=now_ns();
    pthread_mutex_unlock(&v->lock);
    return (ssize_t)bytes;
}
static uint32_t lost(struct input *s) {
    struct virtual_input *v=(struct virtual_input *)s;
    pthread_mutex_lock(&v->lock);uint32_t n=v->lost;v->lost=0;
    pthread_mutex_unlock(&v->lock);return n;
}
static int position(const struct input *s,int64_t *frames,int64_t *time) {
    struct virtual_input *v=(struct virtual_input *)(void *)s;
    if(!frames || !time)return -EINVAL;
    pthread_mutex_lock(&v->lock);
    *frames=(int64_t)v->frames;*time=(int64_t)v->capture_ns;
    pthread_mutex_unlock(&v->lock);return 0;
}
static size_t input_size(const struct audio_device *d,const struct audio_config *c) {
    return mono_config(c)?c->rate/100*2:stock.get_input_buffer_size(d,c);
}
static int input_open(struct audio_device *d,int32_t io,uint32_t dev,
                       struct audio_config *c,struct input **out,uint32_t flags,
                       const char *address,int32_t input_source) {
    if(!out || !c)return -EINVAL;
    *out=NULL;
    pthread_mutex_lock(&admin);
    int rc=-EINVAL;
    if(dev==BUILTIN && mono_config(c)) {
        if(io<=0 || input_source!=1 || flags || (address && *address)) goto end;
        if(virtual) {rc=-EBUSY;goto end;}
        if(remembered(&virtual_ios,io))goto end;
        struct virtual_input *v=calloc(1,sizeof(*v));
        if(!v) {rc=-ENOMEM;goto end;}
        v->rate=c->rate;v->io=io;v->pending=true;atomic_init(&v->active,false);
        if(pthread_mutex_init(&v->lock,NULL)) {free(v);rc=-ENOMEM;goto end;}
        v->api=(struct input){.common={
            .get_sample_rate=sample_rate,.set_sample_rate=set_rate,
            .get_buffer_size=buffer_size,.get_channels=channels,.get_format=format,
            .set_format=set_format,.standby=standby,.dump=stream_dump,
            .get_device=stream_device,.set_device=set_stream_device,
            .set_parameters=stream_parameters,.get_parameters=stream_get_parameters,
            .add_audio_effect=effect,.remove_audio_effect=effect},
            .set_gain=gain_set,.read=input_read,.get_input_frames_lost=lost,
            .get_capture_position=position,
            .start=NULL,.stop=NULL,.create_mmap_buffer=NULL,.get_mmap_position=NULL,
            .get_active_microphones=active_mics,.update_sink_metadata=sink_metadata};
        reset_queue(v);
        pthread_mutex_lock(&gate);(void)allow_delivery();pthread_mutex_unlock(&gate);
        virtual=v; /* Pins the device: close/another virtual open see pending. */
        atomic_store_explicit(&live_virtual_io,io,memory_order_release);
        pthread_mutex_unlock(&admin);
        /* NOLOAD, identity checks and capability reentry all run without admin,
         * gate, stream or tap locks. No framework ownership exists until commit. */
#ifdef HOST_TEST
        bool isolated=effect_can_isolate(mock_isolation,io);
#else
        bool isolated=effect_can_isolate(&isolation,io);
#endif
        pthread_mutex_lock(&admin);
        rc=isolated && device==d && virtual==v && v->pending ? remember(&virtual_ios,io) : -ENODEV;
        if(rc) {
            atomic_store_explicit(&live_virtual_io,-1,memory_order_release);
            if(virtual==v)virtual=NULL;
            reset_queue(v);pthread_mutex_destroy(&v->lock);free(v);
            goto end;
        }
        v->pending=false;
        *out=&v->api;rc=0;goto end;
    }
    /* With maxActive=2, never let another built-in descriptor own physical IO.
     * In particular unsupported mono cannot fall through to stock open. */
    if(dev==BUILTIN && (c->channels!=INDEX16 || builtin_open)) {rc=-EBUSY;goto end;}
    size_t slot;
    for(slot=0;slot<ARRAY_SIZE(delegates) && delegates[slot].stream;slot++) {}
    if(slot==ARRAY_SIZE(delegates)) {rc=-ENOSPC;goto end;}
    rc=stock.open_input_stream(d,io,dev,c,out,flags,address,input_source);
    if(!rc && *out) {
        delegates[slot].stream=*out;delegates[slot].builtin=dev==BUILTIN;
        if(dev==BUILTIN) {
            builtin_open=true;
            if(c->channels==INDEX16 && c->rate==48000 && c->format==PCM16 &&
               (*out)->read && (*out)->common.standby) {
                selected=*out;selected_read=selected->read;
                selected_standby=selected->common.standby;previous_pcm=0;
                tap_invalidate(&source);
                selected->read=stock_read_wrapper;
                selected->common.standby=stock_standby_wrapper;
            }
        }
    } else if(!rc)rc=-EIO;
end:
    pthread_mutex_unlock(&admin);return rc;
}
static void input_close(struct audio_device *d,struct input *s) {
    pthread_mutex_lock(&admin);
    if(virtual && s==&virtual->api) {
        if(virtual->pending) {pthread_mutex_unlock(&admin);return;}
        atomic_store_explicit(&live_virtual_io,-1,memory_order_release);
        atomic_store(&virtual->active,false);
        struct virtual_input *v=virtual;
        pthread_mutex_lock(&v->lock);reset_queue(v);pthread_mutex_unlock(&v->lock);
        pthread_mutex_destroy(&v->lock);virtual=NULL;free(v);
    } else {
        for(size_t i=0;i<ARRAY_SIZE(delegates);i++) if(delegates[i].stream==s) {
            if(s==selected) {
                tap_invalidate(&source);
                s->read=selected_read;s->common.standby=selected_standby;
                selected=NULL;previous_pcm=0;
            }
            stock.close_input_stream(d,s);
            if(delegates[i].builtin)builtin_open=false;
            memset(&delegates[i],0,sizeof(delegates[i]));break;
        }
    }
    pthread_mutex_unlock(&admin);
}
static int mute_set(struct audio_device *d,bool muted) {
    /* No virtual read takes admin. Never hold gate while taking v->lock. */
    pthread_mutex_lock(&admin);
    pthread_mutex_lock(&gate);
    gate_closed=true;epoch++;tap_block(&source,true);tap_invalidate(&source);
    pthread_mutex_unlock(&gate);
    int rc=stock.set_mic_mute(d,muted);
    if(virtual) {
        pthread_mutex_lock(&virtual->lock);reset_queue(virtual);
        pthread_mutex_unlock(&virtual->lock);
    }
    pthread_mutex_lock(&gate);
    bool actual=true;
    gate_closed=rc || !stock.get_mic_mute || stock.get_mic_mute(d,&actual) || actual;
    epoch++;tap_invalidate(&source);
    if(!gate_closed)(void)allow_delivery();
    pthread_mutex_unlock(&gate);
    pthread_mutex_unlock(&admin);return rc;
}
static bool virtual_sink(const struct port_config *p) {
    return virtual && !virtual->pending && p->type==2 && p->role==2 && p->ext.mix.handle==virtual->io;
}
static bool known_virtual_io(const struct port_config *p) {
    if(p->type!=2)return false;
    if(virtual && virtual->pending && p->ext.mix.handle==virtual->io)return true;
    return remembered(&virtual_ios,p->ext.mix.handle);
}
static bool known_virtual_patch(int32_t h) {
    return remembered(&virtual_patches,h);
}
static int patch_create(struct audio_device *d,unsigned ns,const struct port_config *src,
                         unsigned nt,const struct port_config *dst,int32_t *handle) {
    if(!handle || (ns && !src) || (nt && !dst))return -EINVAL;
    pthread_mutex_lock(&admin);
    int rc=-EINVAL;
    bool touches=false;
    for(unsigned i=0;i<nt;i++)if(known_virtual_io(&dst[i]))touches=true;
    for(unsigned i=0;i<ns;i++)if(known_virtual_io(&src[i]))touches=true;
    if(known_virtual_patch(*handle))touches=true;
    if(touches) {
        if(ns!=1 || nt!=1 || !virtual_sink(dst) || src->type!=1 || src->role!=1 ||
           src->ext.device.type!=BUILTIN ||
           /* Pinned API28 Built-In Mic descriptor carries "bottom" in patches.
            * Compare through its NUL within address[32]; stream open stays empty. */
           (src->ext.device.address[0] &&
            memcmp(src->ext.device.address,"bottom",sizeof("bottom"))) ||
           (*handle && *handle!=virtual->patch)) goto end;
        if(!virtual->patch) {
            uint32_t p=next_patch;
            for(size_t i=0;i<ARRAY_SIZE(stock_patches);i++)
                if(p<=INT32_MAX && stock_patches[i]==(int32_t)p) {p++;i=(size_t)-1;}
            if(p>INT32_MAX) {rc=-ENOSPC;goto end;}
            rc=remember(&virtual_patches,(int32_t)p);
            if(rc)goto end;
            next_patch=p+1;virtual->patch=(int32_t)p;
        }
        pthread_mutex_lock(&virtual->lock);
        reset_queue(virtual);atomic_store(&virtual->active,true);
        pthread_mutex_unlock(&virtual->lock);
        *handle=virtual->patch;rc=0;
    } else {
        size_t slot=ARRAY_SIZE(stock_patches);
        if(*handle)for(size_t i=0;i<ARRAY_SIZE(stock_patches);i++)
            if(stock_patches[i]==*handle) {slot=i;break;}
        if(slot==ARRAY_SIZE(stock_patches))for(size_t i=0;i<ARRAY_SIZE(stock_patches);i++)
            if(!stock_patches[i]) {slot=i;break;}
        if(slot==ARRAY_SIZE(stock_patches)) {rc=-ENOSPC;goto end;}
        rc=stock.create_audio_patch(d,ns,src,nt,dst,handle);
        if(!rc) {
            if(known_virtual_patch(*handle)) {
                stock.release_audio_patch(d,*handle);*handle=0;rc=-EIO;
            } else stock_patches[slot]=*handle;
        }
    }
end:
    pthread_mutex_unlock(&admin);return rc;
}
static int patch_release(struct audio_device *d,int32_t handle) {
    pthread_mutex_lock(&admin);
    int rc=0;
    if(known_virtual_patch(handle)) {
        if(virtual && handle==virtual->patch) {
            virtual->patch=0;
            atomic_store(&virtual->active,false);
            pthread_mutex_lock(&virtual->lock);reset_queue(virtual);
            pthread_mutex_unlock(&virtual->lock);
        }
    } else {
        rc=stock.release_audio_patch(d,handle);
        if(!rc)for(size_t i=0;i<ARRAY_SIZE(stock_patches);i++)
            if(stock_patches[i]==handle)stock_patches[i]=0;
    }
    pthread_mutex_unlock(&admin);return rc;
}
static int port_set(struct audio_device *d,const struct port_config *p) {
    if(!p)return -EINVAL;
    pthread_mutex_lock(&admin);
    int rc=known_virtual_io(p)?-ENOSYS:stock.set_audio_port_config(d,p);
    pthread_mutex_unlock(&admin);return rc;
}
static int device_close(struct hw_device *d) {
    pthread_mutex_lock(&admin);
    if(virtual || builtin_open) {pthread_mutex_unlock(&admin);return -EBUSY;}
    for(size_t i=0;i<ARRAY_SIZE(delegates);i++)if(delegates[i].stream) {
        pthread_mutex_unlock(&admin);return -EBUSY;
    }
    device->common.close=stock.common.close;
    device->open_input_stream=stock.open_input_stream;
    device->close_input_stream=stock.close_input_stream;
    device->get_input_buffer_size=stock.get_input_buffer_size;
    device->set_mic_mute=stock.set_mic_mute;
    device->create_audio_patch=stock.create_audio_patch;
    device->release_audio_patch=stock.release_audio_patch;
    device->set_audio_port_config=stock.set_audio_port_config;
    tap_block(&source,true);tap_invalidate(&source);
#ifndef HOST_TEST
    if(switch_fd>=0)close(switch_fd);
    switch_fd=-1;
#endif
    int rc=stock.common.close(d);device=NULL;
    clear_history(&virtual_ios);clear_history(&virtual_patches);
    pthread_mutex_unlock(&admin);return rc;
}
/* Called before returning device to service, never on an already live device. */
static int attach(struct audio_device *d) {
    if(device)return -EBUSY;
    if(!d || d->common.tag!=HW_DEVICE_TAG || d->common.version!=0x300 ||
       !d->common.close || !d->open_input_stream || !d->close_input_stream ||
       !d->get_input_buffer_size || !d->set_mic_mute || !d->get_mic_mute ||
       !d->create_audio_patch || !d->release_audio_patch || !d->set_audio_port_config)
        return -EINVAL;
    stock=*d;device=d;
    memset(delegates,0,sizeof(delegates));memset(stock_patches,0,sizeof(stock_patches));
    next_patch=0x60000001;
    builtin_open=false;gate_closed=false;epoch=0;selected=NULL;previous_pcm=0;
#ifdef HOST_TEST
    (void)lease_init(&trial,mock_lease_directory,geteuid());
#else
    (void)lease_init(&trial,DELIVERY_LEASE_DIR,0);
#endif
    atomic_store_explicit(&live_virtual_io,-1,memory_order_release);
    tap_block(&source,true);tap_invalidate(&source);
    d->common.close=device_close;d->open_input_stream=input_open;
    d->close_input_stream=input_close;d->get_input_buffer_size=input_size;
    d->set_mic_mute=mute_set;d->create_audio_patch=patch_create;
    d->release_audio_patch=patch_release;d->set_audio_port_config=port_set;
    return 0;
}
static int module_open(const struct hw_module *m,const char *id,struct hw_device **out) {
    (void)m;
    if(!id || strcmp(id,"audio_hw_if") || !out)return -EINVAL;
    *out=NULL;
    pthread_mutex_lock(&admin);
    if(device) {pthread_mutex_unlock(&admin);return -EBUSY;}
    int rc;
    if(!stock_dso) {
        rc=load_stock_hal(&stock_dso);
        if(rc) {pthread_mutex_unlock(&admin);return rc;}
        if(stock_dso) {
            rc=install_pcm_hook(stock_dso,pcm_read_hook,&real_pcm_read);
            if(rc) {dlclose(stock_dso);stock_dso=NULL;pthread_mutex_unlock(&admin);return rc;}
        }
    }
    if(!stock_dso) {pthread_mutex_unlock(&admin);return -ENOENT;}
    const struct hw_module *original=dlsym(stock_dso,"HMI");
    rc=-EINVAL;
    if(original && original->tag==HW_MODULE_TAG && original->id &&
       !strcmp(original->id,"audio") && original->methods && original->methods->open) {
        rc=original->methods->open(original,id,out);
        if(!rc) {
            rc=attach((struct audio_device *)*out);
            if(rc && *out && (*out)->close) {(*out)->close(*out);*out=NULL;}
        }
    }
    pthread_mutex_unlock(&admin);return rc;
}
static struct hw_methods methods={module_open};
__attribute__((visibility("default"))) struct hw_module HMI={
    .tag=HW_MODULE_TAG,.module_api_version=1,.hal_api_version=0,
    .id="audio",.name="Copy delivery primary proxy (offline prototype)",
    .author="Local offline prototype",.methods=&methods
};
#ifdef HOST_TEST
int delivery_attach(struct audio_device *d) {return attach(d);}
void delivery_test_reader(pcm_reader p) {real_pcm_read=p;}
void delivery_test_lease_directory(const char *p) {mock_lease_directory=p;}
void delivery_test_effect_gate(struct effect_gate *g) {mock_isolation=g;}
int delivery_test_pcm(void *p,void *b,unsigned n) {return pcm_read_hook(p,b,n);}
void delivery_test_switch(int state) {
    pthread_mutex_lock(&gate);
    if(mock_switch!=state)tap_invalidate(&source);
    mock_switch=state;
    pthread_mutex_unlock(&gate);
}
void delivery_test_invalidate(void) {tap_invalidate(&source);}
unsigned delivery_test_epoch(void) {return atomic_load(&source.epoch);}
#endif
