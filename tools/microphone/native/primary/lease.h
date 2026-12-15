#ifndef DELIVERY_LEASE_H
#define DELIVERY_LEASE_H
#include <stdbool.h>
#include <stdint.h>
#include <sys/types.h>
#define DELIVERY_LEASE_DIR "/data/vendor/openio-mic-trial"
#define DELIVERY_LEASE_FILE "source.lease"
#define DELIVERY_LEASE_SIZE 64u
#define DELIVERY_LEASE_MAX_NS UINT64_C(5000000000)
struct lease_gate {
    const char *directory;
    uid_t owner;
    uint32_t pid;
    uint8_t boot[16];
    uint64_t start_ticks, generation, issued_ns, expires_ns;
    bool initialized, allowed;
};
/* Files are read only. Caller serializes checks; errors always close the gate. */
int lease_init(struct lease_gate *,const char *,uid_t);
bool lease_check(struct lease_gate *,uint64_t,bool *);
#endif
