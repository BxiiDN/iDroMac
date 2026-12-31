/* The memory balloon driven by the phone's free memory (HV_BALLOON_AUTO).

   A guest given 4 GB fills it all with its file cache, and Android sees every page of it as the app's: it
   compresses them into zram and, short of memory, its low-memory killer ends the whole machine (Fold7
   2026-12-13: killed in the foreground during a video, the phone's MemAvailable ~1 GB). Here, when the phone
   runs short, the guest is asked through its balloon (devices/virtio_balloon.c) to hand pages back, which
   macOS takes from its cache first; the pages it hands over are punched out of the RAM file and are the
   phone's again. With room to spare the guest is given them back, a step at a time.

   Translated code goes first (hv_machine_shed). It is as large as the guest's hot memory (Fold7: 1.2 GB and as much again of
   tables), and most of it ran once. MemAvailable does not show when it is time: a film stood still for a third of the time
   with 0.9 to 1.2 GB "available" (2026-12-23), our own pages coming back out of zram at 50 MB/s. Those are this process's
   major faults, which it may read: HV_SHED_FAULTS of them a second, two seconds in a row, and a segment goes (0: never).

   HV_BALLOON_LOW / HV_BALLOON_HIGH: the phone's MemAvailable (MB) under which the balloon grows and over
   which it shrinks, once that has lasted HV_BALLOON_CALM seconds. HV_BALLOON_KEEP: MB the guest keeps whatever happens. */
#include "balloon_auto.h"
#include "direct.h"
#include "dispatch.h"
#include "ram_tidy.h"
#include "translate.h"

#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define MB (1ull << 20)

static HvVirtioBalloon *balloon;
static HvMachine *machine;
static uint64_t ram_bytes;
static uint64_t trim_to; /* what Android's own warnings ask for, reached in the thread's steps */
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;

static uint64_t env_mb(const char *name, uint64_t dflt) {
    const char *v = getenv(name);
    return (v && *v ? (uint64_t)atoll(v) : dflt) * MB;
}

/* A line of the phone's /proc/meminfo ("MemAvailable:") in bytes, or 0 if it cannot be read. */
static uint64_t meminfo(const char *name) {
    size_t len = strlen(name);
    FILE *f = fopen("/proc/meminfo", "r");
    if (!f) return 0;
    char line[128];
    uint64_t kb = 0;
    while (fgets(line, sizeof line, f))
        if (!strncmp(line, name, len)) {
            kb = strtoull(line + len, NULL, 10);
            break;
        }
    fclose(f);
    return kb << 10;
}

static uint64_t mem_available(void) {
    return meminfo("MemAvailable:");
}

/* This process's memory in RAM, in bytes. */
static uint64_t resident(void) {
    unsigned long long size = 0, rss = 0;
    FILE *f = fopen("/proc/self/statm", "r");
    if (!f) return 0;
    if (fscanf(f, "%llu %llu", &size, &rss) != 2) rss = 0;
    fclose(f);
    return rss * (uint64_t)sysconf(_SC_PAGESIZE);
}

/* A process's major faults so far: pages read back from zram or a file. */
static uint64_t faults_of(const char *stat) {
    char s[1024];
    FILE *f = fopen(stat, "r");
    if (!f) return 0;
    size_t n = fread(s, 1, sizeof s - 1, f);
    fclose(f);
    s[n] = 0;
    const char *p = strrchr(s, ')'); /* the name may hold anything; the state is field 3, majflt 12 */
    for (int i = 2; p && i < 12; i++) p = strchr(p + 1, ' ');
    return p ? strtoull(p + 1, NULL, 10) : 0;
}

/* Ours, and those of the copies that macOS's programs run in (core/direct.c). */
static uint64_t major_faults(void) {
    uint64_t n = faults_of("/proc/self/stat");
    char path[32];
    for (int i = 0, pid; (pid = hv_direct_pid(i)); i++) {
        snprintf(path, sizeof path, "/proc/%d/stat", pid);
        n += faults_of(path);
    }
    return n;
}

