/* The Mac's cold memory goes to compressed swap (zram) before the kernel has to look for memory (HV_TIDY, 0: off).

   Some kernels have a killer of their own, "Simple LMK" (the custom ones for the Pad 6 among them). It does not ask how much
   is free or whether swap is: as soon as the kernel's own search for memory has trouble finding pages, it ends the largest
   apps, the one on the screen too. On a Pad 6 it ended the Mac at 3.7 GB and at 0.9 GB available, with all 7 GB of swap
   unused (2026-12-31). So the search must not have to be hard: what the Mac has not touched for a while is moved
   from here, a megabyte at a time, while there still is room.

   How: the pipa kernels' /proc/self/reclaim takes "address bytes" and moves those pages of this process out; from Linux 5.4
   on madvise(MADV_PAGEOUT) does. The page comes back by itself when it is touched. Nothing tells which pages are cold, so
   it is found out: a chunk is moved, and if more than half of it is back at the next look it is left alone, each time longer.
   A page that is mapped twice only goes once it is moved out of both mappings.

   HV_TIDY_LOW / HV_TIDY_HIGH: MB of the tablet's MemAvailable under which it starts and at which it stops. */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include "ram_tidy.h"

#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

#define MB (1ull << 20)
#define CHUNK MB
#define MOST_RANGES 24
#ifndef MADV_PAGEOUT
#define MADV_PAGEOUT 21
#endif

typedef struct {
    uint8_t moved;  /* since the last look */
    uint8_t rest;   /* looks to leave it alone */
    uint8_t again;  /* the last such rest */
} Chunk;
typedef struct {
    uint8_t *base, *twin;
    uint64_t bytes;
    Chunk *chunk;
} Range;

static Range range[MOST_RANGES];
static int nranges;
static int reclaim_fd = -1, pagemap_fd = -1, on;
static uint64_t moved; /* bytes */
static size_t pg = 4096;

static uint64_t env_mb(const char *name, uint64_t dflt) {
    const char *v = getenv(name);
    return (v && *v ? (uint64_t)atoll(v) : dflt) * MB;
}

/* MemTotal, MemAvailable and SwapFree in bytes */
static void meminfo(uint64_t out[3]) {
    static const char *const name[3] = {"MemTotal:", "MemAvailable:", "SwapFree:"};
    char line[128];
    out[0] = out[1] = out[2] = 0;
    FILE *f = fopen("/proc/meminfo", "r");
    if (!f) return;
    while (fgets(line, sizeof line, f))
        for (int i = 0; i < 3; i++)
            if (!strncmp(line, name[i], strlen(name[i]))) out[i] = strtoull(line + strlen(name[i]), NULL, 10) << 10;
    fclose(f);
}

static int push(uint8_t *at, uint64_t bytes) {
    if (reclaim_fd < 0) return madvise(at, bytes, MADV_PAGEOUT);
    char s[64];
    int n = snprintf(s, sizeof s, "%llu %llu", (unsigned long long)(uintptr_t)at, (unsigned long long)bytes);
    return pwrite(reclaim_fd, s, (size_t)n, 0) == n ? 0 : -1;
}

/* How many of the pages are mapped now, or -1 */
static int present(const uint8_t *at, uint64_t bytes) {
    static uint64_t e[CHUNK / 4096];
    size_t n = bytes / pg, got = 0;
    ssize_t r = pread(pagemap_fd, e, n * 8, (off_t)((uintptr_t)at / pg * 8));
    if (r != (ssize_t)(n * 8)) return -1;
    for (size_t i = 0; i < n; i++) got += e[i] >> 63;
    return (int)got;
}

/* One chunk: the bytes moved */
static uint64_t look(Range *r, uint64_t i, int hard) {
    Chunk *c = &r->chunk[i];
    uint64_t off = i * CHUNK, len = r->bytes - off < CHUNK ? r->bytes - off : CHUNK;
    int all = (int)(len / pg), a = present(r->base + off, len), b = r->twin ? present(r->twin + off, len) : 0;
    int now = a > b ? a : b;
    if (now * 8 < all) return 0; /* nothing there, or only what is in use */
    if (c->rest) {
        c->rest--;
        return 0;
    }
    if (c->moved && now * 2 > all && !hard) {
        c->again = c->again ? (c->again < 24 ? c->again * 2 : 48) : 2;
        c->rest = c->again, c->moved = 0;
        return 0;
    }
    if (c->moved) c->again = 0;
    if (push(r->base + off, len) != 0 || (r->twin && push(r->twin + off, len) != 0)) return 0;
    c->moved = 1;
    int left = present(r->base + off, len);
    return left >= 0 && left < now ? (uint64_t)(now - left) * pg : 0;
}

