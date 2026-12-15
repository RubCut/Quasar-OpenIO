/* Minimal legacy audio HAL ABI, for the inspected ARM32 device only.
 * No NDK private headers are available offline. Offsets below are checked
 * against actual callback stores; opaque types are never allocated here. */
#ifndef DELIVERY_HAL_ABI_H
#define DELIVERY_HAL_ABI_H
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

#define HW_MODULE_TAG UINT32_C(0x48574d54)
#define HW_DEVICE_TAG UINT32_C(0x48574454)
#define BUILTIN UINT32_C(0x80000004)
#define MONO UINT32_C(0x10)
#define INDEX16 UINT32_C(0x8000ffff)
#define PCM16 1u
struct hw_module;
struct hw_device;
struct audio_device;
struct input;
struct stream;
struct mmap_buffer_info;
struct mmap_position;
struct record_track_metadata;
struct sink_metadata { size_t track_count; struct record_track_metadata *tracks; };
struct audio_config { uint32_t rate, channels, format; }; /* prefix only */
struct hw_methods {
    int (*open)(const struct hw_module *, const char *, struct hw_device **);
};
struct hw_module {
    uint32_t tag;
    uint16_t module_api_version, hal_api_version;
    const char *id, *name, *author;
    struct hw_methods *methods;
    void *dso;
#if UINTPTR_MAX == UINT32_MAX
    uint32_t reserved[25];
#else
    uint64_t reserved[25];
#endif
};
struct hw_device {
    uint32_t tag, version;
    struct hw_module *module;
#if UINTPTR_MAX == UINT32_MAX
    uint32_t reserved[12];
#else
    uint64_t reserved[12];
#endif
    int (*close)(struct hw_device *);
};
struct stream {
    uint32_t (*get_sample_rate)(const struct stream *);
    int (*set_sample_rate)(struct stream *, uint32_t);
    size_t (*get_buffer_size)(const struct stream *);
    uint32_t (*get_channels)(const struct stream *);
    uint32_t (*get_format)(const struct stream *);
    int (*set_format)(struct stream *, uint32_t);
    int (*standby)(struct stream *);
    int (*dump)(const struct stream *, int);
    uint32_t (*get_device)(const struct stream *);
    int (*set_device)(struct stream *, uint32_t);
    int (*set_parameters)(struct stream *, const char *);
    char *(*get_parameters)(const struct stream *, const char *);
    int (*add_audio_effect)(const struct stream *, void *);
    int (*remove_audio_effect)(const struct stream *, void *);
};
struct input {
    struct stream common;
    int (*set_gain)(struct input *, float);
    ssize_t (*read)(struct input *, void *, size_t);
    uint32_t (*get_input_frames_lost)(struct input *);
    int (*get_capture_position)(const struct input *, int64_t *, int64_t *);
    int (*start)(const struct input *);
    int (*stop)(const struct input *);
    int (*create_mmap_buffer)(const struct input *, int32_t, struct mmap_buffer_info *);
    int (*get_mmap_position)(const struct input *, struct mmap_position *);
    int (*get_active_microphones)(const struct input *, void *, size_t *);
    void (*update_sink_metadata)(struct input *, const struct sink_metadata *);
};
/* audio_port_config ARM32 layout, verified by vendor patch callback accesses.
 * Fixed-width fields have the same layout for host tests. */
