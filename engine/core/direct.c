/* Direct execution: EL0 code of busy guest processes runs untranslated.

   The guest and the host are the same architecture, so a program's instructions can simply run, at the addresses they were
   linked for, if the memory there is what the guest's page tables say. Guest RAM is a file in memory (memfd); each guest page
   the program touches is mapped from it at its guest address with the rights of its PTE. The host's MMU then does what
   the software TLB does for translated code. Everything else stays translated: the kernel, and the other processes.

   What makes a program leave: an instruction that is not plain at EL0 (SVC, a read of the counter or of a thread
   register: rewritten in a private copy of its page), a page that is not there (SIGSEGV: mapped if the guest has it,
   else the guest's abort), a kick (a signal).

   Spaces. One host address space holds one guest process, and it needs [4 GB, 64 GB) and [448 GB, 512 GB) for it, where
   Android puts its libraries and heaps. So there are copies of our process (fork) that have given up everything there
   (settle): macOS keeps [64 GB, 448 GB) out of every program's map (its "GPU carveout"), and all that the engine needs lies
   in that, this library too. What it needs of the C library is android/compat/solo.c; when it calls anything else of it,
   the thread goes back to the first process for that by itself (hv_direct_on_signal). All the engine's own memory is shared between them (shmem.c), and a guest CPU is one
   thread in each: all but one of them sleep, and it goes from one to the other (hop) when it is about to run another
   process's program. The kernel's code, translated, runs in whichever it is in. Devices and the GPU live in the first
   process: hv_dev_lock and MMIO go back there.

   The mappings are a TLB in all but name: a TLBI takes away what it names, and one for everything compares what was mapped
   with the tables and takes away what no longer agrees (macOS 27 asks for hundreds a second). Only a process itself can
   unmap its pages: what another takes away is noted, whoever runs in there is made to leave (evict), and the unmapping is
   done before a program runs there again (catch_up).

   Locks, in this order: tr_mu (dispatch.c), code_mu, prot_mu (machine.c), a space's mu. claim_mu, then a space's mu. Nobody
   waits for a CPU while holding a space's mu; a CPU in a signal handler counts as having left (away), so one that waits
   there for a lock keeps nobody waiting. */
#include "direct.h"

#include <errno.h>
#include <fcntl.h>
#include <link.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/auxv.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <ucontext.h>
#include <unistd.h>

#include "codekeep.h"
#include "dispatch.h"
#include "exception.h"
#include "memop.h"
#include "mmu.h"
#include "shmem.h"
#include "sysreg.h"
#if defined(__linux__) && defined(__aarch64__)
#include "../android/compat/android_host.h"
#include "../android/compat/solo.h"
extern uint64_t hv_android_cnt_mult; /* android/compat: 24 MHz / the host's counter, 32.32 */
#endif

int hv_direct;

#if defined(__linux__) && defined(__aarch64__)

#define PG 16384ull
#define NPTE 2048u
#define RSHIFT 25 /* 32 MB: what one level 3 table maps */
#define NREG (1u << (39 - RSHIFT))
#define OA 0x0000ffffffffc000ull
#define M_R 1u
#define M_W 2u
#define M_X 4u
#define KICK SIGURG
#define TRAP_INSN 0xd420ba20u /* brk #0x5d1: a rewritten instruction; what it was is still in guest RAM */
#define NOP_INSN 0xd503201fu

struct Frame;
typedef struct Region {
    uint64_t l3;        /* the guest's table (PA); 0: not known */
    uint32_t tab;       /* what the tables above it take away: bits 0..1 APTable, 2 UXNTable */
    uint32_t n;         /* pages mapped */
    uint32_t lo, hi;    /* they lie in [lo, hi) */
    int listed;         /* it is in live[] */
    uint64_t there[NPTE / 64]; /* where the address space has something, wanted or not: only that needs unmapping */
    uint64_t has[NPTE / 64]; /* which are mapped, .. */
    uint64_t pte[NPTE]; /* .. and the PTE each was mapped for. Not in has[] and not 0: a ghost, see drop() */
    uint8_t st[NPTE];   /* M_*; not mapped: why it went, << 4 (HV_STATS) */
    uint32_t ghosts;    /* how many */
} Region;

static HvMachine *mach;
static int ram_fd, copy_fd;
static uint8_t *copies;       /* rewritten pages, as mapped from copy_fd */
static uint32_t ncopies, max_copies, *copy_free, ncopy_free;
static uint32_t *page_copy;   /* per RAM page: 0 not looked at, 1 runs as it is, else its copy + 2 */
static pthread_mutex_t code_mu, claim_mu; /* page_copy and the copies; who has which space */

#define NSPACE 32
#define NPEND 4096
#define SIGSTACK (128u << 10) /* also in host/enter.S */
typedef struct Space {
    uint64_t owner;           /* TTBR0_EL1 (table and ASID), 0: none */
    uint32_t running;         /* threads (bits) that run its program, or are about to: it stays the owner's */
    uint32_t want, done;      /* TLBIs for everything there were, and changes of the owner, and up to which it was compared: before running */
    uint32_t full, fdone;     /* of them the TLBIs: after those a table is compared even if it is the same one (macOS's shared region is the same tables in every process) */
    uint32_t npend;           /* pages taken away that are still mapped: before a program runs again they are unmapped, or mapped as the guest's tables have them now */
    int ended;                /* the owner's ASID was flushed: mostly its end, so the first to go */
    int high;                 /* the owner may not run here: is_high(). 2: look again */
    uint8_t why;              /* .. why pages are being taken away (gone[]) */
    int ready, at_once;       /* .. at_once: unmapped where they are taken away, for a program of this process may be running on another CPU */
    pthread_mutex_t mu;       /* what follows */
    struct Pend { uint64_t va; uint32_t n, renew; } pend[NPEND + 1];
    uint64_t compared;        /* the owner it was compared for last */
    int renew;                /* what is taken away now is likely there again at once, only changed */
    Region *reg[NREG];
    uint16_t live[NREG];      /* the regions with pages, for the comparisons */
    uint32_t nlive, nmapped;
    uint32_t *rev;            /* per RAM page: the VA page it is mapped at + 1, 0 nowhere, ~0 at several */
    int pid;
    struct Twin { int rd, wr, tid, space, slot; uint8_t *stack, *sigstack; uint64_t tp; struct Frame *fr; HvCpu *cpu; int no_kicks, awake; } t[HV_MAX_CPUS]; /* its threads: the pipe each waits on, .. no_kicks: they are blocked */
} Space;
static Space *spaces;         /* 0: the first process, which never holds a guest's pages */
static int nspaces = 20;
static int nuse;             /* of them get programs (testing: HV_DIRECT_USE) */
static int around = 4;
static int remap;            /* pages the last owner had where the next one has others: mapped at once, not when it comes there (HV_DIRECT_REMAP) */

/* A thread that runs guest CPUs, in all the processes. */
static struct Slot {
    uint64_t sp;              /* while it is on its way: its registers are there */
    int to;                   /* .. to this space */
    HvThread *me;
} slots[HV_MAX_CPUS];
static int nslots, arrived, forked, nready;

static struct { uint64_t runs, pst[2][2], all[2][2], segv, maps, mapped, unmaps, traps, insn, svc, mrs, kicks, switches, compares, dropped, copies, scans, hops, homes, aborts, evicts, again, kept, gates, xread, opened, high, called, raced, whole, ahead, renewed, by[8], gone[9][2], t_run, t_fault, t_hop, t_catch, t_tlbi, t_evict, t_code, t_claim, t_map, t_unmap; } st;
#define COUNT(x, n) __atomic_fetch_add(&st.x, (uint64_t)(n), __ATOMIC_RELAXED)
static uint64_t now(void) {
    uint64_t t;
    __asm__ volatile("mrs %0, cntvct_el0" : "=r"(t));
    return t;
}

typedef struct Frame { /* the kernel's struct rt_sigframe */
    siginfo_t info;
    ucontext_t uc;
} Frame;

extern int hv_direct_enter(HvCpu *cpu, void *frame, uint64_t gate, int *no_kicks);
extern const char hv_direct_way_in[], hv_direct_way_in_end[], hv_direct_by_gate[], hv_gate[], hv_gate_space[], hv_gate_through[], hv_gate_stay[], hv_gate_data[], hv_gate_end[];
extern void hv_direct_left(void);
extern void hv_direct_signal(int, siginfo_t *, void *);
extern void hv_direct_restorer(void);
uint64_t hv_direct_on_signal(int sig, siginfo_t *si, void *ctx); /* called by it; returns what TPIDR_EL0 is to hold then */
extern void hv_space_hop(uint64_t *slot, void *stack, uint64_t *(*sleep)(void *), void *arg);
extern long hv_space_fork(void *stack, uint64_t *(*first)(void *), void *arg, uint64_t flags);
extern long hv_space_twin(void *stack, uint64_t *(*first)(void *), void *arg, uint64_t tls);

/* Of this thread, whichever process it is in. */
static _Thread_local struct { int slot; int why; uint32_t insn; uint64_t va; HvAccess acc; int soon; } th; /* soon: it stopped at a read of a page of code, which runs directly after a few more (may_read) */
#define HERE (hv_me()->here)

/* ---- the guest's tables ---- */

static uint64_t *table(uint64_t pa) {
    HvRam *r = mach->main_ram;
    return pa - r->pa < r->size ? (uint64_t *)(void *)(r->host + (pa - r->pa)) : NULL;
}

/* The level 3 table of va under this TTBR0 (16 KB pages, 3 levels). */
static int find_l3(uint64_t ttbr0, uint64_t tcr, uint64_t va, uint64_t *l3, uint32_t *tab) {
    uint64_t *t = table(ttbr0 & OA);
    int size = 64 - (int)(tcr & 63);
    if (!t || size <= 36 || size > 47) return 0;
    uint64_t d = __atomic_load_n(&t[(va >> 36) & ((1u << (size - 36)) - 1)], __ATOMIC_RELAXED);
    if ((d & 3) != 3) return 0;
    uint64_t up = d;
    if (!(t = table(d & OA))) return 0;
    d = __atomic_load_n(&t[(va >> 25) & (NPTE - 1)], __ATOMIC_RELAXED);
    if ((d & 3) != 3) return 0;
    up |= d;
    *l3 = d & OA;
    *tab = (uint32_t)((up >> 61) & 3) | (uint32_t)((up >> 60) & 1) << 2;
    return 1;
}

/* It is not there: the guest's abort for that (its fault status), 0: something else, for the translator. */
static int no_l3(uint64_t ttbr0, uint64_t tcr, uint64_t va) {
    uint64_t *t = table(ttbr0 & OA);
    int size = 64 - (int)(tcr & 63);
    if (!t || size <= 36 || size > 47 || tcr >> 7 & 1) return 0;
    uint64_t d = __atomic_load_n(&t[(va >> 36) & ((1u << (size - 36)) - 1)], __ATOMIC_RELAXED);
    if (!(d & 1)) return HV_FSC_TRANSLATION(1);
    if ((d & 3) != 3 || !(t = table(d & OA))) return 0;
    return __atomic_load_n(&t[(va >> 25) & (NPTE - 1)], __ATOMIC_RELAXED) & 1 ? 0 : HV_FSC_TRANSLATION(2);
}

/* Has this process memory above the host's 39 bits of address? Then it stays translated. The accesses would be the translator's
   anyway (a copy cannot map the pages), but XPACI and XPACD would not: with the keys off PAC and AUT do nothing, while XPAC
   still clears all above the host's address bits, and libobjc strips every class pointer. macOS 13's malloc hands out memory at
   0x600000000000: launchd died at once. (An AND in the place of each XPAC was tried: nearly every page of macOS's code would
   need a copy, and programs of 27.2 that had run well quit.) */
static int is_high(uint64_t ttbr0, uint64_t tcr) {
    const uint64_t *t = table(ttbr0 & OA);
    int size = 64 - (int)(tcr & 63);
    if (!t || size <= 39 || size > 47) return 0;
    for (uint32_t i = 1u << (39 - 36); i < 1u << (size - 36); i++)
        if (__atomic_load_n(&t[i], __ATOMIC_RELAXED) & 1) return 1;
    return 0;
}

/* What EL0 may do with a page (0: nothing, or a fault the guest wants to see first). */
static uint32_t rights(uint64_t d, uint32_t tab) {
    if ((d & 3) != 3 || !(d & (1u << 10))) return 0;
    int el0 = ((d >> 6) & 1) && !(tab & 1), ro = ((d >> 7) & 1) || (tab & 2);
    uint32_t r = el0 ? M_R | (ro ? 0 : M_W) : 0;
    if (!((d >> 54) & 1) && !(tab & 4)) r |= M_X;
    return r;
}

/* ---- pages of code ---- */

/* A program finds its own thread with one instruction, so what replaces that is one, too, and no register is ours: libunwind
   and the like save and restore all of them, on whichever CPU they then are. While a program runs, the host's TPIDR_EL0
   therefore holds the guest's TPIDRRO_EL0 (hv_direct_signal gives the engine its own back), and x18, which macOS clears on
   the way to EL0, is the address of the CPU's gate, which has the CPU's number (the guest's TPIDR_EL0) in it, right also when
   it is another CPU's.

   Gates. A signal and the way back from it are 2 to 3 us, and nearly all that programs stop for is of two forms, so those
   need none (macOS 27.2, applications being opened: 200 places in all; 48 % of the stops were the one MRS of
   mach_absolute_time, the rest system calls):
       mov x16, #n; svc #0x80; b.lo or ret        the C library's system calls. Here x17 is free (a linker may put code in any
                                                  call that uses it), so they become  adr x17, .; br x18
       isb; ldr x1, [x3]; mrs x0, cntvct_el0      mach_absolute_time, the whole of it compared. The ISB becomes  adr x17, .+1
                                                  (the gate has one) and the MRS  br x18
   The gate saves the registers and goes on in the engine. A program can also stop, or start, between the two: leave() and
   at_gate() then say what x16 or x17 is. */
#define GATE(i) (HV_FIX_GATES + (uint64_t)(i) * 4096)
/* In GATE(32), a page of each process's own: which it is. Main threads have the same TPIDRRO_EL0 in many programs, so a gate
   tells its CPU's program from another one's, there with x18 from another CPU, by both (cpu->direct_tls). */
