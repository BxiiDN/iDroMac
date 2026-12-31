/* Which of macOS's programs use the CPUs, seen from outside (the knob HV_WHO=<seconds>, for a Mac nobody can log in to):
   every 5 ms each CPU that is awake counts for the program whose TTBR0 it holds, by exception level. A program's name is
   where it was started from: "executable_path=" at the top of its main thread's stack, found by walking its page tables. */
#include "who.h"
#include "machine.h"
#include "vm.h"

#define _GNU_SOURCE
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define MAX 512
#define OA 0x0000fffffffff000ull

typedef struct { uint64_t base, thread; unsigned n[2], runs; char name[160]; } Who;

/* The host address of the 16 KB page at va, or NULL. */
static const uint8_t *page_of(HvMachine *m, uint64_t base, unsigned bits, uint64_t va) {
    int level = bits > 47 ? 0 : bits > 36 ? 1 : 2;
    uint64_t t = base & OA & ~31ull;
    for (; level < 4; level++) {
        unsigned sh = 14 + 11 * (3 - (unsigned)level);
        const uint64_t *e = hv_phys_ptr(m, t + (va >> sh & 2047) * 8, 8);
        if (!e || !(*e & 1)) return NULL;
        if (level == 3) return *e & 2 ? hv_phys_ptr(m, *e & OA & ~16383ull, 16384) : NULL;
        if (!(*e & 2)) return hv_phys_ptr(m, (*e & OA & ~((1ull << sh) - 1)) + (va & ((1ull << sh) - 1) & ~16383ull), 16384);
        t = *e & OA & ~16383ull;
    }
    return NULL;
}

static void name_of(HvMachine *m, Who *w, unsigned bits) {
    static const char key[] = "executable_path=";
    for (uint64_t va = 0x180000000ull - 16384; va >= 0x160000000ull; va -= 16384) {
        const uint8_t *p = page_of(m, w->base, bits, va);
        if (!p) continue;
        for (const uint8_t *q = p, *end = p + 16384 - sizeof key; q < end && (q = memchr(q, 'e', (size_t)(end - q))); q++) {
            if (memcmp(q, key, sizeof key - 1)) continue;
            q += sizeof key - 1;
            snprintf(w->name, sizeof w->name, "%.*s", (int)(p + 16384 - q), q);
            return;
        }
    }
}

/* A program that ran long has that page paged out. Its kernel structures are never: the way from a thread to its process's
   short name (p_comm; pointers and offsets differ from version to version) is found with the programs whose names we have,
   and goes for the others. */
static uint64_t ttbr1;

static int kread(HvMachine *m, uint64_t va, void *out, size_t len) {
    for (size_t k; len; va += k, out = (uint8_t *)out + k, len -= k) {
        const uint8_t *p = page_of(m, ttbr1, 47, va & 0x7fffffffffffull & ~16383ull);
        if (!p) return -1;
        k = 16384 - (va & 16383) < len ? 16384 - (va & 16383) : len;
        memcpy(out, p + (va & 16383), k);
    }
    return 0;
}

#define OBJ 0x900
typedef struct { uint16_t a, b, at; } Way; /* thread + a -> object + b -> object + at: the name */

static uint64_t kptr(uint64_t v) { return v >> 47 & 1 && (v >> 55 & 1) && !(v & 7) ? v | 0xffff800000000000ull : 0; }

static const char *short_name(const Who *w, char out[17]) {
    const char *b = strrchr(w->name, '/');
    snprintf(out, 17, "%s", b ? b + 1 : w->name);
    return out;
}

static int go(HvMachine *m, uint64_t thread, Way w, char out[17]) {
    uint64_t p;
    if (kread(m, thread + w.a, &p, 8) || !(p = kptr(p)) || kread(m, p + w.b, &p, 8) || !(p = kptr(p))) return -1;
    out[16] = 0;
    return kread(m, p + w.at, out, 16);
}

