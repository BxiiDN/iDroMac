/* Keeps the phone's clocks up while the Mac works.

   A phone's governor raises a cluster's clock for a thread that has been busy on one core for a while. The Mac's work never
   looks like that: macOS moves its threads between its CPUs every few hundred microseconds, a guest CPU sleeps and wakes
   thousands of times a second, and with direct execution (core/direct.c) it is one of 13 threads at a time. On the Fold7
   (Snapdragon 8 Elite, Android 17, 2026-12-27) the guest's threads ran at 2.0 to 2.7 GHz on cores that go to 3.5 and 4.5, with
   no thermal limit; a performance hint session (adpf.c) that reported 90 % of its periods late changed nothing, and an app may
   not set a least utilization (uclamp, EPERM).

   So one thread for every kind of core ("keeper") stays runnable while a guest CPU is busy, and the governor counts it as a
   busy core. It sleeps in WFE, where a core does next to nothing, and is SCHED_IDLE, so that any other thread takes its core at
   once. Opening Calculator took 1.5 s with it instead of 3.6, TextEdit 1.5 instead of 2.5.

   When: the busiest guest CPU was awake for more than BUSY of the last period, and HOLD after that. It is for what the user
   waits for, not for minutes of work: those would only make the phone hot, and then slow (the 200 s that macOS is busy after a
   login ended 7 % earlier with it, at 40 degrees instead of 37, and the applications opened then gained little). So there is a
   budget of BURST, which comes back while the Mac has little to do (half as fast as it goes), and hardly while it is busy; a click,
   a key, a scroll or a touch counts for TOUCH whatever is left of it. Not at all when the phone says it throttles (thermal status
   "moderate" or worse).

   Nor when all of the guest's CPUs (more than two) have been busy for CROWD: the clocks are up then without help, and the
   keepers only take power from them. macOS keeps four CPUs busy for some 8 s while it starts its daemons; without direct
   execution they did 14 to 15 thousand million instructions a second at the end of that with keepers, 17 to 19 in 0.2.0,
   which had none. Before that, while one CPU works, the keepers save a second. HV_CLOCKS_CROWD=0: without this rule.

   HV_CLOCKS (also a knob of the running Mac): 0 never, 1 as above (default), 2 whenever the Mac is busy, hot or not. */
#include "clocks.h"
#include "vm.h"

#include <dlfcn.h>
#include <linux/futex.h>
#include <mach/mach_time.h>
#include <pthread.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#define PERIOD_NS 8000000ll
#define BUSY 60       /* per cent */
#define HOLD 12       /* periods */
#define BURST 20000000000ll
#define TOUCH 3000000000ll
#define AGAIN 3000000000ll /* once it is used up, this much has to come back first */
#define CROWD 125 /* periods */
#define MAX_KINDS 8

static volatile int mode = 1;
static int crowd_most = CROWD;
static int started, on; /* on: the keepers' futex */
static int64_t touched; /* when the user last did something */

struct Kind { cpu_set_t cpus; int first; };
static struct Kind kinds[MAX_KINDS];
static int nkinds;

/* The kinds of cores are the governor's own groups ("policies"). */
static void find_kinds(void) {
    int n = (int)sysconf(_SC_NPROCESSORS_CONF);
    for (int c = 0; c < n && nkinds < MAX_KINDS; c++) {
        char p[96], line[128] = {0};
        snprintf(p, sizeof p, "/sys/devices/system/cpu/cpu%d/cpufreq/related_cpus", c);
        FILE *f = fopen(p, "r");
        if (!f) continue;
        char *l = fgets(line, sizeof line, f);
        fclose(f);
        if (!l || atoi(line) != c) continue; /* the group's first core stands for it */
        struct Kind *k = &kinds[nkinds++];
        CPU_ZERO(&k->cpus), k->first = c;
        for (char *s = strtok(line, " \n"); s; s = strtok(NULL, " \n")) CPU_SET(atoi(s), &k->cpus);
    }
}

static void *keeper(void *arg) {
    struct Kind *k = arg;
    pthread_setname_np(pthread_self(), "hengevm.clock");
    struct sched_param sp = {0};
    int idle = sched_setscheduler(0, SCHED_IDLE, &sp) == 0, there = sched_setaffinity(0, sizeof k->cpus, &k->cpus) == 0;
    if (!idle || !there) {
        fprintf(stderr, "hayate: clocks: %s refused for core %d's kind\n", idle ? "affinity" : "SCHED_IDLE", k->first);
        return NULL;
    }
    for (;;) {
        while (!__atomic_load_n(&on, __ATOMIC_ACQUIRE)) syscall(__NR_futex, &on, FUTEX_WAIT_PRIVATE, 0, NULL, NULL, 0);
        while (__atomic_load_n(&on, __ATOMIC_RELAXED))
            for (int i = 0; i < 64; i++) __asm__ volatile("wfe");
    }
    return NULL;
}