#define TAG(space) ((uint64_t)(space) << 48)
#define ADR_SVC 0x10000011u    /* adr x17, . */
#define ADR_COUNTER 0x30000011u /* adr x17, .+1 */
#define BR_GATE 0xd61f0240u    /* br x18 */
static int gates; /* 1: system calls, 2: the counter */
static int is_gate(uint64_t v) { return v - HV_FIX_GATES < 32 * 4096; }
static int is_mov_x16(uint32_t w) { return (w & 0xffe0001fu) == 0xd2800010u || (w & 0xffe0001fu) == 0x92800010u; }
static uint64_t x16_of(uint32_t w) { uint64_t v = w >> 5 & 0xffff; return w >> 30 & 1 ? v : ~v; } /* MOVZ, MOVN */
static void put_gates(uint32_t *to, const uint32_t *w, int counts) {
    static const uint32_t counter[8] = {0xd5033fdfu, 0xf9400061u, 0xd53be040u, 0xf9400062u, 0xeb02003fu, 0x54ffff81u, 0x8b010000u, 0xd65f03c0u};
    for (uint32_t i = 0; i + 1 < PG / 4; i++) {
        if (gates & 1 && i && w[i] == 0xd4001001u && is_mov_x16(w[i - 1]) && (w[i + 1] == 0xd65f03c0u || (w[i + 1] & 0xff00001fu) == 0x54000003u)) to[i - 1] = ADR_SVC, to[i] = BR_GATE;
        if (gates & 2 && counts && w[i] == counter[0] && i + 8 <= PG / 4 && !memcmp(&w[i], counter, sizeof counter)) to[i] = ADR_COUNTER, to[i + 2] = BR_GATE;
    }
}
static uint32_t rewrite(uint32_t w) {
    uint32_t rt = w & 31;
    if ((w & 0xffe0001fu) == 0xd4000001u) return TRAP_INSN; /* SVC */
    if ((w & 0xffe0fc00u) == 0x9ac03000u) return rt == 31 ? NOP_INSN : 0xd2800000u | rt; /* PACGA: 0, as in translated code */
    switch (w & ~31u) {
    case 0xd53bd060u: return 0xd53bd040u | rt;                           /* mrs xt, tpidrro_el0: mrs xt, tpidr_el0 */
    case 0xd53bd040u: return rt == 31 ? NOP_INSN : 0xd34c4240u | rt;     /* mrs xt, tpidr_el0: ubfx xt, x18, #12, #5 */
    case 0xd51bd040u: return TRAP_INSN;
    case 0xd53be000u: case 0xd53be020u: case 0xd53be040u: case 0xd53be0a0u: case 0xd53be0c0u: /* CNTFRQ, CNTPCT, CNTVCT (SS) */
    case 0xd53b0020u: case 0xd53b00e0u: return TRAP_INSN;                                     /* CTR, DCZID */
    case 0xd50b7520u: case 0xd50b7a20u: case 0xd50b7b20u: case 0xd50b7c20u: case 0xd50b7d20u: case 0xd50b7e20u: return NOP_INSN; /* IC IVAU, DC C* */
    }
    if (w == 0xd503205fu || w == 0xd503207fu) return TRAP_INSN; /* WFE, WFI */
    return w;
}

/* A rewritten page can only run: a program that reads its own code is to see what the guest wrote, so the translator does
   such reads. Constants and jump tables lie among the code, though. When SETTLED reads in a row were at places read before,
   and none of all reads was of a rewritten instruction, the page may be read directly, too. */
#define SETTLED 32
static struct Seen { uint16_t lo, hi, n; uint8_t open, never; } *seen; /* per copy: where it was read (bytes), reads since that grew */
static int may_read(uint32_t c, uint64_t pg, uint64_t off, uint32_t len) {
    struct Seen *e = &seen[c];
    if (__atomic_load_n(&e->open, __ATOMIC_ACQUIRE)) return 1;
    uint64_t end = off + (len ? len : 64) > PG ? PG : off + (len ? len : 64);
    const uint32_t *is = (const uint32_t *)(void *)(copies + (uint64_t)c * PG), *was = (const uint32_t *)(const void *)(mach->main_ram->host + pg * PG);
    for (uint64_t i = off / 4; i < (end + 3) / 4; i++)
        if (is[i] != was[i]) { /* it looks at just those: never */
            __atomic_store_n(&e->never, 1, __ATOMIC_SEQ_CST);
            __atomic_store_n(&e->open, 0, __ATOMIC_SEQ_CST);
            return 0;
        }
    if (__atomic_load_n(&e->never, __ATOMIC_SEQ_CST)) return 0;
    uint16_t n = __atomic_load_n(&e->n, __ATOMIC_RELAXED);
    if (!e->hi || off < e->lo || end > e->hi) {
        if (!e->hi || off < e->lo) e->lo = (uint16_t)off;
        if (end > e->hi) e->hi = (uint16_t)end;
        n = 0;
    }
    __atomic_store_n(&e->n, (uint16_t)(n + 1), __ATOMIC_RELAXED);
    if (n + 1 < SETTLED) return 0;
    COUNT(opened, 1);
    __atomic_store_n(&e->open, 1, __ATOMIC_SEQ_CST);
    if (!__atomic_load_n(&e->never, __ATOMIC_SEQ_CST)) return 1; /* read from another process just now */
    __atomic_store_n(&e->open, 0, __ATOMIC_SEQ_CST);
    return 0;
}

static void each_place(uint64_t pg, int gone);
/* The page of guest RAM as code: 1 when it can run as it is, else its copy + 2. 0: no room, or it is being written. Under code_mu. */
static uint32_t make_code_page(HvCpu *cpu, uint64_t pg) {
    if (page_copy[pg]) return page_copy[pg];
    HvRam *r = mach->main_ram;
    if (__atomic_load_n(&r->code_pages[pg], __ATOMIC_ACQUIRE) != HV_CODE_PAGE) hv_code_protect(mach, cpu, r, pg);
    __atomic_store_n(&r->code_mask[pg], ~0ull, __ATOMIC_SEQ_CST); /* any write to it counts */
    if (__atomic_load_n(&r->code_pages[pg], __ATOMIC_SEQ_CST) != HV_CODE_PAGE) return 0;
    const uint32_t *w = (const uint32_t *)(const void *)(r->host + pg * PG);
    COUNT(scans, 1);
    uint32_t hit = 0;
    for (uint32_t i = 0; i < PG / 4; i++) { /* the compiler makes this four words at a time */
        uint32_t v = w[i], a = v & ~31u;
        hit |= (uint32_t)((v & 0xffe0001fu) == 0xd4000001u) | (uint32_t)((v & 0xffe0fc00u) == 0x9ac03000u) | (uint32_t)((a & 0xffdfff00u) == 0xd51bd000u) |
               (uint32_t)((a & 0xffffff00u) == 0xd53be000u) | (uint32_t)((a & 0xffffff00u) == 0xd53b0000u) | (uint32_t)((a & 0xfffff000u) == 0xd50b7000u) |
               (uint32_t)((v & 0xffffffdfu) == 0xd503205fu);
    }
    if (hit) {
        uint32_t c, *to, changed = 0;
        if (ncopy_free) c = copy_free[ncopy_free - 1];
        else if (ncopies < max_copies) c = ncopies;
        else return 0;
        to = (uint32_t *)(void *)(copies + c * PG);
        for (uint32_t i = 0; i < PG / 4; i++) to[i] = rewrite(w[i]), changed |= to[i] ^ w[i];
        if (gates) put_gates(to, w, (cpu->cntkctl_el1 & 3) == 3);
        if (changed) {
            if (ncopy_free) ncopy_free--;
            else ncopies++;
            COUNT(copies, 1);
            memset(&seen[c], 0, sizeof seen[c]);
            __asm__ volatile("dsb ish"); /* CTR_EL0.IDC and DIC: no cleaning (hv_direct_init looks) */
            __atomic_store_n(&page_copy[pg], c + 2, __ATOMIC_SEQ_CST);
            return c + 2;
        }
    }
    __asm__ volatile("dsb ish");
    __atomic_store_n(&page_copy[pg], 1, __ATOMIC_SEQ_CST);
    return 1;
}
static void unmake_code_page(uint64_t pg) { /* under code_mu */
    uint32_t c = __atomic_exchange_n(&page_copy[pg], 0, __ATOMIC_SEQ_CST);
    __atomic_thread_fence(__ATOMIC_SEQ_CST); /* then the places: see still() */
    if (c) each_place(pg, 1);
    if (c > 1) copy_free[ncopy_free++] = c - 2;
}
static uint32_t code_page(HvCpu *cpu, uint64_t pg) {
    uint32_t c = __atomic_load_n(&page_copy[pg], __ATOMIC_ACQUIRE);
    if (c) return c;
    HvRam *r = mach->main_ram;
    pthread_mutex_lock(&code_mu);
    /* Another CPU may write the page while it is read here: its write ends the page's being code (the generation), but until
       page_copy says something hv_direct_code_changed finds nothing to drop. A JIT's page, written by one thread while others
       run what is on it, kept its old code that way, for good. So look once more after page_copy. Writes that go through
       hv_phys_write are counted when they begin and end. */
    for (int tries = 0; tries < 4 && !(c = page_copy[pg]); tries++) {
        uint32_t gen = __atomic_load_n(&r->page_gen[pg], __ATOMIC_SEQ_CST), we = __atomic_load_n(&r->code_wend[pg], __ATOMIC_SEQ_CST), ws = __atomic_load_n(&r->code_wstart[pg], __ATOMIC_SEQ_CST);
        c = make_code_page(cpu, pg);
        if (c && ws == we && __atomic_load_n(&r->page_gen[pg], __ATOMIC_SEQ_CST) == gen && __atomic_load_n(&r->code_wstart[pg], __ATOMIC_SEQ_CST) == ws) break;
        if (c) COUNT(raced, 1), unmake_code_page(pg);
        c = 0;
    }
    pthread_mutex_unlock(&code_mu);
    return c;
}

/* ---- mappings ---- */

/* The guest's ranges in a copy. */
#define NHOLES 2
static const struct { uint64_t a, b; } holes[NHOLES] = {{65536, 64ull << 30}, {448ull << 30, 512ull << 30}};
/* The engine's own: codekeep.h's addresses, guest RAM the last of them, and this program or library. */
#define OURS HV_FIX_JIT
static uint64_t ours_end;
static struct { uint64_t a, b; } image;
static int is_ours(uint64_t v) { return (v >= OURS && v < ours_end) || (v >= image.a && v < image.b); }
static int in_holes(uint64_t v) { return (v >= holes[0].a && v < holes[0].b) || (v >= holes[1].a && v < holes[1].b); }

static void map_pages(uint64_t va, uint64_t len, int prot, int fd, uint64_t off) {
    uint64_t t0 = now();
    COUNT(maps, 1);
    if (mmap((void *)(uintptr_t)va, len, prot, MAP_SHARED | MAP_FIXED | MAP_POPULATE, fd, (off_t)off) == MAP_FAILED) {
        fprintf(stderr, "direct: mmap %llx: %s\n", (unsigned long long)va, strerror(errno));
        abort();
    }
    COUNT(t_map, now() - t0);
}
static void unmap_pages(uint64_t va, uint64_t len) {
    uint64_t t0 = now();
    COUNT(unmaps, 1);
    if (munmap((void *)(uintptr_t)va, len) != 0) abort();
    COUNT(t_unmap, now() - t0);
}
/* .. in a region: */
static void there(Region *q, uint32_t a, uint32_t b, int yes) {
    for (; a < b; a++) q->there[a >> 6] = yes ? q->there[a >> 6] | 1ull << (a & 63) : q->there[a >> 6] & ~(1ull << (a & 63));
}
static void map_in(uint32_t ri, Region *q, uint32_t a, uint32_t b, int prot, int fd, uint64_t off) {
    map_pages(((uint64_t)ri << RSHIFT) + a * PG, (b - a) * PG, prot, fd, off);
    there(q, a, b, 1);
}
static void unmap_in(uint32_t ri, Region *q, uint32_t a, uint32_t b) {
    while (a < b && !(q->there[a >> 6] >> (a & 63) & 1)) a++;
    while (a < b && !(q->there[(b - 1) >> 6] >> ((b - 1) & 63) & 1)) b--;
    if (a == b) return;
    unmap_pages(((uint64_t)ri << RSHIFT) + a * PG, (b - a) * PG);
    there(q, a, b, 0);
}

static void rev_add(Space *s, uint64_t pte, uint64_t vpn) {
    uint32_t *r = &s->rev[((pte & OA) - mach->main_ram->pa) >> 14];
    *r = !*r || *r == vpn + 1 ? (uint32_t)vpn + 1 : ~0u;
}
static void rev_del(Space *s, uint64_t pte) {
    uint32_t *r = &s->rev[((pte & OA) - mach->main_ram->pa) >> 14];
    if (*r != ~0u) *r = 0; /* at several: until the space is empty */
}

static int has(const Region *q, uint32_t k) { return (int)(q->has[k >> 6] >> (k & 63) & 1); }
static void forget(Space *s, Region *q, uint32_t k) { /* a ghost */
    rev_del(s, q->pte[k]);
    q->pte[k] = 0, q->st[k] &= 0xf0, q->ghosts--;
}
static void forget_all(Space *s, Region *q) {
    for (uint32_t k = q->lo; q->ghosts && k < q->hi; k++)
        if (q->pte[k] && !has(q, k)) forget(s, q, k);
}

/* Takes entries [a, b) of a region away: in one go from the first to the last that is mapped.
   Unless a program may be running (at_once), they stay mapped until one is about to: they are ghosts, with the PTE they were
   mapped for. Often the tables say the same then: after a TLBI for a range of which one page changed, or when a program ended
   and another came whose shared region is the same tables. Such a page is just counted as mapped again (renew). A ghost is gone
   for good when its page of RAM becomes code or stops being it (each_place). */
static void drop(Space *s, uint32_t ri, Region *q, uint32_t a, uint32_t b) {
    uint32_t first = b, end = a, n = 0;
    for (uint32_t w = a >> 6; a < b && w <= (b - 1) >> 6; w++)
        for (uint64_t left = q->has[w]; left; left &= left - 1) {
            uint32_t i = w * 64 + (uint32_t)__builtin_ctzll(left);
            if (i < a || i >= b) continue;
            q->has[w] &= ~(1ull << (i & 63));
            if (s->at_once) rev_del(s, q->pte[i]), q->pte[i] = 0, q->st[i] = (uint8_t)(s->why << 4);
            else q->st[i] = (uint8_t)((q->st[i] & 7) | s->why << 4), q->ghosts++;
            if (!n++) first = i;
            end = i + 1;
        }
    if (!n) return;
    uint64_t va = ((uint64_t)ri << RSHIFT) + first * PG;
    q->n -= n, s->nmapped -= n, COUNT(dropped, n);
    if (s->at_once) {
        unmap_in(ri, q, first, end);
        return;
    }
    uint32_t k = s->npend;
    if (k < NPEND) s->pend[k].va = va, s->pend[k].n = end - first, s->pend[k].renew = (uint32_t)s->renew;
    __atomic_store_n(&s->npend, k < NPEND ? k + 1 : NPEND + 1, __ATOMIC_SEQ_CST); /* too many: all of it goes when it is entered */
}

