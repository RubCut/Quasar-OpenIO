#include "mock_api.h"
#include <errno.h>
#include <stdlib.h>
#include <string.h>
static struct mock_stats stats;
struct stock_handle { struct effect_interface_s *interface; };
static int32_t process(effect_handle_t h, audio_buffer_t *in, audio_buffer_t *out) {
    (void)h;(void)in;(void)out;stats.processes++;return 73;
}
static int32_t command(effect_handle_t h, uint32_t cmd, uint32_t size, void *data,
                       uint32_t *reply_size, void *reply) {
    (void)h;(void)size;(void)reply_size;(void)reply;
    stats.commands++;stats.command=cmd;stats.command_data=data;return 74;
}
static int32_t handle_descriptor(effect_handle_t h, effect_descriptor_t *d) {
    (void)h;if (d) memset(d,0x5a,sizeof(*d));return 75;
}
static struct effect_interface_s interface={process,command,handle_descriptor,NULL};
static int32_t create(const effect_uuid_t *uuid, int32_t session, int32_t io, effect_handle_t *out) {
    stats.creates++;stats.uuid_pointer=uuid;stats.out_pointer=out;stats.session=session;stats.io=io;
    if (stats.create_result) return stats.create_result;
    if (!uuid || !out) return -EINVAL;
    struct stock_handle *h=calloc(1,sizeof(*h));
    if (!h) return -ENOMEM;
    h->interface=&interface;*out=(effect_handle_t)(void *)h;stats.handle=*out;return 0;
}
static int32_t release(effect_handle_t h) {
    stats.releases++;stats.handle=h;
    if (stats.release_result) return stats.release_result;
    free(h);return 0;
}
static int32_t descriptor(const effect_uuid_t *uuid, effect_descriptor_t *d) {
    stats.descriptors++;stats.uuid_pointer=uuid;stats.descriptor_pointer=d;
    if (stats.descriptor_result) return stats.descriptor_result;
    if (!uuid || !d) return -EINVAL;
    memset(d,0x6b,sizeof(*d));return 0;
}
EXPORT const struct mock_stats *mock_get_stats(void) { return &stats; }
EXPORT void mock_set_results(int32_t c, int32_t r, int32_t d) {
    stats.create_result=c;stats.release_result=r;stats.descriptor_result=d;
}
#ifdef BAD_ABI
#define MOCK_TAG 0u
#else
#define MOCK_TAG AUDIO_EFFECT_LIBRARY_TAG
#endif
EXPORT audio_effect_library_t AELI={MOCK_TAG,EFFECT_LIBRARY_API_VERSION,"mock","host",create,release,descriptor};
