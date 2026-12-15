#ifndef DELIVERY_INTERPOSE_H
#define DELIVERY_INTERPOSE_H
#include <stdint.h>
typedef int (*pcm_reader)(void *,void *,unsigned);
#define PRIMARY_STOCK_PATH "/data/vendor/openio-mic-trial/audio.primary.stock.so"
#define PRIMARY_STOCK_NAME "openio-primary-stock-921.so"
#define PRIMARY_STOCK_SIZE 305556u
int load_stock_hal(void **);
int install_pcm_hook(void *,pcm_reader,pcm_reader *);
/* Used only before any device is returned; installation is process lifetime. */
#endif