/* Every region against the tables of the space's process: what is mapped otherwise there goes. */
static void compare(Space *s, const HvCpu *cpu, uint64_t ttbr0, int same_tables_too) {
    COUNT(compares, 1);
    for (uint32_t k = 0; k < s->nlive;) {
        uint32_t ri = s->live[k];
        Region *q = s->reg[ri];
        uint64_t l3 = 0;
        uint32_t tab = 0;
        s->why = s->compared == s->owner ? 3 : 4;
        if (q->n && find_l3(ttbr0, cpu->tcr_el1, (uint64_t)ri << RSHIFT, &l3, &tab) && tab == q->tab) {
            const uint64_t *t = table(l3);
            if (t && (same_tables_too || l3 != q->l3))
                for (uint32_t w = q->lo >> 6; w <= (q->hi - 1) >> 6; w++)
                    for (uint64_t left = q->has[w]; left; left &= left - 1) {
                        uint32_t i = w * 64 + (uint32_t)__builtin_ctzll(left), e = i + 1;
                        if (__builtin_expect(q->pte[i] == t[i], 1)) continue;
                        while (e & 63 && has(q, e) && q->pte[e] != t[e]) e++;
                        drop(s, ri, q, i, e);
                        left &= e & 63 ? ~0ull << (e & 63) | 1ull << (i & 63) : 1ull << (i & 63);
                    }
            q->l3 = l3;
        } else if (q->n) {
            s->why = 5;
            drop(s, ri, q, q->lo, q->hi);
        }
        if (!q->n && !q->ghosts) {
            q->lo = NPTE, q->hi = 0, q->l3 = 0, q->listed = 0;
            s->live[k] = s->live[--s->nlive];
        } else {
            k++;
        }
    }
}

static void unmap_all(Space *s) {
    for (int i = 0; i < NHOLES; i++) munmap((void *)(uintptr_t)holes[i].a, holes[i].b - holes[i].a);
    for (uint32_t i = 0; i < NREG; i++)
        if (s->reg[i]) memset(s->reg[i]->there, 0, sizeof s->reg[i]->there);
}
static void drop_space(Space *s) {
    s->why = 6;
    for (uint32_t k = 0; k < s->nlive; k++) {
        Region *q = s->reg[s->live[k]];
        drop(s, s->live[k], q, q->lo, q->hi);
        forget_all(s, q);
        q->lo = NPTE, q->hi = 0, q->l3 = 0, q->listed = 0;
    }
    s->nlive = 0;
}
/* Under claim_mu or with every CPU stopped. */
void hv_direct_drop_all(void) {
    for (int i = 1; hv_direct && i < nspaces; i++) {
        pthread_mutex_lock(&spaces[i].mu);
        drop_space(&spaces[i]);
        spaces[i].npend = NPEND + 1;
        spaces[i].owner = 0, spaces[i].done = spaces[i].want, spaces[i].fdone = spaces[i].full;
        pthread_mutex_unlock(&spaces[i].mu);
    }
}

void hv_direct_check_all(void) {
    for (int i = 1; hv_direct && i < nspaces; i++) spaces[i].full++, spaces[i].want++;
}

static int stale(const Space *s) { return __atomic_load_n(&s->want, __ATOMIC_SEQ_CST) != __atomic_load_n(&s->done, __ATOMIC_SEQ_CST); }

static int prot_of(uint64_t d, uint32_t r, int exec, int *fd, uint64_t *off);

/* A page now goes into a region's state. */
static void put(Space *s, uint32_t ri, Region *q, uint32_t k, uint64_t d, int prot) {
    if (q->pte[k]) rev_del(s, q->pte[k]);
    if (!has(q, k)) q->ghosts -= q->pte[k] != 0, q->n++, s->nmapped++;
    if (!q->listed) s->live[s->nlive++] = (uint16_t)ri, q->listed = 1;
    q->has[k >> 6] |= 1ull << (k & 63);
    q->pte[k] = d, q->st[k] = (uint8_t)((prot & PROT_READ ? M_R : 0) | (prot & PROT_WRITE ? M_W : 0) | (prot & PROT_EXEC ? M_X : 0));
    if (k < q->lo) q->lo = k;
    if (k >= q->hi) q->hi = k + 1;
    rev_add(s, d, ((uint64_t)ri << (RSHIFT - 14)) + k);
    COUNT(mapped, 1);
}
/* .. and is it still what prot_of said? Whoever changes that looks at rev[] after, and may just have found nothing there
   (each_place). Before the page is mapped. 0: no, and it is not in the region either. */
static int still(Space *s, Region *q, uint32_t k, uint64_t d, uint32_t r, int exec, int prot, int fd, uint64_t off) {
    int fd2 = 0;
    uint64_t off2 = 0;
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
    if (__builtin_expect(prot_of(d, r, exec, &fd2, &off2) == prot && fd2 == fd && off2 == off, 1)) return 1;
    rev_del(s, d);
    q->pte[k] = 0, q->st[k] = 7 << 4, q->has[k >> 6] &= ~(1ull << (k & 63));
    q->n--, s->nmapped--;
    return 0;
}

/* Pages [a, b) of a region were taken away and are mapped still. macOS mostly changes a page's rights, or puts another page
   there, and goes on: what its tables say now replaces the old mapping in one go, and only what is gone is unmapped. Not again:
   what is as it was stays, all else is unmapped. */
static void renew(Space *s, const HvCpu *cpu, uint32_t ri, uint32_t a, uint32_t b, int again) {
    uint64_t l3 = 0, base = (uint64_t)ri << RSHIFT;
    uint32_t tab = 0;
    Region *q = s->reg[ri];
    const uint64_t *t = find_l3(s->owner, cpu->tcr_el1, base, &l3, &tab) ? table(l3) : NULL;
    if ((q->n && (q->l3 != l3 || q->tab != tab)) || s->nmapped > 50000) t = NULL;
    int as_before = t && tab == q->tab;
    uint32_t from = a;     /* a run [from, k) to be mapped with run_prot (0: unmapped; -1: left alone) */
    int run_prot = -1, run_fd = 0;
    uint64_t run_off = 0;
    for (uint32_t k = a; k <= b; k++) {
        int prot = -1, fd = 0;
        uint64_t off = 0, d = 0;
        if (k < b && !has(q, k)) d = t ? __atomic_load_n(&t[k], __ATOMIC_SEQ_CST) : 0;
        if (k < b && !has(q, k) && q->pte[k]) {
            if (as_before && d == q->pte[k] && (q->there[k >> 6] >> (k & 63) & 1)) {
                if (!q->n) q->l3 = l3;
                q->has[k >> 6] |= 1ull << (k & 63), q->st[k] &= 7, q->ghosts--, q->n++, s->nmapped++;
                COUNT(kept, 1);
            } else {
                forget(s, q, k);
            }
        }
        if (k < b && !has(q, k)) {
            if (!again) d = 0;
            uint32_t r = rights(d, tab);
            uint64_t pg = ((d & OA) - mach->main_ram->pa) >> 14;
            if (!r) COUNT(by[(d & 3) != 3 ? 4 : !(d & (1u << 10)) ? 5 : 6], 1);
            int exec = (r & M_X) && pg < mach->main_ram->npages && __atomic_load_n(&page_copy[pg], __ATOMIC_SEQ_CST) != 0;
            prot = r && pg < mach->main_ram->npages ? prot_of(d, r, exec, &fd, &off) : 0;
            if (prot > 0) {
                if (!q->n) q->l3 = l3, q->tab = tab;
                put(s, ri, q, k, d, prot);
                COUNT(renewed, 1);
                if (!still(s, q, k, d, r, exec, prot, fd, off)) prot = 0;
            }
        }
        if (k > from && (k == b || prot != run_prot || (prot > 0 && (fd != run_fd || off != run_off + (k - from) * PG)))) {
            if (run_prot > 0) map_in(ri, q, from, k, run_prot, run_fd, run_off);
            else if (!run_prot) unmap_in(ri, q, from, k);
            from = k;
        }
        if (k == from) run_prot = prot, run_fd = fd, run_off = off;
    }
}

/* Pages taken away one by one lie next to each other mostly, or with nothing between them: one call instead of many. */
static void tidy(Space *s) {
    struct Pend *p = s->pend, x;
    uint32_t n = s->npend, m = 0;
    for (uint32_t gap = n / 2; gap; gap /= 2) /* by address */
        for (uint32_t i = gap, k; i < n; i++) {
            for (x = p[i], k = i; k >= gap && p[k - gap].va > x.va; k -= gap) p[k] = p[k - gap];
            p[k] = x;
        }
    for (uint32_t i = 1; i < n; i++) {
        uint32_t a = (uint32_t)(p[m].va >> 14) & (NPTE - 1), b = (uint32_t)(p[i].va >> 14) & (NPTE - 1);
        int join = p[i].va >> RSHIFT == p[m].va >> RSHIFT && p[i].renew == p[m].renew && (!p[i].renew || b <= a + p[m].n);
        const Region *q = s->reg[p[m].va >> RSHIFT];
        for (uint32_t k = a + p[m].n; join && k < b; k++) join = !(q->has[k >> 6] >> (k & 63) & 1);
        if (!join) p[++m] = p[i];
        else if (b + p[i].n > a + p[m].n) p[m].n = b + p[i].n - a;
    }
    s->npend = m + 1; /* not 0: others look at whether there are any */
}

/* What was asked for since a program last ran here. */
static void catch_up(Space *s, HvCpu *cpu) {
    uint64_t t0 = now();
    pthread_mutex_lock(&s->mu);
    s->at_once = 0;
    uint32_t w = __atomic_load_n(&s->want, __ATOMIC_SEQ_CST), f = __atomic_load_n(&s->full, __ATOMIC_SEQ_CST); /* the tables are read after them; full goes up first */
    int same = s->compared == s->owner;
    s->renew = same | remap;
    uint32_t before = s->npend;
    if (w != s->done && s->npend <= NPEND) compare(s, cpu, s->owner, f != s->fdone);
    s->renew = 0, s->compared = s->owner;
    if (s->npend > before) COUNT(by[same ? 2 : 3], s->npend - before);
    if (s->npend > NPEND) { /* the whole range at once */
        COUNT(whole, 1);
        drop_space(s);
        unmap_all(s);
    } else {
        if (s->npend > 1) tidy(s);
        for (uint32_t i = 0; i < s->npend; i++) {
            uint64_t va = s->pend[i].va;
            uint32_t a = (va >> 14) & (NPTE - 1);
            renew(s, cpu, (uint32_t)(va >> RSHIFT), a, a + s->pend[i].n, s->pend[i].renew && (same | remap));
        }
    }
    __atomic_store_n(&s->npend, 0, __ATOMIC_SEQ_CST);
    s->fdone = f;
    __atomic_store_n(&s->done, w, __ATOMIC_SEQ_CST); /* only now: others who come for this owner wait for it */
    pthread_mutex_unlock(&s->mu);
    COUNT(t_catch, now() - t0);
}

/* Others may still run with what was just taken away from a space: wait until each has left it once. */
static void evict(Space *s) {
    uint64_t t0 = now();
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
    uint32_t r = __atomic_load_n(&s->running, __ATOMIC_SEQ_CST);
    for (int i = 0; r >> i; i++) {
        HvCpu *c = r >> i & 1 ? s->t[i].cpu : NULL;
        if (!c) continue;
        uint32_t seq = __atomic_load_n(&c->direct_seq, __ATOMIC_SEQ_CST);
        if (!__atomic_load_n(&c->in_direct, __ATOMIC_SEQ_CST) || c->direct_space != s - spaces) continue;
        COUNT(evicts, 1);
        hv_direct_kick(c);
        for (int n = 0; __atomic_load_n(&c->in_direct, __ATOMIC_SEQ_CST) && __atomic_load_n(&c->direct_seq, __ATOMIC_SEQ_CST) == seq; n++) {
            if (n < 100) __asm__ volatile("yield");
            else sched_yield();
        }
    }
    COUNT(t_evict, now() - t0);
}

/* What page i of a region may be mapped with now. */
static int prot_of(uint64_t d, uint32_t r, int exec, int *fd, uint64_t *off) {
    HvRam *ram = mach->main_ram;
    uint64_t pa = d & OA;
    if (pa - ram->pa >= ram->size) return 0;
    uint64_t pg = (pa - ram->pa) >> 14;
    int prot = (r & M_R ? PROT_READ : 0) | (r & M_W && !__atomic_load_n(&ram->code_pages[pg], __ATOMIC_SEQ_CST) && !__atomic_load_n(&page_copy[pg], __ATOMIC_SEQ_CST) ? PROT_WRITE : 0);
    *fd = ram_fd, *off = pg * PG;
    if (exec && (r & M_X)) {
        uint32_t c = __atomic_load_n(&page_copy[pg], __ATOMIC_SEQ_CST);
        if (!c) return 0;
        prot = (prot | PROT_EXEC) & ~PROT_WRITE;
        if (c > 1) *fd = copy_fd, *off = (uint64_t)(c - 2) * PG, prot = PROT_EXEC | (__atomic_load_n(&seen[c - 2].open, __ATOMIC_ACQUIRE) ? prot & PROT_READ : 0);
    }
    return prot;
}

/* The guest has va and allows acc: map it, with neighbours. 1: done, 0: the translator's turn (a device, 4 KB pages, code
   that will not stay), else the guest's abort: its fault status + 256. len: how much is read, 0 not known. */
