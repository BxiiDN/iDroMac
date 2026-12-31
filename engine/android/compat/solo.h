/* solo.h - what the engine needs from the C library, without the C library (solo.c). */
#ifndef HENGEVM_SOLO_H
#define HENGEVM_SOLO_H

#include <stddef.h>
#include <stdint.h>

/* Of one thread of the first process, wherever it is at the moment. */
#define HV_NVAR 64
typedef struct HvThread {
    int here;            /* the process it runs in: 0 the first (direct.c) */
    int err;             /* errno in the others */
    uint32_t used;       /* of small */
    void *var[HV_NVAR];  /* its thread-local variables */
    uint8_t small[12288] __attribute__((aligned(16)));
} HvThread;

/* Bionic's slot 2 is free for applications. */
#define HV_TP_SLOT 2
#define HV_TP_BYTES 512 /* a stand-in for the C library's block in the other processes; the thread pointer is its middle */
static inline void **hv_tp(void) {
    void **t;
    __asm__ volatile("mrs %0, tpidr_el0" : "=r"(t));
    return t;
}
HvThread *hv_me_new(void);
static inline HvThread *hv_me(void) {
    HvThread *t = hv_tp()[HV_TP_SLOT];
    return __builtin_expect(t != NULL, 1) ? t : hv_me_new();
}

/* A pointer to something of the C library, as a copy of the process has it: whoever goes there comes to direct.c's signal
   handler, and from there home. */
#define HV_NOT_HERE (1ull << 47)

#endif
