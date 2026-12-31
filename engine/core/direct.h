#ifndef HENGEVM_DIRECT_H
#define HENGEVM_DIRECT_H

#include <stdint.h>

#include "machine.h"

/* Direct execution (HV_DIRECT): a guest process's EL0 code runs untranslated on the host CPU, at its own addresses, with
   the host's MMU in place of the software TLB. See direct.c. */

extern int hv_direct; /* 0: off, 1: every process that can, 2: only busy ones */

/* Guest RAM must be a shared mapping of ram_fd at offset 0 (m->main_ram). 0: ready. */
int hv_direct_init(HvMachine *m, int ram_fd);
/* The threads that run guest CPUs, number slot of nthreads: each calls this first, on a stack from hv_direct_stack (page
   aligned; NULL: any will do), and all come back when the copies of the process are made. */
void *hv_direct_stack(size_t size);
void hv_direct_start(int nthreads, int slot);
/* The guest is done, every CPU at home: the copies end. */
void hv_direct_end(void);
/* From time to time, in the first process: are the copies there? */
void hv_direct_watch(void);
/* exit_req is set: make a program that runs untranslated leave, too. */
void hv_direct_kick(HvCpu *cpu);
/* Would the dispatcher run what comes next directly? Cheap: called at every return to EL0. */
int hv_direct_wants(HvCpu *cpu);
/* An exception from EL0: how long the process ran (HV_DIRECT=2 picks the busiest). */
void hv_direct_ran(HvCpu *cpu);
/* Runs EL0 code from cpu->pc on until something comes up. */
enum { HV_DIRECT_KICK, HV_DIRECT_INSN, HV_DIRECT_EXC, HV_DIRECT_ABORT, HV_DIRECT_NO };
int hv_direct_run(HvCpu *cpu);

/* The guest's page tables changed (a TLBI just done), a page is about to hold code / its code changed. */
void hv_direct_tlbi(HvCpu *cpu, uint32_t op1, uint32_t crm, uint32_t op2, uint64_t xt);
void hv_direct_protect(HvRam *ram, uint64_t pg);
void hv_direct_code_changed(HvRam *ram, uint64_t pg);
void hv_direct_drop_all(void);
void hv_direct_check_all(void); /* what still agrees with the page tables stays */
void hv_direct_high(HvCpu *cpu); /* cpu->high_ttbr0 is not 0: that process has memory where a program cannot run directly */
int hv_direct_away(void); /* this thread is not in the first process */
int hv_direct_knob(const char *name, int v); /* a setting of the running machine; 0: not one */
void hv_direct_stats(void);
/* The i-th copy's process, 0: there is none (its page faults are not in ours: android/host/balloon_auto.c). */
int hv_direct_pid(int i);
/* The threads of the copies, at most max: they run the guest's CPUs as much as the first process's own. */
int hv_direct_tids(int32_t *out, int max);
/* Back into the process it all started in. */
void hv_direct_home(void);

#endif