/* " (memory a, mapped files b, shared c, in swap d)" in MB: "shared" is the guest's memory when it is not a file in storage. */
static const char *parts(char *out, size_t size) {
    static const char *const name[] = {"RssAnon:", "RssFile:", "RssShmem:", "VmSwap:"};
    unsigned long long mb[4] = {0};
    char line[128];
    FILE *f = fopen("/proc/self/status", "r");
    out[0] = 0;
    if (!f) return out;
    while (fgets(line, sizeof line, f))
        for (int i = 0; i < 4; i++)
            if (!strncmp(line, name[i], strlen(name[i]))) mb[i] = strtoull(line + strlen(name[i]), NULL, 10) >> 10;
    fclose(f);
    snprintf(out, size, " (memory %llu, mapped files %llu, shared %llu, in swap %llu)", mb[0], mb[1], mb[2], mb[3]);
    return out;
}

/* Android 17 can limit an app's memory by itself, whatever the phone has free (an 8 GB one: 5 GB on the screen, 3 GB
   not), and ends the app over it with the same signal 9. The limit is in its cgroup, which not every phone lets it read. */
static void tell_limits(int first) {
    static const char *const file[] = {"memory.current", "memory.high", "memory.max", "memory.swap.max", "memory.events"};
    static char dir[2][320];
    static unsigned long long last_events[2];
    if (first) {
        char line[256];
        FILE *f = fopen("/proc/self/cgroup", "r");
        while (f && fgets(line, sizeof line, f))
            if (!strncmp(line, "0::/", 4)) {
                line[strcspn(line, "\n")] = 0;
                snprintf(dir[0], sizeof dir[0], "/sys/fs/cgroup%s", line + 3);
                snprintf(dir[1], sizeof dir[1], "%s", dir[0]);
                char *up = strrchr(dir[1], '/'); /* the app's, over the process's */
                if (up) *up = 0;
            }
        if (f) fclose(f);
        if (!dir[0][0]) fprintf(stderr, "hayate: memory: no cgroup of its own\n");
    }
    for (int d = 0; d < 2 && dir[d][0]; d++) {
        char out[400] = "", v[200];
        unsigned long long events = 0;
        for (int i = 0; i < 5; i++) {
            char path[400];
            snprintf(path, sizeof path, "%s/%s", dir[d], file[i]);
            FILE *f = fopen(path, "r");
            if (!f) continue;
            size_t n = fread(v, 1, sizeof v - 1, f);
            fclose(f);
            v[n] = 0;
            if (i == 4)
                for (char *p = v; (p = strpbrk(p, "0123456789")); ) events += strtoull(p, &p, 10);
            else if (v[0] >= '0' && v[0] <= '9') snprintf(v, sizeof v, "%llu MB", strtoull(v, NULL, 10) >> 20);
            for (char *p = v; *p; p++) if (*p == '\n') *p = p[1] ? ',' : 0;
            snprintf(out + strlen(out), sizeof out - strlen(out), " %s %s;", file[i] + 7, v);
        }
        if (first || events != last_events[d]) /* events: how often it was over */
            fprintf(stderr, "hayate: memory: Android's limits for the %s:%s\n", d ? "app" : "process", out[0] ? out : " not readable");
        last_events[d] = events;
    }
}

static uint64_t total_ram_bytes(void) {
    long pages = sysconf(_SC_PHYS_PAGES), psz = sysconf(_SC_PAGESIZE);
    return (pages > 0 && psz > 0) ? (uint64_t)pages * (uint64_t)psz : 0;
}

static uint64_t clamp_u64(uint64_t v, uint64_t lo, uint64_t hi) {
    return v < lo ? lo : v > hi ? hi : v;
}

static uint64_t default_keep_mb(uint64_t guest_bytes) {
    uint64_t guest_mb = guest_bytes / MB;
    if (guest_mb <= 1536) return guest_mb;
    uint64_t keep = (guest_mb * 65) / 100;
    if (keep < 1536) keep = 1536;
    if (guest_mb >= 3584 && keep < 2560) keep = 2560;
    return keep;
}