struct port_config {
    int32_t id, role, type;
    uint32_t config_mask, sample_rate, channel_mask, format;
    struct { int32_t index; uint32_t mode, mask; int32_t values[32];
             uint32_t ramp_ms; } gain;
    union {
        struct { int32_t module; uint32_t type; char address[32]; } device;
        struct { int32_t module, handle, usecase; } mix;
        int32_t session;
    } ext;
};
struct audio_device {
    struct hw_device common;
    uint32_t (*get_supported_devices)(const struct audio_device *);
    int (*init_check)(const struct audio_device *);
    int (*set_voice_volume)(struct audio_device *, float);
    int (*set_master_volume)(struct audio_device *, float);
    int (*get_master_volume)(struct audio_device *, float *);
    int (*set_mode)(struct audio_device *, int32_t);
    int (*set_mic_mute)(struct audio_device *, bool);
    int (*get_mic_mute)(const struct audio_device *, bool *);
    int (*set_parameters)(struct audio_device *, const char *);
    char *(*get_parameters)(const struct audio_device *, const char *);
    size_t (*get_input_buffer_size)(const struct audio_device *, const struct audio_config *);
    int (*open_output_stream)(struct audio_device *, int32_t, uint32_t, uint32_t,
                              struct audio_config *, void **, const char *);
    void (*close_output_stream)(struct audio_device *, void *);
    int (*open_input_stream)(struct audio_device *, int32_t, uint32_t,
                            struct audio_config *, struct input **, uint32_t,
                            const char *, int32_t);
    void (*close_input_stream)(struct audio_device *, struct input *);
    int (*get_microphones)(const struct audio_device *, void *, size_t *);
    int (*dump)(const struct audio_device *, int);
    int (*set_master_mute)(struct audio_device *, bool);
    int (*get_master_mute)(struct audio_device *, bool *);
    int (*create_audio_patch)(struct audio_device *, unsigned, const struct port_config *,
                              unsigned, const struct port_config *, int32_t *);
    int (*release_audio_patch)(struct audio_device *, int32_t);
    int (*get_audio_port)(struct audio_device *, void *);
    int (*set_audio_port_config)(struct audio_device *, const struct port_config *);
};
_Static_assert(sizeof(struct port_config) == 212, "audio_port_config ABI");
_Static_assert(offsetof(struct port_config, ext) == 172, "audio_port_config.ext ABI");
#if UINTPTR_MAX == UINT32_MAX
_Static_assert(sizeof(struct hw_module) == 128, "hw_module ABI");
_Static_assert(sizeof(struct hw_device) == 64, "hw_device ABI");
_Static_assert(offsetof(struct audio_device, set_mic_mute) == 0x58, "mute ABI");
_Static_assert(offsetof(struct audio_device, open_input_stream) == 0x74, "input ABI");
_Static_assert(offsetof(struct audio_device, get_microphones) == 0x7c, "microphones ABI");
_Static_assert(offsetof(struct audio_device, create_audio_patch) == 0x8c, "patch ABI");
_Static_assert(offsetof(struct audio_device, release_audio_patch) == 0x90, "release ABI");
_Static_assert(offsetof(struct audio_device, set_audio_port_config) == 0x98, "setport ABI");
_Static_assert(sizeof(struct audio_device)==0x9c,"device table ABI");
    _Static_assert(offsetof(struct stream, get_device) == 0x20, "stream.get_device ABI");
    _Static_assert(offsetof(struct stream, set_device) == 0x24, "stream.set_device ABI");
    _Static_assert(offsetof(struct stream, set_parameters) == 0x28, "stream.set_parameters ABI");
    _Static_assert(offsetof(struct input, set_gain) == 0x38, "input.set_gain ABI");
    _Static_assert(offsetof(struct input, read) == 0x3c, "input.read ABI");
    _Static_assert(offsetof(struct input, get_input_frames_lost) == 0x40, "input.lost ABI");
    _Static_assert(offsetof(struct input, get_capture_position) == 0x44, "input.position ABI");
    _Static_assert(offsetof(struct input, start) == 0x48, "input.start ABI");
    _Static_assert(offsetof(struct input, stop) == 0x4c, "input.stop ABI");
    _Static_assert(offsetof(struct input, create_mmap_buffer) == 0x50, "input.mmap buffer ABI");
    _Static_assert(offsetof(struct input, get_mmap_position) == 0x54, "input.mmap position ABI");
    _Static_assert(offsetof(struct input, get_active_microphones) == 0x58, "input.microphones ABI");
    _Static_assert(offsetof(struct input, update_sink_metadata) == 0x5c, "input.metadata ABI");
    _Static_assert(sizeof(struct input) == 0x60, "complete API28 input table ABI");
#endif
#endif
