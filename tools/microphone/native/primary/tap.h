#ifndef DELIVERY_TAP_H
#define DELIVERY_TAP_H
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#define TAP_CAP 4096u
#define TAP_MAX_BLOCK 4096u
#define TAP_STALE_NS UINT64_C(200000000)
struct tap {
    pthread_mutex_t lock;
    atomic_uint epoch;
    atomic_bool blocked;
    unsigned data_epoch;
    size_t front, count;
    uint64_t time_ns;
    int16_t mono[TAP_CAP];
    uint64_t received_ns[TAP_CAP];
};
#define TAP_INITIALIZER { .lock=PTHREAD_MUTEX_INITIALIZER, .epoch=ATOMIC_VAR_INIT(1), \
                          .blocked=ATOMIC_VAR_INIT(true) }
/* Invalidate is bounded and nonblocking, even from the physical read hook. */
void tap_invalidate(struct tap *);
void tap_block(struct tap *,bool);
bool tap_publish(struct tap *,const void *,size_t,unsigned,unsigned,uint64_t);
size_t tap_take(struct tap *,int16_t *,size_t,uint64_t,unsigned *,uint64_t *);
bool tap_current(struct tap *,unsigned,uint64_t);
#endif
