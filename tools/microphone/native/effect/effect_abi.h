/* Minimal C ABI from Android 9 r61 hardware/system audio_effect.h.
 * Full upstream sources and licenses are retained in references/. */
#ifndef OPENIO_EFFECT_ABI_H
#define OPENIO_EFFECT_ABI_H
#include <stddef.h>
#include <stdint.h>

typedef struct {
    uint32_t timeLow;
    uint16_t timeMid, timeHiAndVersion, clockSeq;
    uint8_t node[6];
} effect_uuid_t;
typedef struct {
    effect_uuid_t type, uuid;
    uint32_t apiVersion, flags;
    uint16_t cpuLoad, memoryUsage;
    char name[64], implementor[64];
} effect_descriptor_t;
typedef struct {
    size_t frameCount;
    union { void *raw; float *f32; int32_t *s32; int16_t *s16; uint8_t *u8; };
} audio_buffer_t;
typedef int32_t (*buffer_function_t)(void *, audio_buffer_t *);
typedef struct {
    buffer_function_t getBuffer, releaseBuffer;
    void *cookie;
} buffer_provider_t;
typedef struct {
    audio_buffer_t buffer;
    uint32_t samplingRate, channels;
    buffer_provider_t bufferProvider;
    uint8_t format, accessMode;
    uint16_t mask;
} buffer_config_t;
typedef struct { buffer_config_t inputCfg, outputCfg; } effect_config_t;
struct effect_interface_s;
typedef struct effect_interface_s **effect_handle_t;
struct effect_interface_s {
    int32_t (*process)(effect_handle_t, audio_buffer_t *, audio_buffer_t *);
    int32_t (*command)(effect_handle_t, uint32_t, uint32_t, void *, uint32_t *, void *);
    int32_t (*get_descriptor)(effect_handle_t, effect_descriptor_t *);
    int32_t (*process_reverse)(effect_handle_t, audio_buffer_t *, audio_buffer_t *);
};
typedef struct {
    uint32_t tag, version;
    const char *name, *implementor;
    int32_t (*create_effect)(const effect_uuid_t *, int32_t, int32_t, effect_handle_t *);
    int32_t (*release_effect)(effect_handle_t);
    int32_t (*get_descriptor)(const effect_uuid_t *, effect_descriptor_t *);
} audio_effect_library_t;
enum {
    EFFECT_CMD_INIT, EFFECT_CMD_SET_CONFIG, EFFECT_CMD_RESET, EFFECT_CMD_ENABLE,
    EFFECT_CMD_DISABLE, EFFECT_CMD_SET_PARAM, EFFECT_CMD_SET_PARAM_DEFERRED,
    EFFECT_CMD_SET_PARAM_COMMIT, EFFECT_CMD_GET_PARAM, EFFECT_CMD_SET_DEVICE,
    EFFECT_CMD_SET_VOLUME, EFFECT_CMD_SET_AUDIO_MODE, EFFECT_CMD_SET_CONFIG_REVERSE,
    EFFECT_CMD_SET_INPUT_DEVICE, EFFECT_CMD_GET_CONFIG, EFFECT_CMD_GET_CONFIG_REVERSE,
    EFFECT_CMD_GET_FEATURE_SUPPORTED_CONFIGS, EFFECT_CMD_GET_FEATURE_CONFIG,
    EFFECT_CMD_SET_FEATURE_CONFIG, EFFECT_CMD_SET_AUDIO_SOURCE, EFFECT_CMD_OFFLOAD
};
enum { EFFECT_BUFFER_ACCESS_WRITE, EFFECT_BUFFER_ACCESS_READ, EFFECT_BUFFER_ACCESS_ACCUMULATE };
enum {
    EFFECT_CONFIG_BUFFER=1, EFFECT_CONFIG_SMP_RATE=2, EFFECT_CONFIG_CHANNELS=4,
    EFFECT_CONFIG_FORMAT=8, EFFECT_CONFIG_ACC_MODE=16, EFFECT_CONFIG_ALL=31
};
#define AUDIO_EFFECT_LIBRARY_TAG UINT32_C(0x41454c54)
#define EFFECT_LIBRARY_API_VERSION UINT32_C(0x30000)
#define PCM16 1u
#define INPUT_MONO 0x10u
#define INDEX_MONO UINT32_C(0x80000001)
#define EXPORT __attribute__((visibility("default")))
static const effect_uuid_t vqe_uuid = {
    0x37800c12, 0xba40, 0x11ec, 0x8422, {0x02,0x42,0xac,0x12,0x00,0x02}
};
_Static_assert(sizeof(effect_uuid_t)==16, "UUID ABI");
_Static_assert(sizeof(effect_descriptor_t)==172, "descriptor ABI");
_Static_assert(offsetof(effect_descriptor_t, name)==44, "descriptor strings");
#if UINTPTR_MAX == UINT32_MAX
_Static_assert(sizeof(audio_effect_library_t)==28, "actual stock AELI ABI");
_Static_assert(offsetof(audio_effect_library_t, create_effect)==16, "AELI callbacks");
_Static_assert(sizeof(struct effect_interface_s)==16, "effect interface ABI");
_Static_assert(sizeof(audio_buffer_t)==8, "audio buffer ABI");
_Static_assert(sizeof(buffer_config_t)==32, "buffer config ABI");
_Static_assert(offsetof(buffer_config_t, format)==28, "format byte ABI");
_Static_assert(sizeof(effect_config_t)==64, "effect config ABI");
#endif
#endif
