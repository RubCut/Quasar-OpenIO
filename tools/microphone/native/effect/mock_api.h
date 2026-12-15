#ifndef OPENIO_MOCK_API_H
#define OPENIO_MOCK_API_H
#include "effect_abi.h"
struct mock_stats {
    unsigned creates, releases, descriptors, processes, commands;
    int32_t session, io, create_result, release_result, descriptor_result;
    const effect_uuid_t *uuid_pointer;
    effect_handle_t *out_pointer;
    effect_descriptor_t *descriptor_pointer;
    effect_handle_t handle;
    uint32_t command;
    void *command_data;
};
typedef const struct mock_stats *(*mock_stats_fn)(void);
typedef void (*mock_results_fn)(int32_t, int32_t, int32_t);
#endif