static int fault_in(HvCpu *cpu, uint64_t va, HvAccess acc, uint32_t len) {
    Space *s = &spaces[HERE];
    HvRam *ram = mach->main_ram;
    uint32_t need = acc == HV_ACC_READ ? M_R : acc == HV_ACC_WRITE ? M_W : M_X;
    if (acc == HV_ACC_EXEC && va >> 56) return 0;
    va &= 0x00ffffffffffffffull;
    if (!in_holes(va)) return 0;
    uint32_t i = (va >> 14) & (NPTE - 1), ri = (uint32_t)(va >> RSHIFT);
    int exec = acc == HV_ACC_EXEC;
    for (int tries = 0; tries < 8; tries++) {
        uint64_t l3;
        uint32_t tab;
        /* What needs other locks first. */
        if (!find_l3(cpu->ttbr0_el1, cpu->tcr_el1, va, &l3, &tab)) {
            int no = no_l3(cpu->ttbr0_el1, cpu->tcr_el1, va);
            return no ? 256 + no : 0;
        }
        const uint64_t *t = table(l3);
        if (!t) return 0;
        uint64_t d = __atomic_load_n(&t[i], __ATOMIC_RELAXED), pg = ((d & OA) - ram->pa) >> 14;
        if (!(rights(d, tab) & need)) return 256 + ((d & 3) != 3 ? HV_FSC_TRANSLATION(3) : !(d & (1u << 10)) ? HV_FSC_ACCESS(3) : HV_FSC_PERMISSION(3));
        if (pg >= ram->npages) return 0;
        if (exec && !code_page(cpu, pg)) return 0;
        /* Data on a page translated or run as code: that code goes, as when translated code writes there. */
        if (acc == HV_ACC_WRITE && __atomic_load_n(&ram->code_pages[pg], __ATOMIC_SEQ_CST)) hv_invalidate_code(mach, d & OA);
        if (acc == HV_ACC_WRITE) hv_direct_code_changed(ram, pg); /* another CPU is at that just now: wait for it */

        pthread_mutex_lock(&s->mu);
        uint64_t l3b;
        uint32_t tabb;
        if (!find_l3(cpu->ttbr0_el1, cpu->tcr_el1, va, &l3b, &tabb) || l3b != l3 || tabb != tab || __atomic_load_n(&t[i], __ATOMIC_SEQ_CST) != d) {
            pthread_mutex_unlock(&s->mu);
            continue;
        }
        Region *q = s->reg[ri];
        if (!q) {
            q = s->reg[ri] = hv_shared_calloc(1, sizeof *q);
            if (!q) abort();
            q->lo = NPTE;
        }
        COUNT(gone[has(q, i) ? 8 : q->st[i] >> 4][va >= 0x180000000ull && va < 0x300000000ull], 1);
        s->why = 5;
        s->at_once = 1;
        if (q->n && (q->l3 != l3 || q->tab != tab)) drop(s, ri, q, q->lo, q->hi); /* a table changed, its TLBI is on its way */
        if (s->nmapped > 50000) drop_space(s); /* the host's limit is 65,530 pieces */
        s->at_once = 0;
        if (q->ghosts && q->tab != tab) forget_all(s, q);
        if (!q->n && !q->listed) s->live[s->nlive++] = (uint16_t)ri, q->listed = 1;
        q->l3 = l3, q->tab = tab;
        uint32_t a = i & ~(uint32_t)(around - 1), b = a + (uint32_t)around;
        uint32_t c = __atomic_load_n(&page_copy[pg], __ATOMIC_RELAXED);
        if (acc == HV_ACC_READ && has(q, i) && q->pte[i] == d && (q->st[i] & M_X) && c > 1) {
            if (!may_read(c - 2, pg, va & (PG - 1), len)) {
                pthread_mutex_unlock(&s->mu);
                COUNT(xread, 1);
                th.soon = !__atomic_load_n(&seen[c - 2].never, __ATOMIC_SEQ_CST);
                return 0;
            }
            exec = 1; /* it goes on being code */
        }
        /* runs of pages next to each other in guest RAM too go in one call */
        uint32_t run = 0, run_n = 0;
        uint64_t run_off = 0;
        int run_prot = 0, run_fd = 0, done = 0;
        for (uint32_t k = a; k < b; k++) {
            uint64_t dk = k == i ? d : __atomic_load_n(&t[k], __ATOMIC_RELAXED);
            if (k != i && q->pte[k]) continue; /* there already */
            uint32_t rk = rights(dk, tab);
            if (!(rk & (k == i ? need : exec ? M_X : M_R))) continue;
            int fd;
            uint64_t off;
            int prot = prot_of(dk, rk, exec, &fd, &off); /* neighbours whose code nobody has looked at stay out */
            if (!prot || !(prot & (k != i ? ~0 : need == M_R ? PROT_READ : need == M_W ? PROT_WRITE : PROT_EXEC))) continue;
            put(s, ri, q, k, dk, prot);
            if (!still(s, q, k, dk, rk, exec, prot, fd, off)) { /* k == i: once more */
                unmap_in(ri, q, k, k + 1); /* what was there before */
                continue;
            }
            if (k == i) done = 1;
            if (run_n && run + run_n == k && run_off + run_n * PG == off && run_prot == prot && run_fd == fd) {
                run_n++;
            } else {
                if (run_n) map_in(ri, q, run, run + run_n, run_prot, run_fd, run_off);
                run = k, run_n = 1, run_off = off, run_prot = prot, run_fd = fd;
            }
        }
        if (run_n) map_in(ri, q, run, run + run_n, run_prot, run_fd, run_off);
        pthread_mutex_unlock(&s->mu);
        if (done) return 1; /* else it became code, or stopped being it, meanwhile */
    }
    return 0;
}

/* ---- what the guest and the engine do to pages ---- */

static void look_again(uint16_t asid);
static void drop_range(Space *s, uint64_t va, uint64_t end) {
    for (uint64_t v = va & ~(PG - 1); v < end;) {
        uint32_t ri = (uint32_t)(v >> RSHIFT), a = (v >> 14) & (NPTE - 1);
        uint64_t next = (uint64_t)(ri + 1) << RSHIFT;
        uint32_t b = next <= end ? NPTE : a + (uint32_t)((end - v + PG - 1) >> 14);
        Region *q = s->reg[ri];
        if (q && q->n) drop(s, ri, q, a > q->lo ? a : q->lo, b < q->hi ? b : q->hi);
        v = next;
    }
}

/* A program of this process may run on another CPU right now: here its pages can be unmapped under it, which is less than
   making it leave. */
static int others_run(const Space *s, int i) {
    return i == HERE && (__atomic_load_n(&s->running, __ATOMIC_SEQ_CST) & ~(1u << th.slot));
}

void hv_direct_tlbi(HvCpu *cpu, uint32_t op1, uint32_t crm, uint32_t op2, uint64_t xt) {
    if (!hv_direct || op1 != 0) return;
    int page = (crm == 1 || crm == 3 || crm == 7) && (op2 & 1), range = (crm == 2 || crm == 5 || crm == 6) && (op2 & 1);
    int by_asid = (crm == 1 || crm == 3 || crm == 7) && op2 == 2, any = op2 == 3 || op2 == 7;
    uint64_t va = 0, end = 0;
    if (page) {
        va = (uint64_t)((int64_t)((xt & 0xfffffffffffull) << 20) >> 8), end = va + PG;
    } else if (range) {
        uint32_t tg = (xt >> 46) & 3;
        int shift = tg == 1 ? 12 : tg == 2 ? 14 : 16;
        va = (uint64_t)((int64_t)((xt & 0x1fffffffffull) << 27) >> (27 - shift));
        end = va + ((((((xt >> 39) & 31) + 1) << (5 * ((xt >> 44) & 3) + 1))) << shift);
    }
    if ((page || range) && va >> 39) return; /* the kernel's */
    uint64_t t0 = now();
    if (!page && !range) COUNT(all[crm == 7][by_asid], 1);
    if (by_asid) look_again((uint16_t)(xt >> 48));
    if (end > 1ull << 39) end = 1ull << 39;
    __atomic_thread_fence(__ATOMIC_SEQ_CST); /* the tables, then who has what: see claim() */
    for (int i = 1; i < nspaces; i++) {
        Space *s = &spaces[i];
        uint64_t owner = __atomic_load_n(&s->owner, __ATOMIC_SEQ_CST);
        if (!owner && s->nmapped && (any || !(page || range || by_asid))) { /* on its way to another process: what both have must be compared */
            __atomic_add_fetch(&s->full, 1, __ATOMIC_SEQ_CST), __atomic_add_fetch(&s->want, 1, __ATOMIC_SEQ_CST);
            owner = __atomic_load_n(&s->owner, __ATOMIC_SEQ_CST);
        }
        if (!owner || ((page || range) ? !any && xt >> 48 != owner >> 48 : by_asid && xt >> 48 != owner >> 48)) continue;
        if (page || range) {
            pthread_mutex_lock(&s->mu);
            uint32_t was = s->nmapped;
            s->at_once = others_run(s, i), s->renew = end - va <= 32 * PG;
            s->why = (uint8_t)(1 + range);
            drop_range(s, va, end);
            s->renew = 0;
            int some = s->nmapped != was && !s->at_once;
            if (s->nmapped != was) COUNT(by[range], 1);
            s->at_once = 0;
            pthread_mutex_unlock(&s->mu);
            if (some) evict(s);
        } else {
            __atomic_add_fetch(&s->full, 1, __ATOMIC_SEQ_CST), __atomic_add_fetch(&s->want, 1, __ATOMIC_SEQ_CST); /* before it runs again */
            if (by_asid) __atomic_store_n(&s->ended, 1, __ATOMIC_RELAXED);
            if (by_asid && s->high) __atomic_store_n(&s->high, 2, __ATOMIC_RELAXED); /* the next process may have the same table and ASID */
            if (crm == 7) continue; /* for this CPU alone: others may go on with what they have */
            if (i != HERE) evict(s);
            else if (__atomic_load_n(&s->running, __ATOMIC_SEQ_CST) & ~(1u << th.slot)) catch_up(s, cpu); /* another CPU runs there: now */
        }
    }
    COUNT(t_tlbi, now() - t0);
}

/* Each place a page is mapped at: to be written (gone: 0) or as code. */
static void each_place(uint64_t pg, int gone) {
    HvRam *ram = mach->main_ram;
    uint64_t pa = ram->pa + pg * PG, t0 = now();
    for (int n = 1; n < nspaces; n++) {
        Space *s = &spaces[n];
        if (!__atomic_load_n(&s->rev[pg], __ATOMIC_SEQ_CST)) continue;
        pthread_mutex_lock(&s->mu);
        uint32_t v = s->rev[pg], was = s->nmapped;
        s->why = 7;
        s->at_once = n == HERE; /* a program may be running, even on this CPU: fault_in */
        for (uint32_t k = 0; v && k < s->nlive; k++) {
            uint32_t ri = v == ~0u ? s->live[k] : (v - 1) >> (RSHIFT - 14);
            Region *q = s->reg[ri];
            uint32_t a = v == ~0u ? q->lo : (v - 1) & (NPTE - 1), b = v == ~0u ? q->hi : a + 1;
            for (uint32_t i = a; i < b; i++) {
                if (!q->pte[i] || (q->pte[i] & OA) != pa) continue;
                if (!(q->st[i] & (gone ? M_X : M_W))) continue;
                if (has(q, i)) drop(s, ri, q, i, i + 1);
                if (q->pte[i]) forget(s, q, i);
            }
            if (v != ~0u) break;
        }
        int some = s->nmapped != was && !s->at_once;
        s->at_once = 0;
        pthread_mutex_unlock(&s->mu);
        if (some) evict(s);
    }
    COUNT(t_code, now() - t0);
}

/* Under prot_mu, code_pages[pg] says so already: the page must not be written unnoticed from now on. */
void hv_direct_protect(HvRam *ram, uint64_t pg) {
    if (!hv_direct || ram != mach->main_ram) return;
    __atomic_thread_fence(__ATOMIC_SEQ_CST); /* code_pages, then the places: see still() */
    each_place(pg, 0);
}

void hv_direct_code_changed(HvRam *ram, uint64_t pg) {
    if (!hv_direct || ram != mach->main_ram || !__atomic_load_n(&page_copy[pg], __ATOMIC_SEQ_CST)) return;
    pthread_mutex_lock(&code_mu);
    unmake_code_page(pg);
    pthread_mutex_unlock(&code_mu);
}

/* ---- running ---- */

static struct fpsimd_context *fp_of(ucontext_t *uc) {
    struct _aarch64_ctx *c = (struct _aarch64_ctx *)(void *)uc->uc_mcontext.__reserved;
    while (c->magic && c->magic != FPSIMD_MAGIC) c = (struct _aarch64_ctx *)(void *)((char *)c + c->size);
    return (struct fpsimd_context *)(void *)c;
}
static uint64_t esr_of(ucontext_t *uc) {
    struct _aarch64_ctx *c = (struct _aarch64_ctx *)(void *)uc->uc_mcontext.__reserved;
    for (; c->magic; c = (struct _aarch64_ctx *)(void *)((char *)c + c->size))
        if (c->magic == ESR_MAGIC) return ((struct esr_context *)(void *)c)->esr;
    return 0;
}

#define PST ((1ull << 24) | (1ull << 12)) /* DIT, SSBS: the program sets them itself */
static int has_dit, has_ssbs;

static unsigned long host_caps(void) { /* HWCAP, or what HV_HOST_GEN and HV_HOST_HWCAP leave of it */
    unsigned long h1, h2;
    hv_android_hwcaps(&h1, &h2);
    return h1;
}
static uint64_t host_pst; /* the engine's own: with SSBS off a CPU does half as much per cycle in translated code, whose registers live in memory */
static uint64_t pstate_now(void) {
    uint64_t d = 0, b = 0;
    if (has_dit) __asm__ volatile("mrs %0, S3_3_C4_C2_5" : "=r"(d));
    if (has_ssbs) __asm__ volatile("mrs %0, S3_3_C4_C2_6" : "=r"(b));
    return (d | b) & PST;
}
static void pstate_set(uint64_t is, uint64_t want) {
    if (has_dit && (is ^ want) & 1ull << 24) __asm__ volatile("msr S3_3_C4_C2_5, %0" : : "r"(want & 1ull << 24));
    if (has_ssbs && (is ^ want) & 1ull << 12) __asm__ volatile("msr S3_3_C4_C2_6, %0" : : "r"(want & 1ull << 12));
}

/* The program is not running any more (its thread is in a handler, or on its way out). */
static void away(HvCpu *cpu) {
    __atomic_store_n(&cpu->direct_tls, 1, __ATOMIC_RELAXED);
    __atomic_store_n(&cpu->in_direct, 0, __ATOMIC_SEQ_CST);
    __atomic_store_n(&cpu->direct_seq, cpu->direct_seq + 1, __ATOMIC_SEQ_CST);
}
/* It is about to: 0 if something came up. What came up before in_direct is seen here, after it there is a kick. */
static int may_run(HvCpu *cpu, Space *s) {
    __atomic_store_n(&cpu->direct_tls, cpu->tpidrro_el0 ^ TAG(s - spaces), __ATOMIC_RELAXED);
    __atomic_store_n(&cpu->in_direct, 1, __ATOMIC_SEQ_CST);
    if (!__atomic_load_n(&cpu->exit_req, __ATOMIC_SEQ_CST) && !__atomic_load_n(&s->npend, __ATOMIC_SEQ_CST) && !stale(s)) return 1;
    away(cpu);
    return 0;
}

void hv_direct_kick(HvCpu *cpu) {
    if (!__atomic_load_n(&cpu->in_direct, __ATOMIC_SEQ_CST)) return;
    Space *s = &spaces[cpu->direct_space];
    syscall(__NR_tgkill, s->pid, s->t[cpu->direct_slot].tid, KICK);
}

static uint32_t *word_at(HvCpu *cpu, uint64_t pc) {
    uint64_t l3;
    uint32_t tab;
    if (pc >> 39 || !find_l3(cpu->ttbr0_el1, cpu->tcr_el1, pc, &l3, &tab)) return NULL;
    uint64_t *t = table(l3);
    uint64_t d = t ? __atomic_load_n(&t[(pc >> 14) & (NPTE - 1)], __ATOMIC_RELAXED) : 0;
    uint64_t *p = (d & 3) == 3 ? table(d & OA) : NULL;
    return p ? (uint32_t *)(void *)p + (pc & (PG - 1)) / 4 : NULL;
}
/* A program is to go on at pc: behind the first instruction of a gate? Then x17 is what that would have made it. */
static void at_gate(HvCpu *cpu, uint64_t pc, uint64_t *x17) {
    const uint32_t *p = gates ? word_at(cpu, pc) : NULL;
    uint64_t at = (uint64_t)((const uint8_t *)p - mach->main_ram->host);
    if (!p || at >= mach->main_ram->size) return;
    uint32_t c = __atomic_load_n(&page_copy[at / PG], __ATOMIC_ACQUIRE), k = at % PG / 4;
    if (c < 2) return;
    const uint32_t *is = (const uint32_t *)(const void *)(copies + (uint64_t)(c - 2) * PG) + k;
    if (k && is[0] == BR_GATE && is[-1] == ADR_SVC) *x17 = pc - 4;
    else if (k && is[-1] == ADR_COUNTER) *x17 = pc - 3;
    else if (k > 1 && is[0] == BR_GATE && is[-2] == ADR_COUNTER) *x17 = pc - 7;
}

