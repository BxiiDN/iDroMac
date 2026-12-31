/* shmem.h - the engine's memory, shared with copies of its process (direct.c, "spaces"). */
#ifndef HENGEVM_SHMEM_H
#define HENGEVM_SHMEM_H

#include <pthread.h>
#include <stddef.h>
#include <stdint.h>

/* Direct execution is wanted (HV_DIRECT) and this process's variables are shared memory: whatever the guest's CPUs use must
   be, too. Asked before the machine is made. Always 0 where there is no direct execution. */
int hv_share_on(void);

/* Zeroed memory that every copy sees at the same address; plain calloc/free when !hv_share_on(). */
void *hv_shared_calloc(size_t n, size_t size);
void hv_shared_free(void *p);
int hv_in_shared(const void *p);

/* Mutexes and conditions between processes, too. */
void hv_mutex_init(pthread_mutex_t *m, int recursive);
void hv_cond_init(pthread_cond_t *c);

/* What a copy keeps of its first process's addresses in the guest's ranges: this program or library, the C library, the
   dynamic linker (it finds thread-local variables), the vDSO. */
#define HV_SHARE_AT 0x2400000000ull /* see codekeep.h for the others */
#define HV_SHARE_SIZE (8ull << 30)

#endif
