/* Mock private layout is intentionally different from ARM32 vendor layout. */
#ifndef DELIVERY_HOSTHOOKS_H
#define DELIVERY_HOSTHOOKS_H
#include "hal_abi.h"
#include "interpose.h"
#include "effect_gate.h"
struct mock_input { struct input api; uint32_t config[5]; void *pcm; };
int delivery_attach(struct audio_device *);
void delivery_test_reader(pcm_reader);
void delivery_test_lease_directory(const char *);
void delivery_test_effect_gate(struct effect_gate *);
int delivery_test_pcm(void *,void *,unsigned);
void delivery_test_switch(int);
void delivery_test_invalidate(void);
unsigned delivery_test_epoch(void);
#endif
