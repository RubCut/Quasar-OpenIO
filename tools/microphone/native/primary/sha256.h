/* Local snapshot of the shared agent's SHA256 utility; no helper runtime. */
#ifndef QMS_SHA256_H
#define QMS_SHA256_H
#include <stddef.h>
#include <stdint.h>
struct qms_sha256 { uint32_t h[8]; uint64_t bytes; uint8_t block[64]; size_t used; };
void qms_sha_init(struct qms_sha256 *);
void qms_sha_update(struct qms_sha256 *,const void *,size_t);
void qms_sha_final(struct qms_sha256 *,uint8_t[32]);
#endif
