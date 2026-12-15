/* Detect capability accidentally resolved from a dependency instead of AELI. */
#include <stdint.h>
__attribute__((visibility("default"))) int openio_mic_effect_can_isolate_v1(int32_t io) {
    return io>0;
}