static int behind_gate(HvCpu *cpu) {
    const uint32_t *p = (cpu->pc & (PG - 1)) >= 8 ? word_at(cpu, cpu->pc - 8) : NULL;
    return p && p[1] == 0xd4001001u && is_mov_x16(p[0]) && (p[2] == 0xd65f03c0u || (p[2] & 0xff00001fu) == 0x54000003u);
}

/* The program stops here: its registers into the HvCpu, and the handler returns into hv_direct_left. */
static void leave(HvCpu *cpu, ucontext_t *uc, int why) {
    mcontext_t *mc = &uc->uc_mcontext;
    uint64_t x18 = cpu->x[18];
    if (mc->regs[17] == mc->pc - 4 && (mc->pc & (PG - 1))) { /* between a gate's two instructions? */
        const uint32_t *p = word_at(cpu, mc->pc - 4);
        const Region *q = spaces[HERE].reg[mc->pc >> RSHIFT & (NREG - 1)];
        uint64_t d = !p && q ? q->pte[mc->pc >> 14 & (NPTE - 1)] : 0; /* macOS is taking the page away, and waits for this CPU */
        if (d) p = (const uint32_t *)(const void *)((const uint8_t *)table(d & OA) + ((mc->pc - 4) & (PG - 1)));
        if (p && p[1] == 0xd4001001u && is_mov_x16(p[0])) mc->regs[16] = x16_of(p[0]);
    }
    memcpy(cpu->x, mc->regs, sizeof cpu->x);
    if (is_gate(mc->regs[18])) cpu->x[18] = x18; /* ours */
    cpu->sp = mc->sp, cpu->pc = mc->pc, cpu->nzcv = mc->pstate & 0xf0000000u;
    cpu->pstate_extra = (cpu->pstate_extra & ~PST) | (mc->pstate & PST);
    memcpy(cpu->v, fp_of(uc)->vregs, sizeof cpu->v);
    mc->regs[18] = cpu->direct_x18;
    mc->pstate = (mc->pstate & ~PST) | host_pst;
    mc->sp = cpu->host_sp;
    mc->pc = (uint64_t)(uintptr_t)hv_direct_left;
    *(uint64_t *)(void *)&uc->uc_sigmask |= 1ull << (KICK - 1);
    spaces[HERE].t[th.slot].no_kicks = 1;
    th.why = why;
}

static uint32_t insn_at(HvCpu *cpu, uint64_t pc) {
    uint32_t *p = word_at(cpu, pc);
    return p ? *p : 0;
}
/* HV_STATS: where programs stop, by the instruction */
#define NSITE 1024
static struct { uint32_t *at; uint32_t n, why; uint64_t pc; } site[NSITE];
static void note_site(HvCpu *cpu, uint64_t pc, int why) {
    uint32_t *p = mach->stats_interval ? word_at(cpu, pc) : NULL;
    for (uint32_t k = (uint32_t)((uintptr_t)p >> 2) * 2654435761u >> 22, i = 0; p && i < 8; i++, k = (k + 1) & (NSITE - 1)) {
        if (!site[k].at) site[k].at = p, site[k].pc = pc, site[k].why = (uint32_t)why;
        if (site[k].at == p) { __atomic_add_fetch(&site[k].n, 1, __ATOMIC_RELAXED); return; }
    }
}
static void print_sites(void) {
    for (int j = 0; j < 40; j++) {
        int b = 0;
        for (int i = 1; i < NSITE; i++) if (site[i].n > site[b].n) b = i;
        if (!site[b].n) break;
        fprintf(stderr, "direct: site %llx %s x%u:", (unsigned long long)site[b].pc, site[b].why == 1 ? "abort" : site[b].why == 2 ? "insn" : "trap", site[b].n);
        for (int i = -10; i <= 6; i++) if ((((uintptr_t)(site[b].at + i) ^ (uintptr_t)site[b].at) & ~(PG - 1)) == 0) fprintf(stderr, i ? " %08x" : " [%08x]", site[b].at[i]);
        fprintf(stderr, "\n");
        site[b].n = 0;
    }
    memset(site, 0, sizeof site);
}

/* CAS, CASP, SWP, LDADD ...: they read and write, and a CPU reports the read when that fails already. The translator reports
   a write, which saves the guest a second fault (first the page, then the right to write it). */
static int is_atomic(uint32_t w) {
    return ((w & 0x3b200c00u) == 0x38200000u && (w & 0x0000f000u) != 0x0000c000u) || (w & 0x3fa07c00u) == 0x08a07c00u || (w & 0xbfa07c00u) == 0x08207c00u;
}

/* The engine called something of the C library, or looked at a variable of it: that is not in a copy, and its pointers there have
   HV_NOT_HERE set (settle), for a guest program may have something at that address. So it comes here, and the thread goes on
   with the same instruction and registers in the first process. */
static void __attribute__((noreturn, noinline, used)) on_at_home(Frame *f) {
    hv_direct_home();
    stack_t ss;
    uint64_t mask = 0;
    syscall(__NR_sigaltstack, NULL, &ss);
    syscall(__NR_rt_sigprocmask, SIG_BLOCK, NULL, &mask, 8);
    f->uc.uc_stack = ss;
    memcpy(&f->uc.uc_sigmask, &mask, sizeof mask);
    register uint64_t x8 __asm__("x8") = 139; /* rt_sigreturn */
    __asm__ volatile("mov sp, %0\n svc #0\n brk #0" : : "r"(f), "r"(x8) : "memory");
    __builtin_unreachable();
}
static int go_home(ucontext_t *uc, uint64_t at) {
    mcontext_t *mc = &uc->uc_mcontext;
    if (HERE ? is_ours(mc->pc) && is_ours(at) : !((mc->pc | at) & HV_NOT_HERE)) return 0;
    for (int i = 0; i < 31; i++)
        if ((mc->regs[i] ^ HV_NOT_HERE) >> 39 == 0) mc->regs[i] &= ~HV_NOT_HERE;
    mc->pc &= ~HV_NOT_HERE;
    COUNT(called, 1);
    Frame *f = (Frame *)(uintptr_t)((mc->sp - 256 - sizeof(Frame)) & ~15ull);
    memcpy(&f->uc, uc, sizeof *uc);
    mc->regs[0] = mc->sp = (uint64_t)(uintptr_t)f;
    mc->pc = (uint64_t)(uintptr_t)on_at_home;
    return 1;
}
static void __attribute__((noreturn)) say_and_die(ucontext_t *uc, int sig, uint64_t at) {
    char b[256];
    size_t n = 0;
    const uint64_t v[] = {(uint64_t)sig, (uint64_t)HERE, uc->uc_mcontext.pc, at, uc->uc_mcontext.regs[30], (uint64_t)(uintptr_t)hv_direct_run};
    static const char *const t[] = {"direct: the engine's own signal ", " in process ", " at ", ", address ", ", link ", "; hv_direct_run is "};
    for (int i = 0; i < 6; i++) {
        for (const char *p = t[i]; *p;) b[n++] = *p++;
        int d = 60;
        while (d && !(v[i] >> d)) d -= 4;
        for (; d >= 0; d -= 4) b[n++] = "0123456789abcdef"[v[i] >> d & 15];
    }
    b[n++] = '\n';
    syscall(__NR_write, 2, b, n);
    for (;;) syscall(__NR_exit_group, 98);
}

/* One kick is enough: whoever waits sends them without a pause, and a thread that takes each gets nowhere. */
static void no_more_kicks(ucontext_t *uc, struct Twin *w) {
    *(uint64_t *)(void *)&uc->uc_sigmask |= 1ull << (KICK - 1);
    w->no_kicks = 1;
}

uint64_t hv_direct_on_signal(int sig, siginfo_t *si, void *ctx) {
    ucontext_t *uc = ctx;
    struct Twin *w = *(struct Twin **)(((uintptr_t)__builtin_frame_address(0) & ~(uintptr_t)(SIGSTACK - 1)) + 8);
    /* A kick for a copy of the thread that sleeps, or is about to: the thread goes on elsewhere, and with it everything
       thread-local that is looked at below. (Behind a gate kicks are not blocked.) */
    if (sig == KICK && (!__atomic_load_n(&w->awake, __ATOMIC_SEQ_CST) || HERE != w->space)) {
        no_more_kicks(uc, w);
        return w->tp;
    }
    HvCpu *cpu = hv_self;
    int err = errno;
    if (!cpu || !cpu->in_direct) { /* the engine's own */
        if (sig == SIGSEGV && uc->uc_mcontext.sp - (uint64_t)(uintptr_t)w->sigstack >= SIGSTACK && go_home(uc, (uint64_t)(uintptr_t)si->si_addr)) return w->tp;
        if (sig != KICK) say_and_die(uc, sig, (uint64_t)(uintptr_t)si->si_addr);
        no_more_kicks(uc, w);
        if (cpu) cpu->direct_nogo = 1; /* maybe it is on its way to a program by the gate, which would leave them blocked */
        return w->tp;
    }
    Space *s = &spaces[HERE];
    mcontext_t *mc = &uc->uc_mcontext;
    /* The engine's own instructions? A program can jump to where they are, too, but not with the engine's stack. */
    int engine = is_gate(mc->pc) || (is_ours(mc->pc) && (hv_in_shared((void *)(uintptr_t)mc->sp) || (mc->pc >= (uint64_t)(uintptr_t)hv_direct_way_in && mc->pc < (uint64_t)(uintptr_t)hv_direct_way_in_end)));
    if (engine && (sig == KICK || is_gate(mc->pc))) {
        uint64_t in = (mc->pc - HV_FIX_GATES) % 4096;
        if (is_gate(mc->pc) && (in < (uint64_t)(hv_gate_through - hv_gate) || in >= (uint64_t)(hv_gate_stay - hv_gate))) { /* put it back to before */
            mc->pc = mc->regs[17] & ~3ull; /* the first of the two instructions, or .. */
            if (sig == SIGTRAP) mc->pc += mc->regs[17] & 1 ? 8 : 4; /* .. shut, or not this CPU's: the system call, the read of the counter */
            mc->regs[16] = 0, mc->regs[18] = GATE(cpu->index);
        } else if (mc->pc >= (uint64_t)(uintptr_t)hv_direct_way_in && mc->pc < (uint64_t)(uintptr_t)hv_direct_way_in_end) {
            away(cpu);
            no_more_kicks(uc, w);
            mc->regs[18] = cpu->direct_x18, mc->sp = cpu->host_sp, mc->pc = (uint64_t)(uintptr_t)hv_direct_left;
            return s->t[th.slot].tp;
        } else { /* on its way there, or back: away() comes, and a look at what the kick was for */
            cpu->direct_nogo = 1;
            no_more_kicks(uc, w);
            return s->t[th.slot].tp;
        }
    } else if (engine) {
        cpu->in_direct = 0;
        say_and_die(uc, sig, (uint64_t)(uintptr_t)si->si_addr);
    } else if (mc->pc == mc->regs[18]) { /* a program that uses x18 itself, at a gate: the translator does it, from before */
        uint64_t at = mc->regs[17] & ~3ull;
        const uint32_t *p = (at & (PG - 1)) <= PG - 12 ? word_at(cpu, at) : NULL;
        if (p && (mc->regs[17] & 3 ? (mc->regs[17] & 3) == 1 && p[2] == 0xd53be040u : p[1] == 0xd4001001u && is_mov_x16(p[0]))) {
            mc->pc = at;
            if (sig != KICK) sig = SIGILL;
        }
    }
    away(cpu);
    int gone = 1; /* it does not go on */
    uint64_t pc = mc->pc;
    switch (sig) {
    case SIGSEGV: case SIGBUS: {
        uint64_t esr = esr_of(uc), va = (uint64_t)(uintptr_t)si->si_addr;
        HvAccess acc = esr >> 26 == 0x20 ? HV_ACC_EXEC : (esr >> 26 == 0x24 && (esr & 64)) ? HV_ACC_WRITE : HV_ACC_READ;
        COUNT(segv, 1);
        int ok = 0;
        if (sig == SIGSEGV) {
            uint64_t t0 = now();
            HvMemOp op;
            cpu->why_not = 13; /* page faults, for HV_STATS */
            ok = fault_in(cpu, va, acc, acc == HV_ACC_READ && hv_mem_decode(insn_at(cpu, pc), &op) == 0 ? op.bytes : 0);
            COUNT(t_fault, now() - t0);
            cpu->why_not = 14;
        }
        if (ok == 1) {
            if (acc == HV_ACC_EXEC) at_gate(cpu, pc, (uint64_t *)&mc->regs[17]);
            gone = 0;
            break;
        }
        if (ok && acc == HV_ACC_READ && is_atomic(insn_at(cpu, pc))) acc = HV_ACC_WRITE;
        leave(cpu, uc, ok ? HV_DIRECT_ABORT : HV_DIRECT_INSN);
        COUNT(insn, !ok), COUNT(aborts, ok != 0);
        if (!ok) note_site(cpu, pc, 2);
        th.insn = (uint32_t)ok - 256, th.va = va, th.acc = acc;
        break;
    }
    case SIGTRAP: {
        uint32_t w = insn_at(cpu, pc);
        COUNT(traps, 1);
        note_site(cpu, pc, 0);
        if ((w & 0xffe0001fu) == 0xd4000001u) {
            COUNT(svc, 1);
            leave(cpu, uc, HV_DIRECT_EXC);
            th.insn = w;
        } else if ((w & 0xfff00000u) == 0xd5300000u && !cpu->exit_req && hv_sysreg_el0_may_read(cpu, w)) { /* else it is an exception, with all the registers */
            COUNT(mrs, 1);
            uint32_t rt = w & 31;
            hv_sysreg_mrs(cpu, w, pc);
            if (rt != 31) mc->regs[rt] = cpu->x[rt];
            mc->pc = pc + 4;
            gone = 0;
        } else {
            leave(cpu, uc, HV_DIRECT_INSN), COUNT(insn, 1);
        }
        break;
    }
    case SIGILL: note_site(cpu, pc, 2); leave(cpu, uc, HV_DIRECT_INSN), COUNT(insn, 1); break;
    case KICK: leave(cpu, uc, HV_DIRECT_KICK), COUNT(kicks, 1); break;
    }
    if (!gone && !may_run(cpu, s)) leave(cpu, uc, HV_DIRECT_KICK), COUNT(again, 1), gone = 1;
    errno = err;
    return gone ? s->t[th.slot].tp : cpu->tpidrro_el0;
}