/* The most, in per cent, that a guest CPU was awake since the last call. all: whether every one was busy, and they are more than two. */
static int busiest(int64_t ns, int *all) {
    static uint64_t slept[HV_MAX_CPUS];
    HvMachine *m = hv_vm_machine();
    int64_t least = ns, most = 0;
    int on_now = 0;
    for (int i = 0; m && i < m->ncpus; i++) {
        const HvCpu *c = m->cpus[i];
        if (!c || c->off) continue;
        on_now++;
        uint64_t s = c->slept, at = c->asleep_at, now = mach_absolute_time();
        if (c->in_wfi && now > at) s += now - at;
        int64_t d = (int64_t)(s - slept[i]) * 125 / 3; /* ticks of 24 MHz */
        slept[i] = s;
        if (d < least) least = d < 0 ? 0 : d;
        if (d > most) most = d;
    }
    *all = m && on_now > 2 && on_now == m->ncpus && most * 100 <= ns * (100 - BUSY);
    return (int)((ns - least) * 100 / ns);
}

static int64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000ll + ts.tv_nsec;
}

static void *watcher(void *unused) {
    (void)unused;
    pthread_setname_np(pthread_self(), "hengevm.clocks");
    void *h = dlopen("libandroid.so", RTLD_NOW), *thermal = NULL;
    void *(*get)(void) = h ? (void *(*)(void))dlsym(h, "AThermal_acquireManager") : NULL;                      /* API 30 */
    int (*status)(void *) = h ? (int (*)(void *))dlsym(h, "AThermal_getCurrentThermalStatus") : NULL;
    if (get && status) thermal = get();
    int64_t last = now_ns(), asked = 0, held = 0, since = last;
    int64_t left = BURST;
    int hold = 0, hot = 0, empty = 0, crowd = 0, crowded = 0, all = 0;
    for (;;) {
        struct timespec ts = {.tv_nsec = PERIOD_NS};
        nanosleep(&ts, NULL);
        int64_t now = now_ns();
        int b = busiest(now - last, &all);
        crowd = all ? crowd + (crowd < crowd_most * 3 / 2) : crowd > 4 ? crowd - 4 : 0;
        crowded = crowd_most && crowd > (crowded ? crowd_most / 2 : crowd_most);
        if (on) held += now - last, left -= now - last;
        else left += (now - last) / (b >= BUSY ? 16 : 2);
        if (left > BURST) left = BURST;
        if (left < -BURST) left = -BURST;
        empty = left <= 0 || (empty && left < AGAIN);
        if (thermal && now - asked > 2000000000ll) {
            int s = status(thermal);
            if ((s >= 2) != hot) hot = s >= 2, fprintf(stderr, "hayate: clocks: the phone's thermal status is %d%s\n", s, hot ? ": left alone" : "");
            asked = now;
        }
        last = now;
        if (now - since > 60000000000ll) {
            fprintf(stderr, "hayate: clocks held up %lld %% of the time\n", (long long)(held * 100 / (now - since)));
            held = 0, since = now;
        }
        hold = b >= BUSY ? HOLD : hold ? hold - 1 : 0;
        int want = hold && !crowded && (mode == 2 || (mode && !hot && (!empty || now - __atomic_load_n(&touched, __ATOMIC_RELAXED) < TOUCH)));
        if (want == on) continue;
        __atomic_store_n(&on, want, __ATOMIC_RELEASE);
        if (want) syscall(__NR_futex, &on, FUTEX_WAKE_PRIVATE, MAX_KINDS, NULL, NULL, 0);
    }
    return NULL;
}

void hv_clocks_touch(void) { __atomic_store_n(&touched, now_ns(), __ATOMIC_RELAXED); }

void hv_clocks_set(int m) {
    mode = m;
    fprintf(stderr, "hayate: clocks %d\n", m);
}

void hv_clocks_start(void) {
    if (started) return;
    started = 1;
    if (getenv("HV_CLOCKS")) mode = atoi(getenv("HV_CLOCKS"));
    if (getenv("HV_CLOCKS_CROWD")) crowd_most = atoi(getenv("HV_CLOCKS_CROWD"));
    find_kinds();
    pthread_t th;
    for (int i = 0; i < nkinds; i++)
        if (pthread_create(&th, NULL, keeper, &kinds[i]) == 0) pthread_detach(th);
    if (nkinds && pthread_create(&th, NULL, watcher, NULL) == 0) pthread_detach(th);
    fprintf(stderr, "hayate: clocks %d, %d kinds of cores\n", mode, nkinds);
}
