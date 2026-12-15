#define _GNU_SOURCE
#include "loader.h"
#include "capability_abi.h"
#include "identity.h"
#ifdef HOST_TEST
#include "host_policy.h"
#else
#include "runtime_policy.h"
#include <android/dlext.h>
#endif
#include <dlfcn.h>
#include <pthread.h>
#include <stdio.h>
#include <unistd.h>

static pthread_once_t stock_once=PTHREAD_ONCE_INIT;
static const audio_effect_library_t *original;
static void *stock_ref;
static int stock_fd=-1;
static void load_stock(void) {
    int fd=identity_sealed_copy(STOCK_PATH,&stock_expected,STOCK_LOAD_NAME);
    if (fd<0) return;
#ifdef HOST_TEST
    char name[64];snprintf(name,sizeof(name),"/proc/self/fd/%d",fd);
    void *ref=dlopen(name,RTLD_NOW|RTLD_LOCAL);
#else
    android_dlextinfo ext={
        .flags=ANDROID_DLEXT_USE_LIBRARY_FD,.library_fd=fd
    };
    /* Unique request name avoids the outer libyandexvqe.so SONAME lookup.
     * Existing namespace only: no private namespace API or USE_NAMESPACE. */
    void *ref=android_dlopen_ext(STOCK_LOAD_NAME,RTLD_NOW|RTLD_LOCAL,&ext);
#endif
    if (!ref) {close(fd);return;}
    audio_effect_library_t *a=dlsym(ref,"AELI");
    if (!identity_loaded(a,NULL,&stock_expected) || a->tag!=AUDIO_EFFECT_LIBRARY_TAG ||
        a->version!=EFFECT_LIBRARY_API_VERSION ||
        !identity_same_image(a,(const void *)a->create_effect) ||
        !identity_same_image(a,(const void *)a->release_effect) ||
        !identity_same_image(a,(const void *)a->get_descriptor)) {
        dlclose(ref);close(fd);return;
    }
    stock_ref=ref; /* Retain the exact original while callbacks/handles may exist. */
    stock_fd=fd; /* Keep the sealed backing store and its unique host fd path alive. */
    original=a;
}
const audio_effect_library_t *stock_library(void) {
    pthread_once(&stock_once,load_stock);
    return stock_ref && stock_fd>=0?original:NULL;
}

#if GATE_TRUSTED
static pthread_mutex_t gate_lock=PTHREAD_MUTEX_INITIALIZER;
static void *gate_ref;
static int (*gate_query)(int32_t);
#endif
int is_verified_virtual(int32_t io_handle) {
    if (io_handle<=0) return 0;
#if GATE_TRUSTED
    pthread_mutex_lock(&gate_lock);
    if (!gate_ref) {
        /* NOLOAD is essential: never create a primary HAL instance for discovery. */
        void *ref=dlopen(PRIMARY_PATH,RTLD_NOW|RTLD_LOCAL|RTLD_NOLOAD);
        if (ref) {
            void *symbol=dlsym(ref,"openio_mic_is_virtual_input");
            int fd=identity_open(PRIMARY_PATH,&gate_expected);
            if (fd>=0 && identity_loaded(symbol,PRIMARY_PATH,&gate_expected)) {
                gate_ref=ref;
                gate_query=(int (*)(int32_t))symbol;
            } else dlclose(ref);
            if (fd>=0) close(fd);
        }
    }
    int (*query)(int32_t)=gate_query;
    pthread_mutex_unlock(&gate_lock);
    /* Contract v1: a single atomic read in the retained exact primary instance. */
    return query && query(io_handle)==1;
#else
    return 0;
#endif
}

EXPORT int openio_mic_effect_can_isolate_v1(int32_t io) {
    return is_verified_virtual(io);
}