static void names_by_kernel(HvMachine *m, Who *w, int n) {
    static uint8_t t[OBJ], x[OBJ], y[OBJ];
    char want[17], got[17];
    Way best = {0};
    int most = 0, not_most = 0, tried = 0;
    for (int i = 0; i < n && tried < 6; i++) { /* the busiest programs whose names we have: their threads are the ones that live */
        if (!w[i].name[0] || !w[i].thread || w[i].runs || strlen(short_name(&w[i], want)) < 5 || kread(m, w[i].thread, t, OBJ)) continue;
        tried++;
        for (unsigned a = 0; a < OBJ; a += 8) {
            uint64_t p = kptr(*(uint64_t *)(t + a));
            if (!p || kread(m, p, x, OBJ)) continue;
            for (unsigned b = 0; b < OBJ; b += 8) {
                uint64_t q = kptr(*(uint64_t *)(x + b));
                if (!q || kread(m, q, y, OBJ)) continue;
                const uint8_t *f = memmem(y, OBJ - 17, want, strlen(want));
                if (!f) continue;
                Way way = {(uint16_t)a, (uint16_t)b, (uint16_t)(f - y)};
                int right = 0, wrong = 0;
                for (int k = 0; k < n; k++) {
                    char s[17];
                    if (!w[k].thread || !w[k].name[0] || w[k].runs) continue;
                    if (!go(m, w[k].thread, way, got) && !strncmp(got, short_name(&w[k], s), 15)) right++;
                    else wrong++;
                }
                if (right > most) most = right, not_most = wrong, best = way;
            }
        }
    }
    fprintf(stderr, "who: thread +%x -> +%x -> +%x is the name (%d right, %d not)\n", best.a, best.b, best.at, most, not_most);
    if (most < 4) return;
    for (int k = 0; k < n; k++) { /* the others: threads that have ended since */
        char s[17];
        if (!w[k].thread || !w[k].name[0] || w[k].runs) continue;
        int r = go(m, w[k].thread, best, got);
        if (r || strncmp(got, short_name(&w[k], s), 15)) fprintf(stderr, "who: %s has %s\n", s, r ? "none" : got);
    }
    for (int k = 0; k < n; k++)
        if (!w[k].name[0] && w[k].thread && !go(m, w[k].thread, best, got)) snprintf(w[k].name, sizeof w[k].name, "%s (by the kernel)", got);
}

static int by_use(const void *a, const void *b) {
    const Who *x = a, *y = b;
    return (int)(y->n[0] + y->n[1]) - (int)(x->n[0] + x->n[1]);
}

static void *who_thread(void *arg) {
    int secs = (int)(intptr_t)arg, n = 0;
    HvMachine *m = hv_vm_machine();
    Who *w = calloc(MAX, sizeof *w);
    unsigned rounds = 0, awake = 0;
    if (!w) return NULL;
    for (; rounds < (unsigned)secs * 200; rounds++) {
        nanosleep(&(struct timespec){0, 5000000}, NULL);
        for (int c = 0; c < m->ncpus; c++) {
            const HvCpu *cpu = m->cpus[c];
            if (!cpu || cpu->off || cpu->in_wfi) continue;
            uint64_t base = cpu->ttbr0_el1;
            int i = 0;
            awake++;
            while (i < n && w[i].base != base) i++;
            if (i == MAX) continue;
            if (i == n) {
                w[n++].base = base;
                name_of(m, &w[i], 64 - (unsigned)(cpu->tcr_el1 & 63));
            }
            if (cpu->el == 0) w[i].thread = cpu->tpidr_el1, ttbr1 = cpu->ttbr1_el1;
            unsigned k = ++w[i].n[cpu->el != 0];
            if (!w[i].name[0] && (k & (k - 1)) == 0) name_of(m, &w[i], 64 - (unsigned)(cpu->tcr_el1 & 63)); /* it had just begun */
        }
    }
    for (int i = 0; i < n; i++) /* the runs of a program as one */
        for (int k = i + 1; w[i].name[0] && k < n; k++)
            if (!strcmp(w[i].name, w[k].name)) w[i].n[0] += w[k].n[0], w[i].n[1] += w[k].n[1], w[i].runs += w[k].runs + 1, w[k] = w[--n], k--;
    qsort(w, (size_t)n, sizeof *w, by_use);
    names_by_kernel(m, w, n);
    qsort(w, (size_t)n, sizeof *w, by_use);
    fprintf(stderr, "who: %d s, %.0f %% of a CPU, %d programs\n", secs, 100.0 * awake / rounds, n);
    for (int i = 0; i < n && i < 40; i++)
        fprintf(stderr, "who: %6.1f %% program %6.1f %% kernel  %3u x %s\n", 100.0 * w[i].n[0] / rounds, 100.0 * w[i].n[1] / rounds, w[i].runs + 1, w[i].name[0] ? w[i].name : "?");
    free(w);
    return NULL;
}

void hv_who(int secs) {
    pthread_t t;
    if (secs > 0 && secs <= 600 && pthread_create(&t, NULL, who_thread, (void *)(intptr_t)secs) == 0) pthread_detach(t);
}