/* Who is busy, and in stretches long enough: per process (TTBR0) its recent time at EL0 and how many stretches that was,
   halved every 2^HALF ticks (55 ms at 19.2 MHz). In and out of a program costs some 2 us more than in translated code, and
   it runs about twice as fast meanwhile. */
#define BUSY 256
#define HALF 20
static struct Busy { uint64_t ttbr0, at, ticks, later, unsuited; uint32_t n, bad; } busy[BUSY]; /* unsuited: until then it is not tried */
static uint64_t busy_min = 96000; /* 5 ms: a process in a space new to it costs some 2 ms, for its pages */
static uint32_t come_at = 77, stay_at = 67; /* ticks a stretch: 4 us translated, 3.5 us here with the way in and out */
static uint64_t busy_now(const struct Busy *b, uint64_t t) {
    uint64_t n = (t - b->at) >> HALF;
    return n > 40 ? 0 : b->ticks >> n;
}
/* Its entry, or if it has none (ttbr0 differs) the one it may take: the least busy of its WAYS. With one place for each, two busy
   programs that met there took turns, and the one without stayed translated for seconds: Safari's page and the window server
   once did, and scrolling fell from 60 pictures a second to 33 and back, by whichever had it. */
#define WAYS 4
static uint32_t ways = WAYS, sets = BUSY / WAYS; /* fewer for testing: HV_DIRECT_WAYS, HV_DIRECT_SETS */
static struct Busy *busy_of(uint64_t ttbr0) {
    struct Busy *set = &busy[((ttbr0 >> 14) ^ (ttbr0 >> 22) ^ (ttbr0 >> 48)) % sets * WAYS], *least = set;
    for (uint32_t i = 0; i < ways; i++)
        if (set[i].ttbr0 == ttbr0) return &set[i];
    uint64_t t = now();
    for (uint32_t i = 1; i < ways; i++)
        if (busy_now(&set[i], t) < busy_now(least, t)) least = &set[i];
    return least;
}
void hv_direct_ran(HvCpu *cpu) {
    if (!cpu->direct_el0_at) return;
    uint64_t t = now(), dt = t - cpu->direct_el0_at;
    cpu->direct_el0_at = 0;
    struct Busy *b = busy_of(cpu->ttbr0_el1);
    if (b->ttbr0 != cpu->ttbr0_el1) {
        if (busy_now(b, t) > dt) return;
        *b = (struct Busy){.ttbr0 = cpu->ttbr0_el1, .at = t};
    }
    uint64_t halves = (t - b->at) >> HALF;
    if (halves) {
        uint32_t h = halves > 31 ? 31 : (uint32_t)halves;
        b->ticks = busy_now(b, t), b->n >>= h, b->bad >>= h, b->at = t;
    }
    b->ticks += dt, b->n++;
}
static Space *space_of(uint64_t ttbr0) {
    if (spaces[HERE].owner == ttbr0) return &spaces[HERE];
    for (int i = 1; i < nuse; i++)
        if (__atomic_load_n(&spaces[i].owner, __ATOMIC_SEQ_CST) == ttbr0) return &spaces[i];
    return NULL;
}
/* It has memory up there (is_high): seen when it is to get a space, or when it, or the kernel for it, first touches some. */
static void note_high(uint64_t ttbr0) {
    struct Busy *b = busy_of(ttbr0);
    Space *s = space_of(ttbr0);
    if (s && !s->high) __atomic_store_n(&s->high, 1, __ATOMIC_RELAXED);
    if (b->ttbr0 != ttbr0 || b->unsuited == ~0ull) return;
    b->unsuited = ~0ull;
    COUNT(high, 1);
}
void hv_direct_high(HvCpu *cpu) { /* what the TLB fill saw (mmu.c), which itself may not do more than remember it */
    uint64_t ttbr0 = cpu->high_ttbr0;
    cpu->high_ttbr0 = 0;
    if (hv_direct) note_high(ttbr0);
}
static void look_again(uint16_t asid) {
    for (int i = 0; i < BUSY; i++)
        if (busy[i].unsuited == ~0ull && busy[i].ttbr0 >> 48 == asid) busy[i].unsuited = 0;
}
static int may_not(HvCpu *cpu, Space *s) {
    if (__atomic_load_n(&s->high, __ATOMIC_RELAXED) == 2) __atomic_store_n(&s->high, is_high(cpu->ttbr0_el1, cpu->tcr_el1), __ATOMIC_RELAXED);
    return s->high;
}
static int worth_it(HvCpu *cpu) {
    uint64_t t = now(), me = cpu->ttbr0_el1;
    if (!cpu->direct_el0_at) cpu->direct_el0_at = t;
    struct Busy *b = busy_of(me);
    int no;
    Space *s = space_of(me);
    if (s && __builtin_expect(s->high, 0) && may_not(cpu, s)) no = 5;
    else if (s) no = b->ttbr0 != me ? 0 : t < b->unsuited ? 5 : b->n < 100 || b->ticks >= (uint64_t)b->n * stay_at ? 0 : 7;
    else no = b->ttbr0 != me ? 1 : t < b->unsuited ? 5 : t < b->later ? 4 : busy_now(b, t) < busy_min ? 2 : b->ticks < (uint64_t)b->n * come_at ? 3 : 0;
    cpu->why_not = (uint8_t)no;
    if (no) cpu->direct_no_at = cpu->direct_el0_at;
    return !no;
}
/* How busy the process that has a space is, in time it would take translated. */
static uint64_t owner_busy(uint64_t owner, uint64_t t) {
    const struct Busy *b = busy_of(owner);
    return b->ttbr0 == owner ? busy_now(b, t) * 2 : 0;
}

/* ---- from one space to another ---- */

/* On this process's own stack: the thread is elsewhere, and this copy of it sleeps until it comes back. Its thread-local
   variables are in use there meanwhile, so nothing here looks at them. */
static long sys3(long n, long a, long b, long c) {
    register long x8 __asm__("x8") = n, x0 __asm__("x0") = a, x1 __asm__("x1") = b, x2 __asm__("x2") = c;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2) : "memory", "cc");
    return x0;
}
static uint64_t *sleep_here(void *arg) {
    char c;
    struct Twin *t = arg;
    while (sys3(__NR_read, t->rd, (long)&c, 1) != 1) {}
    __atomic_store_n(&t->awake, 1, __ATOMIC_SEQ_CST);
    return &slots[t->slot].sp;
}
/* A pipe and not a futex: waking its reader tells the scheduler that the writer is about to sleep, so the thread stays on
   its core (Fold7: 5 to 7 us with work in between; a futex woke another core, 12 to 25). */
static uint64_t *leave_here(void *arg) {
    struct Twin *t = arg;
    int wr = spaces[slots[t->slot].to].t[t->slot].wr;
    __atomic_store_n(&t->awake, 0, __ATOMIC_SEQ_CST); /* before the other one is: from then on a kick here must not look at what is thread-local */
    while (sys3(__NR_write, wr, (long)"", 1) != 1) {}
    return sleep_here(arg);
}
__attribute__((noinline)) static void hop(int to) {
    HvThread *me = hv_me();
    uint64_t t0 = now();
    struct Twin *t = &spaces[me->here].t[th.slot];
    slots[t->slot].to = to;
    hv_space_hop(&slots[t->slot].sp, t->stack, leave_here, t);
    me->here = to;
    COUNT(t_hop, now() - t0);
}
void hv_direct_home(void) {
    if (!HERE) return;
    COUNT(homes, 1);
    hop(0);
}

/* ---- making them ---- */

/* This program or library, its pointers to others (its GOT and other constants with addresses in them), and those others. */
static struct { uint64_t a, b; } relro, others[768];
static int nothers;
static int look_at_images(struct dl_phdr_info *i, size_t size, void *arg) {
    (void)size, (void)arg;
    uint64_t a = ~0ull, b = 0;
    for (int k = 0; k < i->dlpi_phnum; k++) {
        const ElfW(Phdr) *p = &i->dlpi_phdr[k];
        uint64_t v = i->dlpi_addr + p->p_vaddr;
        if (p->p_type == PT_LOAD && v < a) a = v;
        if (p->p_type == PT_LOAD && v + p->p_memsz > b) b = v + p->p_memsz;
    }
    uint64_t me = (uint64_t)(uintptr_t)&hv_direct;
    if (me < a || me >= b) {
        if (b && nothers < 768) others[nothers].a = a, others[nothers++].b = b;
        return 0;
    }
    image.a = a & ~4095ull, image.b = (b + 4095) & ~4095ull;
    for (int k = 0; k < i->dlpi_phnum; k++) {
        const ElfW(Phdr) *p = &i->dlpi_phdr[k];
        if (p->p_type == PT_GNU_RELRO) relro.a = (i->dlpi_addr + p->p_vaddr) & ~4095ull, relro.b = (i->dlpi_addr + p->p_vaddr + p->p_memsz + 4095) & ~4095ull;
    }
    return 0;
}
static int of_another(uint64_t v) {
    if (v >= holes[1].a && v < holes[1].b) return 1;
    for (int i = 0; i < nothers; i++)
        if (v >= others[i].a && v < others[i].b) return 1;
    return 0;
}
static void give_up(uint64_t a, uint64_t b) {
    if (a < b && syscall(__NR_munmap, a, b - a) != 0) syscall(__NR_exit_group, 97);
}
static void set_tp(uint64_t tp) { __asm__ volatile("msr tpidr_el0, %0" : : "r"(tp)); }

/* A copy of our process gives up all but the engine: libraries, heaps, thread-local storage, the vDSO. */
static void settle(void) {
    if (syscall(__NR_mprotect, relro.a, relro.b - relro.a, PROT_READ | PROT_WRITE) != 0) syscall(__NR_exit_group, 96);
    for (uint64_t *w = (uint64_t *)(uintptr_t)relro.a; w < (uint64_t *)(uintptr_t)relro.b; w++)
        if (of_another(*w)) *w |= HV_NOT_HERE;
    syscall(__NR_mprotect, relro.a, relro.b - relro.a, PROT_READ);
    give_up(65536, OURS);
    give_up(ours_end, image.a > ours_end ? image.a : 1ull << 39);
    if (image.a > ours_end) give_up(image.b, 1ull << 39);
    /* The kernel would have handlers return through the vDSO. */
    struct { void *h; unsigned long flags; void *r; uint64_t mask; } sa = {(void *)hv_direct_signal, SA_SIGINFO | SA_ONSTACK | 0x800 /* SA_EXPOSE_TAGBITS */ | 0x04000000 /* SA_RESTORER */ | SA_RESTART | SA_NODEFER /* a fault in the handler is said, too */, (void *)hv_direct_restorer, ~0ull};
    static const int sigs[] = {SIGSEGV, SIGBUS, SIGILL, SIGTRAP, KICK};
    for (int i = 0; i < 4; i++) sa.mask &= ~(1ull << (sigs[i] - 1));
    for (int i = 0; i < 5; i++) syscall(__NR_rt_sigaction, sigs[i], &sa, NULL, 8);
}