static uint64_t default_low_mb(void) {
    uint64_t total = total_ram_bytes();
    /* 12% of RAM, 700..950 MB: 911 MB on the Pad 6. macOS's start took 200 MB a second there (2026-12-28), so with
       less there is no time left; the ~1.5 GB free of normal use stays well above. */
    uint64_t low = total ? clamp_u64((total * 12) / 100 / MB, 700, 950) : 800;
    /* The copies' page tables and code pages are 0.4 GB more, and what a program starts with comes faster: ended twice from
       over 900 MB "available" (2026-12-27). */
    return hv_direct ? low + 300 : low;
}

static void *balloon_thread(void *arg) {
    (void)arg;
    pthread_setname_np(pthread_self(), "hengevm.balloon");
    /* Where the app cannot move the Mac's cold memory to swap by itself (ram_tidy.c), the guest has to give sooner: that
       is all that keeps the kernel's search for memory short. 1.6 GB on the Pad 6. */
    uint64_t dflt_low = default_low_mb();
    if (!hv_ram_tidy_on()) dflt_low = clamp_u64(total_ram_bytes() * 21 / 100 / MB, dflt_low, 1700);
    uint64_t dflt_high = dflt_low + 1300; /* 2.2 GB on the Pad 6 */
    uint64_t dflt_keep = default_keep_mb(ram_bytes);
    const uint64_t low = env_mb("HV_BALLOON_LOW", dflt_low), high = env_mb("HV_BALLOON_HIGH", dflt_high);
    const uint64_t keep = env_mb("HV_BALLOON_KEEP", dflt_keep);
    /* A small step: macOS writes the pages before it hands them over, so each step first takes that much more. */
    const uint64_t step = 64 * MB;
    const uint64_t most = ram_bytes > keep ? ram_bytes - keep : 0;
    /* macOS fills all of its memory with its file cache within 15 s of its start, faster than a balloon that waits for the phone
       to run short: a phone with less than the Mac will come to use asks for the rest at once. */
    const uint64_t start = mem_available(), use = ram_bytes + env_mb("HV_BALLOON_BESIDE", 1400) + low;
    /* A Mac that goes on from a saved state has its memory already, and what it had handed over is still out. */
    const int goes_on = (balloon->vio.status & 4) != 0;
    uint64_t target = goes_on ? hv_virtio_balloon_actual(balloon) : start && start < use ? clamp_u64((use - start) & ~(16 * MB - 1), 0, most) : 0;
    const char *sf = getenv("HV_SHED_FAULTS");
    const uint64_t shed_at = sf && *sf ? strtoull(sf, NULL, 10) : 8000;
    uint64_t faults = major_faults();
    char split[160];
    tell_limits(1);
    int unanswered = 0; /* seconds on end short of memory while macOS has not given what was asked */
    int slow = 0, rest = 0, calm = target && !goes_on ? -80 : 0; /* calm: seconds on end with room to spare and little read back; a Mac that starts is not yet at its size */
    const int CALM = (int)(env_mb("HV_BALLOON_CALM", 60) / MB), CALM_STEP = CALM < 10 ? CALM : 10; /* s before the first step, and between two */
    /* Once a minute, and as soon as it falls: what a log needs to tell whether Android ended the app for memory (that leaves no line). */
    uint64_t told_faults = faults, told_avail = ~0ull;
    int since = 0;
    const int ahead_set = getenv("HV_AHEAD") != NULL, ahead = hv_knob[HV_K_AHEAD];
    fprintf(stderr, "hayate: balloon: automatic (grows under %llu MB free, shrinks over %llu MB; at most %llu MB)\n",
            (unsigned long long)(low / MB), (unsigned long long)(high / MB), (unsigned long long)(most / MB));
    if (target && !goes_on) {
        fprintf(stderr, "hayate: balloon: phone %llu MB free at the start: %llu MB from the guest\n", (unsigned long long)(start / MB), (unsigned long long)(target / MB));
        hv_virtio_balloon_set_target(balloon, target);
    }
    for (;;) {
        struct timespec ts = {1, 0}; /* 1 s */
        nanosleep(&ts, NULL);
        uint64_t f1 = major_faults(), df = f1 - faults;
        faults = f1;
        slow = df >= shed_at ? slow + 1 : 0;
        if (rest > 0) rest--;
        else if (shed_at && slow >= 2) {
            int left = hv_machine_shed(machine);
            if (left > 0) {
                fprintf(stderr, "hayate: balloon: %llu pages read back in a second: the oldest of %d translated segments goes\n", (unsigned long long)df, left + HV_SHED_KEEP);
                rest = 5;
            }
        }
        uint64_t avail = mem_available();
        if (!avail) continue;
        if (++since >= 60 || (since >= 5 && avail + 512 * MB < told_avail && avail < high)) {
            fprintf(stderr, "hayate: memory: %llu MB free, swap %llu MB free; the app holds %llu MB%s; %llu pages read back in %d s; unused %llu MB, to be written %llu MB, %llu MB moved to swap by the app\n",
                    (unsigned long long)(avail / MB), (unsigned long long)(meminfo("SwapFree:") / MB), (unsigned long long)(resident() / MB),
                    parts(split, sizeof split), (unsigned long long)(f1 - told_faults), since, (unsigned long long)(meminfo("MemFree:") / MB),
                    (unsigned long long)(meminfo("Dirty:") / MB), (unsigned long long)hv_ram_tidy_moved_mb());
            tell_limits(0);
            since = 0, told_faults = f1, told_avail = avail;
        }
        /* Short of memory: translated code can go at once, the guest's pages take it seconds. The Fold7 fell from over 900 MB
           "available" to killing us within 3 s (2026-12-27: System Settings and its pictures of 100 MB). */
        if (avail < low && !rest && hv_machine_shed(machine) > 0) rest = 1;
        /* Blocks made ahead are about a third of all; with 1 instead of 4 a film's first minute kept its pictures and 190 MB less. */
        if (!ahead_set && avail < low + 600 * MB) hv_knob[HV_K_AHEAD] = 1;
        else if (!ahead_set && avail > high) hv_knob[HV_K_AHEAD] = ahead;
        uint64_t held = hv_virtio_balloon_actual(balloon);
        pthread_mutex_lock(&mu);
        /* Giving back is slow on purpose. Done a step a second as soon as 1.6 GB were free, macOS had all of it again in 17 s,
           filled it, and the phone was short once more: three rounds in 20 min on a Pad 6 (2026-12-28), 800 to 3,300
           pages a second read back after each, and 80 to 400 while the balloon stayed as it was. */
        calm = avail > high && df < 500 ? calm + 1 : calm < 0 ? calm : 0;
        if (trim_to > most) trim_to = most;
        if (avail > high) trim_to = 0;
        uint64_t want = target;
        /* A guest that does not answer (macOS 27.2 until 1.4.6, 2026-12-30: 0 MB given, killed at 291 MB free): then the one
           thing left to give is our own. */
        unanswered = avail < low && want && held + step / 2 < want ? unanswered + 1 : 0;
        if (unanswered >= 5 && !rest) {
            int left = hv_machine_shed(machine);
            if (left > 0) fprintf(stderr, "hayate: balloon: %llu MB free and no answer from macOS: the oldest of %d translated segments goes\n",
                                  (unsigned long long)(avail / MB), left + HV_SHED_KEEP);
            rest = 10;
        }
        /* Up a step once the last one is here; down a step when there is room to spare. */
        if ((avail < low || want < trim_to) && want < most && held + step / 2 >= want) {
            uint64_t up = avail + 200 * MB < low ? 2 * step : step;
            want = want + up < most ? want + up : most;
        }
        else if (want && calm >= CALM) want = want > step ? want - step : 0, calm = CALM - CALM_STEP;
        if (want != target) {
            target = want;
            pthread_mutex_unlock(&mu);
            fprintf(stderr, "hayate: balloon: phone %llu MB free, guest handed over %llu MB: asking for %llu MB\n",
                    (unsigned long long)(avail / MB), (unsigned long long)(held / MB), (unsigned long long)(target / MB));
            hv_virtio_balloon_set_target(balloon, target);
        } else {
            pthread_mutex_unlock(&mu);
        }
    }
    return NULL;
}

