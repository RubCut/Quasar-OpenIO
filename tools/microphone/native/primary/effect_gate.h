/* Read-only admission into the already loaded canonical effect proxy. */
#ifndef DELIVERY_EFFECT_GATE_H
#define DELIVERY_EFFECT_GATE_H
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <sys/types.h>
#define EFFECT_IDENTITY_FILE "effect.identity"
#define EFFECT_IDENTITY_SIZE 80u
#define EFFECT_CANONICAL_PATH "/vendor/lib/soundfx/libyandexvqe.so"
#define EFFECT_CAPABILITY "openio_mic_effect_can_isolate_v1"
#define EFFECT_LIBRARY_TAG UINT32_C(0x41454c54)
#define EFFECT_LIBRARY_API UINT32_C(0x30000)
/* Only the library header is inspected; these callbacks are never invoked. */
struct delivery_effect_library {
    uint32_t tag,version;
    const char *name,*implementor;
    int32_t (*create)(const void *,int32_t,int32_t,void **);
    int32_t (*release)(void *);
    int32_t (*descriptor)(const void *,void *);
};
#if UINTPTR_MAX == UINT32_MAX
_Static_assert(sizeof(struct delivery_effect_library)==28,"AELI ARM32 ABI");
#endif
struct effect_gate {
    const char *path,*directory;
    uid_t owner;
    pthread_mutex_t lock;
    void *reference;
    int (*query)(int32_t);
};
#define EFFECT_GATE_INITIALIZER(p,d,u) { .path=(p),.directory=(d),.owner=(u),.lock=PTHREAD_MUTEX_INITIALIZER }
/* Caller holds no proxy locks. Successful references live for process lifetime. */
bool effect_can_isolate(struct effect_gate *,int32_t);
#endif