/* A thread of a copy begins. */
static uint64_t *twin(void *arg) {
    struct Twin *t = arg;
    set_tp(t->tp);
    int here = t->space;
    stack_t ss = {.ss_sp = t->sigstack, .ss_size = SIGSTACK - 65536};
    int ok = syscall(__NR_sigaltstack, &ss, NULL) == 0;
    Frame *fr = t->fr = (Frame *)(void *)(t->sigstack + SIGSTACK - 65536);
    uint64_t mask = 0;
    syscall(__NR_rt_sigprocmask, SIG_BLOCK, NULL, &mask, 8);
    mask |= 1ull << (KICK - 1); /* kicks count only while a program runs */
    syscall(__NR_rt_sigprocmask, SIG_SETMASK, &mask, NULL, 8);
    mask &= ~(1ull << (KICK - 1));
    memcpy(&fr->uc.uc_sigmask, &mask, sizeof mask);
    fr->uc.uc_stack = ss;
    struct fpsimd_context *fp = (struct fpsimd_context *)(void *)fr->uc.uc_mcontext.__reserved;
    fp->head.magic = FPSIMD_MAGIC, fp->head.size = sizeof *fp;
    /* Pointer authentication off, so its instructions do what they do in translated code: nothing. */
    ok &= syscall(__NR_prctl, 60 /* PR_PAC_SET_ENABLED_KEYS */, 0xf, 0, 0, 0) == 0;
    t->tid = (int)syscall(__NR_gettid);
    if (ok && __atomic_add_fetch(&spaces[here].ready, 1, __ATOMIC_SEQ_CST) == nslots) __atomic_add_fetch(&nready, 1, __ATOMIC_SEQ_CST);
    return sleep_here(t);
}
static uint64_t *settled(void *arg) {
    Space *s = arg;
    set_tp(s->t[0].tp);
    syscall(__NR_prctl, PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
    s->pid = (int)syscall(__NR_getpid);
    if (syscall(__NR_mmap, GATE(32), 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) != (long)GATE(32)) syscall(__NR_exit_group, 95);
    *(uint64_t *)GATE(32) = TAG(s - spaces);
    for (int j = 1; j < nslots; j++) hv_space_twin(s->t[j].stack, twin, &s->t[j], s->t[j].tp);
    return twin(&s->t[0]);
}
/* The first copy; the others are copies of it, small as it then is. */
static uint64_t *first_copy(void *arg) {
    set_tp(((Space *)arg)->t[0].tp);
    syscall(__NR_prctl, PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
    /* In a release app a process's /proc is closed even to the app's others: the engine reads the copies' CPU time (the app's
       display showed 13 % for 350 %, 2026-12-28) and major faults (balloon_auto.c) there. The next copies have it from this one. */
    syscall(__NR_prctl, PR_SET_DUMPABLE, 1, 0, 0, 0);
    settle();
    for (int i = 2; i < nspaces; i++) hv_space_fork(spaces[i].t[0].stack, settled, &spaces[i], 0x8000 /* CLONE_PARENT */ | SIGCHLD);
    return settled(arg);
}

/* The CPUs' gates, at the end of copy_fd. */
static void make_gates(void) {
    size_t code = (size_t)(hv_gate_data - hv_gate);
    uint8_t *w = mmap(NULL, 32 * 4096, PROT_READ | PROT_WRITE, MAP_SHARED, copy_fd, (off_t)(max_copies * PG));
    if (w == MAP_FAILED) return;
    for (int i = 0; i < mach->ncpus && i < 32; i++) {
        if (!mach->cpus[i]) return;
        uint64_t data[4] = {(uint64_t)(uintptr_t)mach->cpus[i], (uint64_t)(uintptr_t)hv_direct_by_gate, hv_android_cnt_mult, (uint64_t)(uintptr_t)hv_counter_offset_at};
        uint64_t tag = (uint64_t)(hv_gate_space - hv_gate);
        uint32_t ldr = 0x58000010u | (uint32_t)(((32 - i) * 4096 - tag) / 4) << 5; /* ldr x16, GATE(32) */
        memcpy(w + i * 4096, hv_gate, code), memcpy(w + i * 4096 + code, data, sizeof data), memcpy(w + i * 4096 + tag, &ldr, 4);
    }
    munmap(w, 32 * 4096);
    __asm__ volatile("dsb ish\n isb");
    void *at = mmap((void *)(uintptr_t)HV_FIX_GATES, 32 * 4096, PROT_READ | PROT_EXEC, MAP_SHARED | 0x100000 /* MAP_FIXED_NOREPLACE */, copy_fd, (off_t)(max_copies * PG));
    if ((uint64_t)(uintptr_t)at != HV_FIX_GATES) return;
    int want = getenv("HV_DIRECT_GATES") ? atoi(getenv("HV_DIRECT_GATES")) : 3;
    if (hv_knob[HV_K_VCLOCK] || hv_counter_step) want &= ~2;
    gates = want;
}

static int make_spaces(void) {
    make_gates();
    for (int i = 0; i < nspaces; i++)
        for (int j = 0; j < nslots; j++) {
            struct Twin *t = &spaces[i].t[j];
            t->no_kicks = 1;
            int p[2];
            if (syscall(__NR_pipe2, p, O_CLOEXEC) != 0) return -1;
            t->rd = p[0], t->wr = p[1], t->space = i, t->slot = j;
            uint8_t *mem = hv_shared_calloc(1, 65536 + 2 * SIGSTACK);
            if (!mem) return -1;
            mem = (uint8_t *)(((uintptr_t)mem + SIGSTACK - 1) & ~(uintptr_t)(SIGSTACK - 1)); /* so hv_direct_signal finds its start */
            t->sigstack = mem, t->stack = mem + SIGSTACK + 65536 - HV_TP_BYTES;
            t->tp = (uint64_t)(uintptr_t)(t->stack + HV_TP_BYTES / 2);
            ((void **)(uintptr_t)t->tp)[HV_TP_SLOT] = slots[j].me;
            *(uint64_t *)(void *)mem = t->tp, *(struct Twin **)(void *)(mem + 8) = t; /* for hv_direct_signal, .._on_signal */
        }
    spaces[0].pid = (int)getpid();
    spaces[1].pid = (int)hv_space_fork(spaces[1].t[0].stack, first_copy, &spaces[1], SIGCHLD);
    return spaces[1].pid > 0 ? 0 : -1;
}

static long futex(int *at, int op, int val) { return syscall(__NR_futex, at, op, val, NULL, NULL, 0); }

void hv_direct_start(int nthreads, int slot) {
    if (!hv_direct) return;
    th.slot = slot;
    slots[slot].me = hv_me();
    if (!hv_in_shared(__builtin_frame_address(0))) {
        fprintf(stderr, "direct: a CPU's stack is not shared memory: everything is translated\n");
        hv_direct = 0;
    }
    __atomic_add_fetch(&arrived, 1, __ATOMIC_SEQ_CST);
    futex(&arrived, 1 /* FUTEX_WAKE */, 1);
    if (slot) { /* the copies are of a moment when it stands here */
        while (!__atomic_load_n(&forked, __ATOMIC_SEQ_CST)) futex(&forked, 0 /* FUTEX_WAIT */, 0);
        return;
    }
    for (int v; (v = __atomic_load_n(&arrived, __ATOMIC_SEQ_CST)) < nthreads;) futex(&arrived, 0, v);
    nslots = nthreads;
    dl_iterate_phdr(look_at_images, NULL);
    ours_end = (HV_FIX_RAM + mach->main_ram->size + (1ull << 30)) & ~((1ull << 30) - 1);
    if (hv_direct && (!relro.b || in_holes((uint64_t)(uintptr_t)&hv_direct) || !hv_in_shared(slots[0].me))) {
        fprintf(stderr, "direct: the engine was loaded where guest programs live (%p): everything is translated\n", (void *)&hv_direct);
        hv_direct = 0;
    }
    if (hv_direct && make_spaces() != 0) {
        fprintf(stderr, "direct: no copies of the process (%s): everything is translated\n", strerror(errno));
        hv_direct = 0;
    }
    __atomic_store_n(&forked, 1, __ATOMIC_SEQ_CST);
    futex(&forked, 1, 1 << 30);
}

void hv_direct_end(void) {
    hv_direct_home();
    __atomic_store_n(&nready, 0, __ATOMIC_SEQ_CST);
    for (int i = 1; hv_direct && i < nspaces; i++)
        if (spaces[i].pid > 0) kill(spaces[i].pid, SIGKILL), waitpid(spaces[i].pid, NULL, 0);
    hv_direct = 0;
}

/* A copy that is gone (Android ends processes of an app that is not in front, and those over 32 in all) with a guest CPU in it
   took that with it: better the whole machine at once. Else the others do without it. */
void hv_direct_watch(void) {
    static uint32_t lost;
    if (!hv_direct) return;
    for (int i = 1; i < nspaces; i++) {
        int status = 0;
        if (spaces[i].pid <= 0 || waitpid(spaces[i].pid, &status, WNOHANG) != spaces[i].pid) continue;
        fprintf(stderr, "direct: process %d of ours is gone (status %x, %d of %d ready)\n", spaces[i].pid, status, __atomic_load_n(&nready, __ATOMIC_SEQ_CST), nspaces - 1);
        spaces[i].pid = 0;
        pthread_mutex_lock(&claim_mu);
        __atomic_store_n(&spaces[i].ready, -1, __ATOMIC_SEQ_CST);
        __atomic_store_n(&spaces[i].owner, 0, __ATOMIC_SEQ_CST);
        pthread_mutex_unlock(&claim_mu);
        lost |= 1u << i;
    }
    for (int k = 0; lost && nready && k < nslots; k++) /* also one that was on its way there */
        if (lost >> __atomic_load_n(&slots[k].to, __ATOMIC_SEQ_CST) & 1) fprintf(stderr, "direct: CPU %d was in it: the machine stops here\n", k), abort();
}

int hv_direct_wants(HvCpu *cpu) {
    if (__builtin_expect(cpu->high_ttbr0 != 0, 0)) hv_direct_high(cpu);
    if (cpu->el || cpu->direct_skip || cpu->step || cpu->pc >> 39 || !nready) return 0;
    if (cpu->direct_el0_at && cpu->direct_no_at == cpu->direct_el0_at) return 0; /* translated code comes by here up to millions of times a second */
    if ((cpu->tcr_el1 >> 14 & 3) != 2 || !(cpu->sctlr_el1 & 1)) return 0;            /* 16 KB pages */
    uint32_t fpen = (cpu->cpacr_el1 >> 20) & 3;
    if ((cpu->x[18] && !is_gate(cpu->x[18])) || cpu->tpidr_el0 != cpu->index) return cpu->why_not = 6, 0; /* it uses x18 itself; not the CPU's number */
    if (hv_direct == 1) {
        Space *s = space_of(cpu->ttbr0_el1);
        return fpen == 3 && !(s && may_not(cpu, s));
    }
    return fpen == 3 && worth_it(cpu);
}

/* The space of this CPU's process, held (running) until it is given back; NULL: none free. */
static Space *claim(HvCpu *cpu) {
    uint64_t me = cpu->ttbr0_el1;
    uint32_t bit = 1u << th.slot;
    Space *s = space_of(me);
    if (s) {
        s->t[th.slot].cpu = cpu;
        __atomic_fetch_or(&s->running, bit, __ATOMIC_SEQ_CST);
        if (__atomic_load_n(&s->owner, __ATOMIC_SEQ_CST) == me) {
            if (__builtin_expect(s->ended, 0)) __atomic_store_n(&s->ended, 0, __ATOMIC_RELAXED); /* not at all */
            return s;
        }
        __atomic_fetch_and(&s->running, ~bit, __ATOMIC_SEQ_CST);
    }
    if (is_high(me, cpu->tcr_el1)) {
        note_high(me);
        return NULL;
    }
    pthread_mutex_lock(&claim_mu);
    for (int i = 1; i < nuse; i++)
        if (spaces[i].owner == me) { /* another CPU was quicker */
            s = &spaces[i];
            s->t[th.slot].cpu = cpu;
            __atomic_fetch_or(&s->running, bit, __ATOMIC_SEQ_CST);
            pthread_mutex_unlock(&claim_mu);
            return s;
        }
    uint32_t no = 0;
    uint64_t t = now(), least = 0;
    for (;;) { /* a free one, or the one of the least busy process that nobody runs in */
        s = NULL;
        for (int i = 1; i < nuse; i++) {
            Space *q = &spaces[i];
            if ((no >> i & 1) || __atomic_load_n(&q->ready, __ATOMIC_SEQ_CST) != nslots || __atomic_load_n(&q->running, __ATOMIC_SEQ_CST)) continue;
            if (!q->owner) { s = q; break; }
            uint64_t b = __atomic_load_n(&q->ended, __ATOMIC_RELAXED) ? 0 : owner_busy(q->owner, t);
            if (!s || b < least) s = q, least = b;
        }
        if (s && s->owner && hv_direct != 1 && busy_now(busy_of(me), t) < least * 2 + busy_min) { /* not worth another's place: ask again in 10 ms */
            busy_of(me)->later = t + 192000;
            s = NULL;
        }
        if (!s) break;
        uint64_t old = __atomic_exchange_n(&s->owner, 0, __ATOMIC_SEQ_CST);
        if (!__atomic_load_n(&s->running, __ATOMIC_SEQ_CST)) break;
        __atomic_store_n(&s->owner, old, __ATOMIC_SEQ_CST); /* its process is just coming */
        no |= 1u << (s - spaces);
    }
    if (s) {
        /* The owner first, then the tables: a TLBI sees the new owner, or its change of the tables is seen here. Another CPU
           with this process waits for mu, for the space is stale until the comparison is done. */
        pthread_mutex_lock(&s->mu);
        s->t[th.slot].cpu = cpu;
        __atomic_fetch_or(&s->running, bit, __ATOMIC_SEQ_CST);
        __atomic_add_fetch(&s->want, 1, __ATOMIC_SEQ_CST);
        __atomic_store_n(&s->owner, me, __ATOMIC_SEQ_CST);
        s->ended = s->high = 0;
        COUNT(switches, 1);
        pthread_mutex_unlock(&s->mu); /* the comparison itself comes in catch_up: what both have alike (the shared region) stays */
    }
    pthread_mutex_unlock(&claim_mu);
    return s;
}

/* The pages guests' aborts were about: when a program is back where it was, its page is there now (macOS handled the abort),
   and mapping it before it runs spares the signal. */
#define NMISS 256
static struct { uint64_t ttbr0, pc, va; uint32_t acc; } miss[NMISS];
static uint32_t miss_at(const HvCpu *cpu) { return (uint32_t)((cpu->pc >> 2) ^ (cpu->pc >> 12) ^ (cpu->ttbr0_el1 >> 14)) & (NMISS - 1); }

int hv_direct_pid(int i) { return hv_direct && spaces && i + 1 < nspaces ? spaces[i + 1].pid : 0; }

int hv_direct_tids(int32_t *out, int max) {
    int n = 0;
    for (int i = 1; hv_direct && nready && i < nspaces; i++)
        for (int k = 0; k < nslots && n < max; k++)
            if (spaces[i].t[k].tid) out[n++] = spaces[i].t[k].tid;
    return n;
}

int hv_direct_run(HvCpu *cpu) {
    uint64_t t0 = now();
    enum { HOPPING = 11, CATCHING_UP, FAULTS, IN_AND_OUT }; /* why_not, for HV_STATS */
    cpu->why_not = IN_AND_OUT;
    Space *s = claim(cpu);
    COUNT(t_claim, now() - t0);
    if (!s) {
        cpu->why_not = 8;
        cpu->direct_skip = 1;
        return HV_DIRECT_NO;
    }
    if (s - spaces != HERE) {
        COUNT(hops, 1);
        cpu->why_not = HOPPING;
        hop((int)(s - spaces));
        cpu->why_not = IN_AND_OUT;
    }
    cpu->direct_space = (uint8_t)(s - spaces), cpu->direct_slot = (uint8_t)th.slot;
    if (hv_knob[HV_K_TEST1]) __atomic_add_fetch(&s->full, 1, __ATOMIC_SEQ_CST), __atomic_add_fetch(&s->want, 1, __ATOMIC_SEQ_CST); /* HV_K1=1 (testing): no page outlives a change of its PTE, as if every exception emptied the TLBs */
    if (stale(s) || __atomic_load_n(&s->npend, __ATOMIC_SEQ_CST)) cpu->why_not = CATCHING_UP, catch_up(s, cpu), cpu->why_not = IN_AND_OUT;
    uint32_t e = miss_at(cpu);
    if (__builtin_expect(miss[e].pc == cpu->pc && miss[e].ttbr0 == cpu->ttbr0_el1, 0)) {
        miss[e].pc = 0;
        uint64_t va = miss[e].va & ((1ull << 39) - 1);
        const Region *q = s->reg[va >> RSHIFT];
        if (!q || !has(q, (va >> 14) & (NPTE - 1)) || !(q->st[(va >> 14) & (NPTE - 1)] & (miss[e].acc == HV_ACC_READ ? M_R : miss[e].acc == HV_ACC_WRITE ? M_W : M_X))) {
            COUNT(ahead, 1);
            fault_in(cpu, miss[e].va, (HvAccess)miss[e].acc, 0);
        }
    }
    struct Twin *me = &s->t[th.slot];
    Frame *f = me->fr;
    mcontext_t *mc = &f->uc.uc_mcontext;
    uint64_t gate = GATE(cpu->index);
    /* From here on a kick is not lost: its handler blocks the next ones, which a gate cannot open again, but it says so. */
    __atomic_store_n(&cpu->direct_nogo, 0, __ATOMIC_SEQ_CST);
    /* Back from a system call that went through a gate: x17 is still free. */
    int by_gate = !__atomic_load_n(&me->no_kicks, __ATOMIC_SEQ_CST) && cpu->x[17] == cpu->pc - 8 && (gates & 1) && behind_gate(cpu);
    if (by_gate) {
        pstate_set(host_pst, cpu->pstate_extra);
        COUNT(gates, 1);
        goto ready;
    }
    memcpy(mc->regs, cpu->x, sizeof cpu->x);
    mc->regs[18] = gate;
    at_gate(cpu, cpu->pc, (uint64_t *)&mc->regs[17]);
    mc->sp = cpu->sp, mc->pc = cpu->pc, mc->pstate = (cpu->nzcv & 0xf0000000u) | (cpu->pstate_extra & PST);
    struct fpsimd_context *fp = (struct fpsimd_context *)(void *)mc->__reserved;
    uint64_t fpcr, fpsr;
    __asm__ volatile("mrs %0, fpcr\n mrs %1, fpsr" : "=r"(fpcr), "=r"(fpsr)); /* the guest's: they stay in the CPU while hv_run runs */
    fp->fpcr = (uint32_t)fpcr, fp->fpsr = (uint32_t)fpsr;
    memcpy(fp->vregs, cpu->v, sizeof cpu->v);
ready:
    __asm__ volatile("mov %0, x18" : "=r"(cpu->direct_x18));
    cpu->direct_tp = me->tp;
    COUNT(runs, 1);
    COUNT(pst[cpu->pstate_extra >> 12 & 1][cpu->pstate_extra >> 24 & 1], 1);
    cpu->excl_addr = ~0ull;
    /* The software TLB rests meanwhile: other CPUs' TLBIs need not wait for this one (hv_cpu_sync), it catches up after. */
    HvPerCpu *p = cpu->pc_state;
    __atomic_store_n(&p->tlb_live, 0, __ATOMIC_SEQ_CST);
    hv_cpu_ack_wake(cpu);
    th.why = HV_DIRECT_KICK, th.soon = 0, th.va = 0;
    t0 = now();
    int through = 0;
    if (may_run(cpu, s)) {
        through = hv_direct_enter(cpu, f, by_gate ? gate : 0, &me->no_kicks);
        if (cpu->in_direct) away(cpu); /* through its gate, or a kick was quicker */
        if (through) {
            uint64_t is = pstate_now();
            cpu->pstate_extra = (cpu->pstate_extra & ~PST) | is;
            pstate_set(is, host_pst);
            const uint32_t *p = word_at(cpu, cpu->x[17]);
            cpu->pc = cpu->x[17]; /* .. or, if the page changed meanwhile, the translator does it from there */
            if (p && p[1] == 0xd4001001u && is_mov_x16(p[0])) cpu->x[16] = x16_of(p[0]), cpu->pc += 4, th.why = HV_DIRECT_EXC, th.insn = p[1];
            else th.why = HV_DIRECT_INSN;
            COUNT(svc, 1);
        }
    }
    COUNT(t_run, now() - t0);
    int why = th.why;
    __atomic_fetch_and(&s->running, ~(1u << th.slot), __ATOMIC_SEQ_CST);
    __atomic_store_n(&p->tlb_live, 1, __ATOMIC_SEQ_CST);
    hv_cpu_process_requests(cpu);
    if (why == HV_DIRECT_EXC) {
        hv_exception_insn(cpu, th.insn, cpu->pc);
    } else if (why == HV_DIRECT_INSN) {
        cpu->why_not = 9;
        cpu->direct_skip = 1;
        if (__builtin_expect(th.va << 8 >> 47 && !(th.va << 8 >> 55), 0)) note_high(cpu->ttbr0_el1);
        struct Busy *b = busy_of(cpu->ttbr0_el1);
        /* A program that lives on what cannot run here: not for the next 2 s. A new one stops hundreds of times at the constants among
           its code, which is soon over: it used to count, and a busy one stayed translated for as long as it ran. */
        if (!th.soon && b->ttbr0 == cpu->ttbr0_el1 && ++b->bad > 200 && b->bad > b->n / 2) b->bad = 0, b->unsuited = now() + 38400000;
    } else if (why == HV_DIRECT_ABORT) {
        e = miss_at(cpu);
        miss[e].pc = cpu->pc, miss[e].ttbr0 = cpu->ttbr0_el1, miss[e].va = th.va, miss[e].acc = (uint32_t)th.acc;
        hv_raise_abort(cpu, th.acc == HV_ACC_EXEC, th.va, th.insn, th.acc == HV_ACC_WRITE, 0, cpu->pc);
        return HV_DIRECT_EXC;
    }
    return why;
}

void *hv_direct_stack(size_t size) {
    uint8_t *p = hv_share_on() ? hv_shared_calloc(1, size + 16384) : NULL;
    return p ? (void *)(((uintptr_t)p + 16383) & ~(uintptr_t)16383) : NULL;
}

int hv_direct_init(HvMachine *m, int fd) {
    const char *want = getenv("HV_DIRECT");
    if (!hv_share_on() || !want || !atoi(want)) return -1; /* the app's process is always loaded for it */
    if (getenv("HV_DIRECT_BUSY")) busy_min = (uint64_t)atoi(getenv("HV_DIRECT_BUSY")) * 192 / 10; /* us */
    if (getenv("HV_DIRECT_STRETCH")) come_at = (uint32_t)atoi(getenv("HV_DIRECT_STRETCH")) * 192 / 10000, stay_at = come_at * 7 / 8; /* ns */
    if (getenv("HV_DIRECT_WAYS")) ways = (uint32_t)atoi(getenv("HV_DIRECT_WAYS")) % (WAYS + 1);
    if (getenv("HV_DIRECT_SETS")) sets = (uint32_t)(atoi(getenv("HV_DIRECT_SETS")) - 1) % (BUSY / WAYS) + 1;
    if (getenv("HV_DIRECT_AROUND")) around = atoi(getenv("HV_DIRECT_AROUND"));
    if (getenv("HV_DIRECT_SPACES")) nspaces = atoi(getenv("HV_DIRECT_SPACES")) + 1;
    if (nspaces < 2 || nspaces > NSPACE) nspaces = 20;
    nuse = nspaces;
    uint64_t ctr;
    __asm__("mrs %0, ctr_el0" : "=r"(ctr));
    const char *no = !m->fix ? "the engine's tables are not where they should be" : fd < 0 ? "guest RAM is no file"
                   : !(host_caps() >> 30 & 1) ? "a CPU without pointer authentication" /* macOS's own programs are full of it */
                   : !((ctr >> 28) & 1) || !((ctr >> 29) & 1) ? "caches that want cleaning" : NULL; /* not written yet */
    mach = m, ram_fd = fd;
    size_t n = m->main_ram->npages;
    max_copies = 65536;
    if (!no) {
        copy_fd = (int)syscall(__NR_memfd_create, "hv-code", 1u);
        copies = copy_fd >= 0 && ftruncate(copy_fd, (off_t)(max_copies * PG + 32 * 4096)) == 0 ? hv_fix_map(HV_FIX_COPIES, max_copies * PG, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_NORESERVE, copy_fd) : MAP_FAILED;
        page_copy = hv_shared_calloc(n, 4), copy_free = hv_shared_calloc(max_copies, 4), seen = hv_shared_calloc(max_copies, sizeof *seen), spaces = hv_shared_calloc((size_t)nspaces, sizeof *spaces);
        /* Memory that runs but cannot be read (FEAT_PAN3): a system call that reads it fails. */
        int p[2];
        void *x = copies == MAP_FAILED ? MAP_FAILED : mmap(NULL, PG, PROT_EXEC, MAP_SHARED, copy_fd, 0);
        if (x == MAP_FAILED || syscall(__NR_pipe2, p, O_CLOEXEC) != 0) {
            no = "no memory that only runs";
        } else {
            if (syscall(__NR_write, p[1], x, 1) != -1) no = "no memory that only runs";
            close(p[0]), close(p[1]), munmap(x, PG);
        }
        if (copies == MAP_FAILED || !page_copy || !copy_free || !spaces) no = "no memory";
        for (int i = 1; !no && i < nspaces; i++)
            if (!(spaces[i].rev = hv_shared_calloc(n, 4))) no = "no memory";
    }
    if (no) {
        fprintf(stderr, "direct: %s: everything is translated\n", no);
        return -1;
    }
    hv_mutex_init(&code_mu, 0), hv_mutex_init(&claim_mu, 0);
    for (int i = 0; i < nspaces; i++) hv_mutex_init(&spaces[i].mu, 0);
    has_dit = host_caps() >> 24 & 1, has_ssbs = host_caps() >> 28 & 1, host_pst = pstate_now();
    hv_direct = atoi(want);
    return 0;
}

int hv_direct_away(void) { return HERE != 0; }

/* Settings of the running machine, to compare them in one. */
/* The gates open or shut while programs run (shut: a signal for each system call again, to see what they are worth). */
static void open_gates(int open) {
    uint8_t *w = gates ? mmap(NULL, 32 * 4096, PROT_READ | PROT_WRITE, MAP_SHARED, copy_fd, (off_t)(max_copies * PG)) : MAP_FAILED;
    if (w == MAP_FAILED) return;
    for (int i = 0; i < mach->ncpus && i < 32; i++) {
        uint32_t *p = (uint32_t *)(void *)(w + i * 4096);
        __atomic_store_n(p, open ? 0xd503201fu : TRAP_INSN, __ATOMIC_SEQ_CST);
        __builtin___clear_cache((char *)p, (char *)(p + 1));
    }
    munmap(w, 32 * 4096);
}
int hv_direct_knob(const char *name, int v) {
    if (!hv_direct || strncmp(name, "HV_DIRECT_", 10)) return 0;
    if (!strcmp(name + 10, "BUSY")) busy_min = (uint64_t)v * 192 / 10; /* us */
    else if (!strcmp(name + 10, "GATES")) open_gates(v);
    else if (!strcmp(name + 10, "REMAP")) remap = v != 0;
    else if (!strcmp(name + 10, "USE")) nuse = v < 1 || v >= nspaces ? nspaces : v + 1;
    else if (!strcmp(name + 10, "AROUND")) around = v < 1 || v > 64 || (v & (v - 1)) ? 4 : v;
    else if (!strcmp(name + 10, "STRETCH")) come_at = (uint32_t)v * 192 / 10000, stay_at = come_at * 7 / 8; /* ns */
    else return 0;
    return 1;
}

void hv_direct_stats(void) {
    if (!hv_direct) return;
    uint32_t mapped = 0;
    for (int i = 1; i < nspaces; i++) mapped += spaces[i].nmapped;
    fprintf(stderr, "direct: programs with memory above 39 bits %llu, raced %llu, runs %llu (by gate %llu), svc %llu, mrs %llu, one insn %llu, aborts %llu, kicks %llu + %llu | faults %llu: %llu maps of %llu pages, now %u | owner changes %llu, hops %llu, home %llu, made to leave %llu, compares %llu, dropped %llu in %llu, everywhere %llu, mapped after aborts %llu, kept %llu, renewed %llu (TLBI page %llu range %llu, compare %llu, other owner %llu; pages invalid %llu, not young %llu, other %llu) | code pages %llu, copies %llu, read by the translator %llu, then directly %llu | C library %llu\n",
            (unsigned long long)st.high, (unsigned long long)st.raced, (unsigned long long)st.runs, (unsigned long long)st.gates, (unsigned long long)st.svc, (unsigned long long)st.mrs, (unsigned long long)st.insn, (unsigned long long)st.aborts, (unsigned long long)st.kicks, (unsigned long long)st.again,
            (unsigned long long)st.segv, (unsigned long long)st.maps, (unsigned long long)st.mapped, mapped, (unsigned long long)st.switches, (unsigned long long)st.hops, (unsigned long long)st.homes,
            (unsigned long long)st.evicts, (unsigned long long)st.compares, (unsigned long long)st.dropped, (unsigned long long)st.unmaps, (unsigned long long)st.whole, (unsigned long long)st.ahead, (unsigned long long)st.kept, (unsigned long long)st.renewed, (unsigned long long)st.by[0], (unsigned long long)st.by[1], (unsigned long long)st.by[2], (unsigned long long)st.by[3], (unsigned long long)st.by[4], (unsigned long long)st.by[5], (unsigned long long)st.by[6],  (unsigned long long)st.scans, (unsigned long long)st.copies, (unsigned long long)st.xread, (unsigned long long)st.opened, (unsigned long long)st.called);
    fprintf(stderr, "direct: runs with SSBS off %llu (DIT on %llu), SSBS on %llu (DIT on %llu); the engine: SSBS %s, DIT %s\n", (unsigned long long)st.pst[0][0], (unsigned long long)st.pst[0][1], (unsigned long long)st.pst[1][0],
            (unsigned long long)st.pst[1][1], host_pst >> 12 & 1 ? "on" : "off", host_pst >> 24 & 1 ? "on" : "off");
    fprintf(stderr, "direct: TLBIs for everything %llu, for an ASID %llu; for one CPU %llu, %llu\n", (unsigned long long)st.all[0][0], (unsigned long long)st.all[0][1], (unsigned long long)st.all[1][0], (unsigned long long)st.all[1][1]);
    static const char *const why[9] = {"first time", "TLBI page", "range", "compared", "other owner", "no table", "all", "code", "fewer rights"};
    fprintf(stderr, "direct: faults because of (.. in the shared region):");
    for (int i = 0; i < 9; i++) fprintf(stderr, " %s %llu + %llu", why[i], (unsigned long long)st.gone[i][0], (unsigned long long)st.gone[i][1]);
    fprintf(stderr, "\n");
    static uint64_t last;
    uint64_t t = now();
    double k = 100.0 / (double)(t - last); /* % of one CPU */
    fprintf(stderr, "direct: %% of a CPU: programs %.0f (page faults %.0f), hops %.0f, catching up %.0f, claims %.0f, TLBIs %.0f, waiting for others to leave %.0f, code pages %.0f; in mmap %.1f, munmap %.1f\n", (double)st.t_run * k, (double)st.t_fault * k,
            (double)st.t_hop * k, (double)st.t_catch * k, (double)st.t_claim * k, (double)st.t_tlbi * k, (double)st.t_evict * k, (double)st.t_code * k, (double)st.t_map * k, (double)st.t_unmap * k);
    last = t;
    memset(&st, 0, sizeof st);
    print_sites();
    fprintf(stderr, "direct: TPIDR_EL0 of the CPUs");
    for (int i = 0; i < mach->ncpus; i++) if (mach->cpus[i]) fprintf(stderr, " %llx", (unsigned long long)mach->cpus[i]->tpidr_el0);
    fprintf(stderr, "; CNTKCTL %llx, counter offset %d\n", (unsigned long long)mach->cpus[0]->cntkctl_el1, hv_counter_has_offset);
}

#else
int hv_direct_init(HvMachine *m, int fd) { (void)m, (void)fd; return -1; }
void hv_direct_start(int nthreads, int slot) { (void)nthreads, (void)slot; }
void *hv_direct_stack(size_t size) { (void)size; return NULL; }
void hv_direct_watch(void) {}
void hv_direct_end(void) {}
void hv_direct_kick(HvCpu *cpu) { (void)cpu; }
void hv_direct_ran(HvCpu *cpu) { (void)cpu; }
int hv_direct_wants(HvCpu *cpu) { (void)cpu; return 0; }
int hv_direct_run(HvCpu *cpu) { (void)cpu; return HV_DIRECT_NO; }
void hv_direct_high(HvCpu *cpu) { cpu->high_ttbr0 = 0; }
void hv_direct_tlbi(HvCpu *cpu, uint32_t op1, uint32_t crm, uint32_t op2, uint64_t xt) { (void)cpu, (void)op1, (void)crm, (void)op2, (void)xt; }
void hv_direct_protect(HvRam *ram, uint64_t pg) { (void)ram, (void)pg; }
void hv_direct_code_changed(HvRam *ram, uint64_t pg) { (void)ram, (void)pg; }
void hv_direct_drop_all(void) {}
void hv_direct_check_all(void) {}
void hv_direct_stats(void) {}
int hv_direct_knob(const char *name, int v) { (void)name, (void)v; return 0; }
int hv_direct_away(void) { return 0; }
void hv_direct_home(void) {}
int hv_direct_pid(int i) { (void)i; return 0; }
int hv_direct_tids(int32_t *out, int max) { (void)out, (void)max; return 0; }
#endif
