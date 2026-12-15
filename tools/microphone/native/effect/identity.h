#ifndef OPENIO_IDENTITY_H
#define OPENIO_IDENTITY_H
#include <stddef.h>
#include <stdint.h>
struct identity {
    size_t size;
    unsigned elf_class, machine;
    const char *sha256, *build_id;
};
/* Returns an open descriptor for the verified inode, or a negative errno. */
int identity_open(const char *path, const struct identity *expected);
/* Copies one verified snapshot into an immutable memfd; returns fd or -errno. */
int identity_sealed_copy(const char *path, const struct identity *expected, const char *name);
/* Verifies the defining loaded image. NULL path permits the linker's memfd name. */
int identity_loaded(const void *symbol, const char *path, const struct identity *expected);
int identity_same_image(const void *a, const void *b);
void identity_sha256(const uint8_t *data, size_t size, char out[65]);
#endif
