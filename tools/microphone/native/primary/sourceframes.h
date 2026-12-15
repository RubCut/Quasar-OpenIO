#ifndef DELIVERY_SOURCEFRAMES_H
#define DELIVERY_SOURCEFRAMES_H
#include <stddef.h>
#include <stdint.h>
#define SF_HEADER 64u
#define SF_FRAMES 480u
#define SF_MAX (SF_HEADER + 2 * SF_FRAMES)
#define SF_AGE_NS UINT64_C(30000000)
#define SF_SOCKET "quasar.mic.shared.v1"
struct sourceframes {
    uint64_t generation, sequence, time_ns, dropped;
    uint32_t flags;
    size_t count, offset;
    int16_t pcm[SF_FRAMES];
};
void sf_clear(struct sourceframes *);
/* 1 = fresh unmuted PCM; 0 = valid gated packet; -1 = malformed/stale/replay.
 * Does not reinterpret VALID as proof of low-level hardware success. */
int sf_decode(struct sourceframes *, const uint8_t *, size_t, uint64_t, uint64_t);
size_t sf_take(struct sourceframes *, int16_t *, size_t, uint64_t, uint64_t);
#endif