void hv_balloon_auto_trim(int level) {
    if (!balloon) return;
    /* ComponentCallbacks2: RUNNING_LOW=10, RUNNING_CRITICAL=15, UI_HIDDEN=20, BACKGROUND=40, COMPLETE=80 */
    uint64_t avail = mem_available();
    uint64_t low = env_mb("HV_BALLOON_LOW", default_low_mb());
    if (level < 15 && avail && avail >= low + 256 * MB) return;
    uint64_t bump = level >= 15 ? 256 * MB : level >= 10 ? 128 * MB : 0;
    if (!bump) return;
    hv_machine_shed(machine);
    pthread_mutex_lock(&mu);
    uint64_t to = hv_virtio_balloon_actual(balloon) + bump;
    if (to > trim_to) trim_to = to;
    pthread_mutex_unlock(&mu);
    fprintf(stderr, "hayate: balloon: Android trim level %d (%llu MB free): up to %llu MB from the guest\n",
            level, (unsigned long long)(avail / MB), (unsigned long long)(to / MB));
}

/* What there is to move: the guest's memory unless it is a file in storage (its pages are not swap's), the translated code,
   which is mapped twice, and its tables. */
static void tidy_ranges(void) {
    const char *file = getenv("HV_RAM_FILE");
    HvMachine *m = machine;
    if (balloon->ram_fd < 0 || (file && !strcmp(file, "memfd"))) hv_ram_tidy_add(balloon->ram, NULL, balloon->ram_size);
    hv_ram_tidy_add(m->jit.base, m->jit.rw_diff ? (uint8_t *)m->jit.base + m->jit.rw_diff : NULL, (uint64_t)m->jit.capacity * 4);
    hv_ram_tidy_add(m->blocks, NULL, (uint64_t)m->max_blocks * sizeof *m->blocks);
    hv_ram_tidy_add(m->slots, NULL, (uint64_t)m->max_slots * sizeof *m->slots);
    hv_ram_tidy_add(m->slot_site, NULL, (uint64_t)m->max_slots * sizeof *m->slot_site);
    hv_ram_tidy_add(m->slot_stub, NULL, (uint64_t)m->max_slots * sizeof *m->slot_stub);
    hv_ram_tidy_add(m->slot_cond, NULL, (uint64_t)m->max_slots * sizeof *m->slot_cond);
    hv_ram_tidy_add(m->slot_xa, NULL, (uint64_t)m->max_slots * sizeof *m->slot_xa);
    hv_ram_tidy_add(m->slot_xpa, NULL, (uint64_t)m->max_slots * sizeof *m->slot_xpa);
    hv_ram_tidy_add(m->xnext, NULL, (uint64_t)m->max_slots * sizeof *m->xnext);
    if (m->slot_target) hv_ram_tidy_add(m->slot_target, NULL, (uint64_t)m->max_slots * sizeof *m->slot_target);
    if (m->cold_sites) hv_ram_tidy_add(m->cold_sites, NULL, (uint64_t)m->max_cold_sites * sizeof *m->cold_sites);
}

void hv_balloon_auto_start(HvVirtioBalloon *b, uint64_t guest_ram, HvMachine *m) {
    static int started;
    if (!b || started) return;
    started = 1;
    balloon = b;
    machine = m;
    ram_bytes = guest_ram;
    tidy_ranges();
    hv_ram_tidy_start();
    pthread_t t;
    if (pthread_create(&t, NULL, balloon_thread, NULL) == 0) pthread_detach(t);
}