static void *tidy_thread(void *arg) {
    (void)arg;
    pthread_setname_np(pthread_self(), "hengevm.tidy");
    uint64_t m[3];
    meminfo(m);
    /* 8 GB: from 2.6 GB available on, up to 3 GB. The kernel's search starts far lower, but the Mac's start takes 200 MB a second. */
    /* 2.6 GB on the Pad 6. A phone with more memory needs no more room than that. */
    const uint64_t third = m[0] / MB * 34 / 100, at = third < 2700 ? third : 2700;
    const uint64_t low = env_mb("HV_TIDY_LOW", at), high = env_mb("HV_TIDY_HIGH", at + 400);
    const uint64_t swap_keep = env_mb("HV_TIDY_SWAP_KEEP", 768);
    int r = 0, runs = 0;
    uint64_t i = 0, pass = 0, told = 0;
    for (;;) {
        meminfo(m);
        if (m[1] >= (runs ? high : low) || m[2] < swap_keep || !m[1]) {
            if (runs && moved - told >= 256 * MB) {
                told = moved;
                fprintf(stderr, "hayate: tidy: %llu MB free, swap %llu MB free: enough; %llu MB moved to swap so far\n",
                        (unsigned long long)(m[1] / MB), (unsigned long long)(m[2] / MB), (unsigned long long)(moved / MB));
            }
            runs = 0;
            usleep(250000);
            continue;
        }
        runs = 1;
        /* The shorter it is, the faster: up to 80, 160 or 320 MB a second (macOS's start takes 200). */
        const int hard = m[1] < low / 3;
        uint64_t want = (m[1] < low * 6 / 10 ? 32 : m[1] < low * 8 / 10 ? 16 : 8) * MB, got = 0;
        int looked = 0, whole = 0;
        while (got < want && looked < 1024) {
            if (i * CHUNK >= range[r].bytes) {
                i = 0;
                if (++r == nranges) {
                    r = 0, whole = 1;
                    break;
                }
            }
            uint64_t g = look(&range[r], i++, hard);
            got += g, looked++;
            if (g) sched_yield();
        }
        pass += got;
        __atomic_fetch_add(&moved, got, __ATOMIC_RELAXED);
        if (whole) {
            /* Once round. What is left is in use: moving it again would only cost time. */
            const int little = pass < 64 * MB;
            pass = 0;
            usleep(little ? 5000000 : 1000000);
        } else usleep(got ? 100000 : 20000);
    }
    return NULL;
}

void hv_ram_tidy_add(void *base, void *twin, uint64_t bytes) {
    pg = (size_t)sysconf(_SC_PAGESIZE);
    uintptr_t a = ((uintptr_t)base + pg - 1) & ~(uintptr_t)(pg - 1), e = ((uintptr_t)base + bytes) & ~(uintptr_t)(pg - 1);
    if (on || !base || e <= a || nranges == MOST_RANGES) return;
    Range *r = &range[nranges];
    r->base = (uint8_t *)a, r->twin = twin ? (uint8_t *)twin + (a - (uintptr_t)base) : NULL, r->bytes = e - a;
    r->chunk = calloc((r->bytes + CHUNK - 1) / CHUNK, sizeof *r->chunk);
    if (r->chunk) nranges++;
}

/* Does it work here? 64 pages of our own are moved and read again. */
static int try_it(void) {
    const size_t n = 64 * pg;
    uint8_t *p = mmap(NULL, n, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON, -1, 0);
    if (p == MAP_FAILED) return 0;
    for (size_t i = 0; i < n; i++) p[i] = (uint8_t)(i >> 12 ^ i);
    int ok = push(p, n) == 0, err = errno, left = ok ? present(p, n) : -1;
    for (size_t i = 0; i < n && ok; i++)
        if (p[i] != (uint8_t)(i >> 12 ^ i)) ok = 0, left = -2;
    munmap(p, n);
    if (!ok) fprintf(stderr, "hayate: tidy: this kernel does not let an app move its own memory to swap (%s)\n", left == -2 ? "read back wrong" : strerror(err));
    else if (left * 2 > 64) fprintf(stderr, "hayate: tidy: the kernel moved only %d of 64 pages to swap: not used\n", 64 - left), ok = 0;
    return ok && left >= 0;
}

int hv_ram_tidy_start(void) {
    const char *v = getenv("HV_TIDY");
    if (on || !nranges || (v && !strcmp(v, "0"))) return on;
    pg = (size_t)sysconf(_SC_PAGESIZE);
    if (pg != 4096) return 0;
    pagemap_fd = open("/proc/self/pagemap", O_RDONLY | O_CLOEXEC);
    if (pagemap_fd < 0) {
        fprintf(stderr, "hayate: tidy: /proc/self/pagemap: %s\n", strerror(errno));
        return 0;
    }
    reclaim_fd = open("/proc/self/reclaim", O_WRONLY | O_CLOEXEC);
    int err = errno, ok = try_it();
    if (!ok && reclaim_fd >= 0) {
        close(reclaim_fd);
        reclaim_fd = -1;
        ok = try_it();
    }
    uint64_t m[3], sum = 0;
    meminfo(m);
    for (int i = 0; i < nranges; i++) sum += range[i].bytes;
    fprintf(stderr, "hayate: tidy: %s (/proc/self/reclaim: %s); %llu MB to look after, swap %llu MB free\n", ok ? "on" : "off",
            reclaim_fd >= 0 ? "yes" : strerror(err), (unsigned long long)(sum / MB), (unsigned long long)(m[2] / MB));
    pthread_t t;
    if (ok && pthread_create(&t, NULL, tidy_thread, NULL) == 0) pthread_detach(t), on = 1;
    if (!on) close(pagemap_fd);
    return on;
}

uint64_t hv_ram_tidy_moved_mb(void) {
    return __atomic_load_n(&moved, __ATOMIC_RELAXED) / MB;
}

int hv_ram_tidy_on(void) {
    return on;
}
