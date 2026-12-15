#include "effect_abi.h"
#include <stdatomic.h>
static atomic_int current=ATOMIC_VAR_INIT(7001),answer=ATOMIC_VAR_INIT(1);
EXPORT void mock_set_io(int32_t io) { atomic_store(&current,io); }
EXPORT void mock_set_answer(int value) { atomic_store(&answer,value); }
#ifndef NO_GATE_SYMBOL
EXPORT int openio_mic_is_virtual_input(int32_t io) {
    return io>0 && atomic_load(&current)==io?atomic_load(&answer):0;
}
#endif
