/* The little of the C library that the engine uses all the time, on its own.

   Direct execution (core/direct.c) runs macOS's programs in copies of this process, at their own addresses. macOS puts a
   program's heap where Android puts the C library, the dynamic linker, thread-local storage and this very library, and a
   program that got such an address from its kernel read and wrote ours instead (seen: 8 crashes of macOS's daemons in 5
   minutes). So a copy has nothing there at all. What the engine's object files call by these names is therefore here
   (solo.syms, applied by the Makefile); its thread-local variables are "emulated" ones, found through one word; and any
   other call of the C library brings the thread back to the first process (direct.c: hv_direct_on_signal).

   No SIMD in this file: translated code calls some of it with the guest's registers live. */
#include "solo.h"

#include <errno.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdlib.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#include "../../core/shmem.h"

extern int hv_image_shared; /* shmem.c: the others see our variables */

/* ---- system calls ---- */

static inline long sys6(long n, long a, long b, long c, long d, long e, long f) {
    register long x8 __asm__("x8") = n, x0 __asm__("x0") = a, x1 __asm__("x1") = b, x2 __asm__("x2") = c, x3 __asm__("x3") = d, x4 __asm__("x4") = e, x5 __asm__("x5") = f;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory", "cc");
    return x0;
}
int *hv_solo_errno(void) {
    HvThread *t = hv_tp()[HV_TP_SLOT];
    return t && t->here ? &t->err : &errno;
}
static inline long result(long r) {
    if ((unsigned long)r < -4095ul) return r;
    *hv_solo_errno() = (int)-r;
    return -1;
}
long hv_solo_syscall(long n, ...) {
    va_list v;
    long a[6];
    va_start(v, n);
    for (int i = 0; i < 6; i++) a[i] = va_arg(v, long);
    va_end(v);
    return result(sys6(n, a[0], a[1], a[2], a[3], a[4], a[5]));
}
void *hv_solo_mmap(void *at, size_t n, int prot, int flags, int fd, off_t off) { return (void *)result(sys6(__NR_mmap, (long)at, (long)n, prot, flags, fd, off)); }
int hv_solo_munmap(void *at, size_t n) { return (int)result(sys6(__NR_munmap, (long)at, (long)n, 0, 0, 0, 0)); }
int hv_solo_madvise(void *at, size_t n, int what) { return (int)result(sys6(__NR_madvise, (long)at, (long)n, what, 0, 0, 0)); }
int hv_solo_sched_yield(void) { return (int)result(sys6(__NR_sched_yield, 0, 0, 0, 0, 0, 0)); }
int hv_solo_usleep(useconds_t us) {
    struct timespec t = {us / 1000000, (long)(us % 1000000) * 1000};
    return (int)result(sys6(__NR_nanosleep, (long)&t, 0, 0, 0, 0, 0));
}
int hv_solo_clock_gettime(clockid_t c, struct timespec *t) {
    HvThread *me = hv_tp()[HV_TP_SLOT];
    return me && me->here ? (int)result(sys6(__NR_clock_gettime, c, (long)t, 0, 0, 0, 0)) : clock_gettime(c, t);
}

/* ---- thread-local variables (-femulated-tls) ---- */

static pthread_key_t key;
static pthread_once_t key_once = PTHREAD_ONCE_INIT;
static void thread_ends(void *p) {
    HvThread *t = p;
    hv_tp()[HV_TP_SLOT] = NULL;
    for (int i = 0; i < HV_NVAR; i++)
        if (t->var[i] && (uintptr_t)t->var[i] - (uintptr_t)t >= sizeof *t) hv_shared_free(t->var[i]);
    hv_shared_free(t);
}
static void make_key(void) { pthread_key_create(&key, thread_ends); }
__attribute__((noinline, cold)) HvThread *hv_me_new(void) {
    pthread_once(&key_once, make_key);
    HvThread *t = hv_shared_calloc(1, sizeof *t);
    if (!t) abort();
    pthread_setspecific(key, t);
    return hv_tp()[HV_TP_SLOT] = t;
}

