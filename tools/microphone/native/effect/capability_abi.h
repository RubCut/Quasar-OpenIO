#ifndef OPENIO_EFFECT_CAPABILITY_ABI_H
#define OPENIO_EFFECT_CAPABILITY_ABI_H
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
/* Exactly 1: this effect's verified primary gate currently classifies io as
 * virtual. All other cases return 0. Does not initialize stock or call AELI.
 * Discovery may take a mutex, read identity files and retain a NOLOAD ref.
 * ABI version is encoded in the symbol name; no function table or handshake. */
typedef int (*openio_mic_effect_can_isolate_v1_fn)(int32_t io);
int openio_mic_effect_can_isolate_v1(int32_t io);
#ifdef __cplusplus
}
#endif
#endif
