#include "hal_abi.h"

#if UINTPTR_MAX != UINT32_MAX
#error "this regression must be compiled for the target ARM32 ABI"
#endif

_Static_assert(offsetof(struct stream, get_device) == 0x20, "HAL get_device slot");
_Static_assert(offsetof(struct stream, set_device) == 0x24, "HAL set_device slot");
_Static_assert(offsetof(struct input, read) == 0x3c, "actual legacy audio HAL read callback slot");
_Static_assert(offsetof(struct input, get_input_frames_lost) == 0x40, "HAL lost-frames slot");
_Static_assert(offsetof(struct input, get_capture_position) == 0x44, "HAL capture-position slot");
_Static_assert(offsetof(struct input, get_active_microphones) == 0x58, "HAL active microphones slot");
_Static_assert(offsetof(struct input, update_sink_metadata) == 0x5c, "HAL metadata slot");
_Static_assert(sizeof(struct input) == 0x60, "complete input table before private state");
