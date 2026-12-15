/* Host-only effect library. Never linked into the Android primary. */
#include "effect_gate.h"
#include <errno.h>
#define EXPORT __attribute__((visibility("default")))
#if !defined(NO_CAPABILITY) && !defined(DEPENDENCY_CAPABILITY)
static int (*primary_query)(int32_t);
static void (*observer)(int32_t);
static int result=1;
EXPORT void delivery_mock_control(int (*query)(int32_t),void (*probe)(int32_t),int value) {
    primary_query=query;observer=probe;result=value;
}
#endif
static int32_t create(const void *u,int32_t session,int32_t io,void **out) {
    (void)u;(void)session;(void)io;(void)out;return -ENOSYS;
}
static int32_t release(void *p) {(void)p;return -ENOSYS;}
static int32_t descriptor(const void *u,void *d) {(void)u;(void)d;return -ENOSYS;}
EXPORT struct delivery_effect_library AELI={
    EFFECT_LIBRARY_TAG,
#ifdef BAD_API
    0,
#else
    EFFECT_LIBRARY_API,
#endif
    "host mock","host mock",create,release,descriptor
};
#if !defined(NO_CAPABILITY) && !defined(DEPENDENCY_CAPABILITY)
EXPORT int openio_mic_effect_can_isolate_v1(int32_t io) {
    if(observer)observer(io);
    if(result!=1)return result;
    return primary_query?primary_query(io):0;
}
#endif
