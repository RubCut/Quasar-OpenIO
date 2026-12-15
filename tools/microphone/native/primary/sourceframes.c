#include "sourceframes.h"
#include <string.h>
static uint16_t le16(const uint8_t *p) { return (uint16_t)(p[0] | (p[1]<<8)); }
static uint32_t le32(const uint8_t *p) {
    return (uint32_t)p[0] | (uint32_t)p[1]<<8 | (uint32_t)p[2]<<16 | (uint32_t)p[3]<<24;
}
static uint64_t le64(const uint8_t *p) { return le32(p) | (uint64_t)le32(p+4)<<32; }
void sf_clear(struct sourceframes *s) { memset(s, 0, sizeof(*s)); }
static int fresh(uint64_t t, uint64_t now, uint64_t floor) {
    return t && t >= floor && t <= now && now-t <= SF_AGE_NS;
}
int sf_decode(struct sourceframes *s, const uint8_t *p, size_t size,
              uint64_t now, uint64_t floor) {
    /* Clear payload on every failure while preserving replay tracking. */
    s->count = s->offset = 0;
    memset(s->pcm, 0, sizeof(s->pcm));
    if (size < SF_HEADER || memcmp(p,"QPCM",4) || le16(p+4)!=1 ||
        le16(p+6)!=SF_HEADER || le32(p+12)!=48000 || le16(p+16)!=1 ||
        le16(p+18)!=1 || le32(p+60)!=0) return -1;
    uint32_t flags=le32(p+8), n=le32(p+20);
    uint64_t generation=le64(p+24), sequence=le64(p+32), t=le64(p+40);
    if (n>SF_FRAMES || size!=SF_HEADER+2*n || !generation ||
        (flags & ~255u) || !fresh(t,now,floor)) return -1;
    if (generation<s->generation || (generation == s->generation &&
        (sequence<=s->sequence || t<s->time_ns))) return -1;
    s->generation=generation; s->sequence=sequence; s->time_ns=t;
    s->flags=flags; s->dropped=le64(p+48);
    /* MUTED, UNKNOWN, NO_SOURCE or missing VALID: never emit this payload. */
    if (!n || !(flags&1) || (flags&(2|4|16|64|128))) return 0;
    for (uint32_t i=0;i<n;i++) s->pcm[i]=(int16_t)le16(p+SF_HEADER+2*i);
    s->count=n;
    return 1;
}
size_t sf_take(struct sourceframes *s, int16_t *out, size_t n,
               uint64_t now, uint64_t floor) {
    if (!fresh(s->time_ns,now,floor)) {
        s->count=s->offset=0; memset(s->pcm,0,sizeof(s->pcm)); return 0;
    }
    size_t left=s->count-s->offset;
    if (n>left) n=left;
    memcpy(out,s->pcm+s->offset,2*n);
    memset(s->pcm+s->offset,0,2*n);
    s->offset+=n;
    return n;
}
