/* The Mac's cold memory goes to compressed swap in small steps, by the app itself (ram_tidy.c). */
#ifndef HENGE_ANDROID_RAM_TIDY_H
#define HENGE_ANDROID_RAM_TIDY_H

#include <stddef.h>
#include <stdint.h>

/* Memory to look through, before the start. `twin`: the same memory mapped a second time, or NULL. */
void hv_ram_tidy_add(void *base, void *twin, uint64_t bytes);
/* Starts the thread once, if this Android lets an app do it. 1: it runs. */
int hv_ram_tidy_start(void);
/* MB moved so far, and whether it runs at all. */
uint64_t hv_ram_tidy_moved_mb(void);
int hv_ram_tidy_on(void);

#endif