typedef struct Var { size_t size, align; uintptr_t index; const void *init; } Var; /* LLVM's */
static uint32_t nvars;
__attribute__((noinline, cold)) static void *new_var(Var *v) {
    uintptr_t i = __atomic_load_n(&v->index, __ATOMIC_ACQUIRE);
    if (!i) {
        uintptr_t none = 0;
        i = __atomic_add_fetch(&nvars, 1, __ATOMIC_RELAXED);
        if (!__atomic_compare_exchange_n(&v->index, &none, i, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) i = none;
    }
    HvThread *t = hv_me();
    if (i >= HV_NVAR || v->align > 64) abort();
    if (t->var[i]) return t->var[i];
    uint32_t at = (t->used + 15) & ~15u;
    uint8_t *p;
    if (v->align <= 16 && at + v->size <= sizeof t->small) p = t->small + at, t->used = at + (uint32_t)v->size;
    else p = hv_shared_calloc(1, v->size);
    if (!p) abort();
    for (size_t k = 0; v->init && k < v->size; k++) ((volatile uint8_t *)p)[k] = ((const uint8_t *)v->init)[k];
    return t->var[i] = p;
}
void *hv_emutls(Var *v) {
    HvThread *t = hv_tp()[HV_TP_SLOT];
    uintptr_t i = __atomic_load_n(&v->index, __ATOMIC_ACQUIRE);
    void *p;
    if (__builtin_expect(t && i && (p = t->var[i]) != NULL, 1)) return p;
    return new_var(v);
}

/* ---- locks: the C library's objects, all zero at first, with a content of ours ---- */

typedef struct { uint32_t state, rec, count, pad; HvThread *owner; } Mu; /* state: 1 taken, 2 somebody waits */
typedef struct { uint32_t seq, waiters; } Cv;
_Static_assert(sizeof(Mu) <= sizeof(pthread_mutex_t) && sizeof(Cv) <= sizeof(pthread_cond_t), "room");
enum { WAIT = 0, WAKE = 1, WAIT_BITSET = 9, PRIVATE = 128, REALTIME = 256 };
static long futex(uint32_t *at, int op, uint32_t v, const struct timespec *t) {
    return sys6(__NR_futex, (long)at, op | (hv_image_shared ? 0 : PRIVATE), (long)v, (long)t, 0, 0xffffffffl);
}

__attribute__((noinline)) static void lock_slow(Mu *m) {
    while (__atomic_exchange_n(&m->state, 2, __ATOMIC_ACQUIRE)) futex(&m->state, WAIT, 2, NULL);
}
int hv_solo_lock(pthread_mutex_t *mu) {
    Mu *m = (Mu *)(void *)mu;
    HvThread *me = NULL;
    if (m->rec && __atomic_load_n(&m->owner, __ATOMIC_RELAXED) == (me = hv_me())) {
        m->count++;
        return 0;
    }
    uint32_t v = 0;
    if (__builtin_expect(!__atomic_compare_exchange_n(&m->state, &v, 1, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED), 0)) lock_slow(m);
    if (m->rec) __atomic_store_n(&m->owner, me, __ATOMIC_RELAXED);
    return 0;
}
int hv_solo_trylock(pthread_mutex_t *mu) {
    Mu *m = (Mu *)(void *)mu;
    HvThread *me = NULL;
    if (m->rec && __atomic_load_n(&m->owner, __ATOMIC_RELAXED) == (me = hv_me())) {
        m->count++;
        return 0;
    }
    uint32_t v = 0;
    if (!__atomic_compare_exchange_n(&m->state, &v, 1, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) return EBUSY;
    if (m->rec) __atomic_store_n(&m->owner, me, __ATOMIC_RELAXED);
    return 0;
}
int hv_solo_unlock(pthread_mutex_t *mu) {
    Mu *m = (Mu *)(void *)mu;
    if (m->rec) {
        if (m->count) {
            m->count--;
            return 0;
        }
        __atomic_store_n(&m->owner, NULL, __ATOMIC_RELAXED);
    }
    if (__atomic_exchange_n(&m->state, 0, __ATOMIC_RELEASE) == 2) futex(&m->state, WAKE, 1, NULL);
    return 0;
}
int hv_solo_mutex_init(pthread_mutex_t *mu, const pthread_mutexattr_t *a) {
    int type = PTHREAD_MUTEX_NORMAL;
    if (a) pthread_mutexattr_gettype(a, &type);
    *(Mu *)(void *)mu = (Mu){.rec = type == PTHREAD_MUTEX_RECURSIVE};
    return 0;
}
int hv_solo_mutex_destroy(pthread_mutex_t *mu) { (void)mu; return 0; }

int hv_solo_cond_init(pthread_cond_t *cv, const pthread_condattr_t *a) {
    (void)a;
    *(Cv *)(void *)cv = (Cv){0, 0};
    return 0;
}
int hv_solo_cond_destroy(pthread_cond_t *cv) { (void)cv; return 0; }
static int cond_wait(pthread_cond_t *cv, pthread_mutex_t *mu, const struct timespec *until, int clock) {
    Cv *c = (Cv *)(void *)cv;
    uint32_t seq = __atomic_load_n(&c->seq, __ATOMIC_SEQ_CST);
    __atomic_fetch_add(&c->waiters, 1, __ATOMIC_SEQ_CST);
    hv_solo_unlock(mu);
    long r = futex(&c->seq, WAIT_BITSET | clock, seq, until);
    __atomic_fetch_sub(&c->waiters, 1, __ATOMIC_SEQ_CST);
    hv_solo_lock(mu);
    return r == -ETIMEDOUT ? ETIMEDOUT : 0;
}
int hv_solo_cond_wait(pthread_cond_t *cv, pthread_mutex_t *mu) { return cond_wait(cv, mu, NULL, 0); }
int hv_solo_cond_timedwait(pthread_cond_t *cv, pthread_mutex_t *mu, const struct timespec *until) { return cond_wait(cv, mu, until, REALTIME); }
int hv_solo_cond_timedwait_monotonic(pthread_cond_t *cv, pthread_mutex_t *mu, const struct timespec *until) { return cond_wait(cv, mu, until, 0); }
static int cond_wake(pthread_cond_t *cv, uint32_t n) {
    Cv *c = (Cv *)(void *)cv;
    __atomic_fetch_add(&c->seq, 1, __ATOMIC_SEQ_CST);
    if (__atomic_load_n(&c->waiters, __ATOMIC_SEQ_CST)) futex(&c->seq, WAKE, n, NULL);
    return 0;
}
int hv_solo_cond_signal(pthread_cond_t *cv) { return cond_wake(cv, 1); }
int hv_solo_cond_broadcast(pthread_cond_t *cv) { return cond_wake(cv, 0x7fffffff); }
