#include "tap.h"
#include <string.h>
static void clear(struct tap *t) {
    memset(t->mono,0,sizeof(t->mono));t->front=t->count=0;t->time_ns=0;
    memset(t->received_ns,0,sizeof(t->received_ns));
    t->data_epoch=atomic_load(&t->epoch);
}
void tap_invalidate(struct tap *t) {
    atomic_fetch_add(&t->epoch,1);
    if(!pthread_mutex_trylock(&t->lock)) {clear(t);pthread_mutex_unlock(&t->lock);}
}
void tap_block(struct tap *t,bool blocked) {
    if(atomic_exchange(&t->blocked,blocked)!=blocked)tap_invalidate(t);
}
bool tap_publish(struct tap *t,const void *raw,size_t frames,unsigned channel,
                 unsigned epoch,uint64_t now) {
    if(!raw || !frames || frames>TAP_MAX_BLOCK || channel>=16 || !now ||
       atomic_load(&t->blocked) || epoch!=atomic_load(&t->epoch))return false;
    if(pthread_mutex_trylock(&t->lock)) {tap_invalidate(t);return false;}
    bool ok=false;
    if(atomic_load(&t->blocked) || epoch!=atomic_load(&t->epoch))goto end;
    if(t->data_epoch!=epoch)clear(t);
    if(t->count+frames>TAP_MAX_BLOCK) {
        /* Slow consumer loses its whole old queue; no stale catch-up playback. */
        unsigned expected=epoch;
        if(!atomic_compare_exchange_strong(&t->epoch,&expected,epoch+1))goto end;
        epoch++;clear(t);
    }
    const uint8_t *p=raw;
    for(size_t i=0;i<frames;i++) {
        size_t offset=(16*i+channel)*2;
        size_t at=(t->front+t->count+i)%TAP_CAP;
        t->mono[at]=
            (int16_t)((uint16_t)p[offset] | (uint16_t)p[offset+1]<<8);
        t->received_ns[at]=now;
    }
    t->count+=frames;t->time_ns=now;t->data_epoch=epoch;
    ok=!atomic_load(&t->blocked) && epoch==atomic_load(&t->epoch);
    if(!ok)clear(t);
end:
    pthread_mutex_unlock(&t->lock);return ok;
}
size_t tap_take(struct tap *t,int16_t *out,size_t n,uint64_t now,unsigned *epoch,uint64_t *oldest) {
    pthread_mutex_lock(&t->lock);
    *epoch=atomic_load(&t->epoch);
    if(atomic_load(&t->blocked) || t->data_epoch!=*epoch || !t->time_ns ||
       now<t->time_ns || now-t->time_ns>TAP_STALE_NS ||
       (t->count && (now<t->received_ns[t->front] ||
                    now-t->received_ns[t->front]>TAP_STALE_NS))) {
        if(t->count)atomic_fetch_add(&t->epoch,1);
        clear(t);*epoch=atomic_load(&t->epoch);
    }
    if(n>t->count)n=t->count;
    if(oldest)*oldest=n?t->received_ns[t->front]:0;
    for(size_t i=0;i<n;i++) {
        out[i]=t->mono[t->front];t->mono[t->front]=0;t->received_ns[t->front]=0;
        t->front=(t->front+1)%TAP_CAP;
    }
    t->count-=n;
    pthread_mutex_unlock(&t->lock);return n;
}
bool tap_current(struct tap *t,unsigned epoch,uint64_t now) {
    pthread_mutex_lock(&t->lock);
    bool ok=!atomic_load(&t->blocked) && epoch==atomic_load(&t->epoch) &&
        t->data_epoch==epoch && t->time_ns && now>=t->time_ns && now-t->time_ns<=TAP_STALE_NS;
    pthread_mutex_unlock(&t->lock);return ok;
}
