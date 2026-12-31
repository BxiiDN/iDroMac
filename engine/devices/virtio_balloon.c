#include "virtio_balloon.h"

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>
#ifdef __linux__
#include <linux/falloc.h>
#endif

#define INFLATEQ 0
#define DEFLATEQ 1
static uint64_t balloon_host_page(void) {
    static uint64_t cached;
    if (!cached) {
        long p = sysconf(_SC_PAGESIZE);
        cached = (p > 0 && (uint64_t)p > 0x4000ull) ? (uint64_t)p : 0x4000ull;
    }
    return cached;
}
#define HOST_PAGE (balloon_host_page())
#define PFN_SHIFT 12 /* the protocol's page, whatever the guest's own is */
#define CFG_NUM_PAGES 0
#define CFG_ACTUAL 4
#define MAX_PFNS 4096

/* Host pages [off, off + len) of guest RAM are no longer the guest's: give them back to the OS. A file's
   pages go at once (a hole); anonymous memory is marked reusable, which the kernel drops before compressing
   anything under memory pressure (measured on the Mac: given-back pages were dropped, kept pages compressed). */
static void give_back(HvVirtioBalloon *b, uint64_t off, uint64_t len) {
    int bad;
#ifdef __APPLE__
    if (b->ram_fd >= 0) {
        struct fpunchhole ph = {.fp_flags = 0, .reserved = 0, .fp_offset = (off_t)off, .fp_length = (off_t)len};
        bad = fcntl(b->ram_fd, F_PUNCHHOLE, &ph) != 0;
        if (!bad) msync(b->ram + off, len, MS_INVALIDATE);
    } else {
        bad = madvise(b->ram + off, len, MADV_FREE_REUSABLE) != 0;
    }
#else
    /* Linux: a file's pages go as a hole; anonymous pages are freed lazily (MADV_FREE), and read as zero
       once the kernel has taken them, which the guest allows for pages it gave away. MADV_FREE takes only
       private anonymous memory: shared memory the balloon was not told the file of goes as a hole too. */
    if (b->ram_fd >= 0) bad = fallocate(b->ram_fd, FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE, (off_t)off, (off_t)len) != 0;
    else bad = madvise(b->ram + off, len, MADV_FREE) != 0 && (errno != EINVAL || madvise(b->ram + off, len, MADV_REMOVE) != 0);
#endif
    if (bad) {
        if (b->failed++ < 4) fprintf(stderr, "hengevm: balloon: giving back %llu KB at +%llx failed: %s\n",
                                     (unsigned long long)(len >> 10), (unsigned long long)off, strerror(errno));
    } else {
        b->given_back += len / HOST_PAGE;
    }
}

static void take_back(HvVirtioBalloon *b, uint64_t off, uint64_t len) {
#ifdef __APPLE__
    if (b->ram_fd < 0) madvise(b->ram + off, len, MADV_FREE_REUSE); /* the guest has them again: count them as used */
#else
    (void)off; /* Linux: a page MADV_FREE left is the process's again as soon as it is written */
#endif
    b->taken_back += len / HOST_PAGE;
}

/* One element's page numbers, coalesced into runs of whole host pages. A driver may list the four 4 KB quarters
   of each 16 KB page, or (thinking in its own page size) only the first: both are handled, the second when no
   page number in the element has a quarter other than 0. */
static uint32_t handle_some(HvVirtioBalloon *b, const HvVirtqElem *e, uint32_t from, int inflate) {
    static uint32_t pfn[MAX_PFNS];
    uint32_t bytes = hv_virtq_read(&b->vio, e, from, pfn, sizeof pfn);
    uint32_t n = bytes / 4;
    int whole_pages = 1; /* every page number is the first quarter of a host page */
    for (uint32_t i = 0; i < n; i++)
        if (pfn[i] & 3) { whole_pages = 0; break; }
    if (!b->told_pattern && n) {
        b->told_pattern = 1;
        fprintf(stderr, "hengevm: balloon: the guest lists %s (first %u: %x %x %x %x)\n",
                whole_pages ? "one page number per 16 KB page" : "4 KB page numbers", n,
                pfn[0], n > 1 ? pfn[1] : 0, n > 2 ? pfn[2] : 0, n > 3 ? pfn[3] : 0);
    }
    if (inflate) b->inflated_pfns += n; else b->deflated_pfns += n;
    uint64_t run_off = 0, run_len = 0;
    uint64_t page = ~0ull;
    uint32_t quarters = 0;
    for (uint32_t i = 0; i <= n; i++) {
        uint64_t pa = i < n ? (uint64_t)pfn[i] << PFN_SHIFT : 0;
        uint64_t this_page = i < n ? (pa & ~(HOST_PAGE - 1)) : ~1ull;
        if (this_page != page) { /* the page before is complete, or not */
            if (page != ~0ull) {
                int whole = whole_pages || quarters == 0xf;
                if (whole && page >= b->ram_pa && page + HOST_PAGE <= b->ram_pa + b->ram_size) {
                    uint64_t off = page - b->ram_pa;
                    if (run_len && run_off + run_len == off) run_len += HOST_PAGE;
                    else {
                        if (run_len) (inflate ? give_back : take_back)(b, run_off, run_len);
                        run_off = off, run_len = HOST_PAGE;
                    }
                } else if (!whole) b->partial++;
                else b->out_of_ram++;
            }
            page = this_page, quarters = 0;
        }
        if (i < n) quarters |= 1u << ((pa >> PFN_SHIFT) & 3);
    }
    if (run_len) (inflate ? give_back : take_back)(b, run_off, run_len);
    return bytes;
}

/* macOS lists all it was asked for at once: 512 MB are 512 KB of page numbers. Returns the list's length. */
static uint32_t handle(HvVirtioBalloon *b, const HvVirtqElem *e, int inflate) {
    uint32_t at = 0, n;
    while ((n = handle_some(b, e, at, inflate)) > 0) at += n;
    return at;
}

/* 4 KB pages the guest has handed over: the driver's own count. */
static uint32_t held(const HvVirtioBalloon *b) {
    uint64_t in = __atomic_load_n(&b->inflated_pfns, __ATOMIC_RELAXED), out = __atomic_load_n(&b->deflated_pfns, __ATOMIC_RELAXED);
    return in > out ? (uint32_t)(in - out) : 0;
}

static void say(HvVirtioBalloon *b, uint32_t pages) {
    b->applied = pages;
    memcpy(b->vio.config + CFG_NUM_PAGES, &pages, 4);
}

static void on_reset(HvVirtio *v) {
    HvVirtioBalloon *b = v->dev;
    b->inflated_pfns = b->deflated_pfns = 0; /* a guest that starts anew has all of its memory */
    b->asked = 0, b->again = 0;
    say(b, 0);
}

static void notify(HvVirtio *v, int q) {
    HvVirtioBalloon *b = v->dev;
    if (q != INFLATEQ && q != DEFLATEQ) return;
    static HvVirtqElem e;
    int any = 0, r;
    while ((r = hv_virtq_pop(v, q, &e)) > 0) {
        /* The length is the list's, not the 0 bytes written: Apple's driver counts what it gave by it (inflateQueueEventHandler). */
        uint32_t len = handle(b, &e, q == INFLATEQ);
        if (q == INFLATEQ && b->asked) b->each = len / 4 >= 2 * b->asked ? 4 : 1;
        hv_virtq_push(v, q, &e, len);
        any = 1;
    }
    if (!any) return;
    b->asked = 0, b->again = 0;
    say(b, held(b)); /* before the driver hears of the completion and looks again */
    hv_virtio_interrupt_queue(v, q);
    static uint64_t told = ~0ull;
    uint64_t has = hv_virtio_balloon_actual(b) >> 20;
    if (told == ~0ull || (has > told ? has - told : told - has) >= 256) { /* every 256 MB of change, and the first */
        told = has;
        fprintf(stderr, "hengevm: balloon: the guest has given %llu MB of the %llu MB asked; %llu MB back to the OS so far\n", (unsigned long long)has,
                (unsigned long long)b->target >> (20 - PFN_SHIFT), (unsigned long long)((b->given_back - b->taken_back) * HOST_PAGE >> 20));
    }
}

static void config_write(HvVirtio *v, uint32_t off, uint64_t val, unsigned size) {
    if (off < CFG_ACTUAL || off + size > CFG_ACTUAL + 4) return; /* num_pages is the host's */
    memcpy(v->config + off, &val, size);
}

HvVirtioBalloon *hv_virtio_balloon_create(HvMachine *m, HvPcie *bus, uint8_t *ram, uint64_t ram_pa, uint64_t ram_size, int ram_fd) {
    HvVirtioBalloon *b = calloc(1, sizeof *b);
    HvVirtio *v = &b->vio;
    /* memory controller, other; VERSION_1 only. HV_BALLOON_FEATURES (hex, experiment): device features to offer too,
       with a third queue (stats) when bit 1 is in them. */
    const char *feat = getenv("HV_BALLOON_FEATURES");
    uint64_t features = feat ? strtoull(feat, NULL, 16) : 0;
    hv_virtio_init(v, m, 5, 0x058000, features & 2 ? 3 : 2, features);
    if (!getenv("HV_NO_MSIX")) hv_virtio_msix(v); /* without, macOS never hears what it is asked for */
    v->dev = b;
    v->notify = notify;
    v->config_write = config_write;
    v->on_reset = on_reset;
    b->each = 4;
    v->config_len = 8;
    b->ram = ram, b->ram_pa = ram_pa, b->ram_size = ram_size, b->ram_fd = ram_fd;
    hv_pcie_attach(bus, &v->pci);
    return b;
}

void hv_virtio_balloon_set_target(HvVirtioBalloon *b, uint64_t bytes) {
    if (!b) return;
    uint64_t pages = (bytes > b->ram_size ? b->ram_size : bytes) >> PFN_SHIFT;
    __atomic_store_n(&b->target, (uint32_t)pages & ~3u, __ATOMIC_RELEASE);
}

uint64_t hv_virtio_balloon_actual(const HvVirtioBalloon *b) {
    return b ? (uint64_t)held(b) << PFN_SHIFT : 0;
}

void hv_virtio_balloon_poll(HvVirtioBalloon *b) {
    if (!b || !(b->vio.status & 4)) return; /* the driver is not running yet: it reads num_pages when it starts */
    uint32_t target = __atomic_load_n(&b->target, __ATOMIC_ACQUIRE), has = held(b), more, ask;
    if (target == has && !b->asked) return;
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    uint64_t now = (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
    if (now < b->again) return;
    if (b->asked) { /* no answer: it had nothing to hand over. num_pages must not stay ahead of what it has */
        b->asked = 0, b->again = now + 2000000000ull;
        say(b, has);
        return;
    }
    if (target > has) {
        more = (target - has + b->each - 1) / b->each;
        /* The "correction" is three times the request, and only fails, as it must, with less than that handed over: at least a third
           more then, and what is too much comes back with the next request. */
        if (b->each > 1 && more <= has / 12) more = has / 12 + 1;
        if (((uint64_t)has + (uint64_t)more * b->each) << PFN_SHIFT > b->ram_size / 4 * 3) return;
        ask = has + more;
    } else {
        more = (has - target) / b->each;
        if (!more) return;
        ask = has - more;
    }
    if (target != b->told) {
        b->told = target;
        fprintf(stderr, "hengevm: balloon: asking the guest for %u MB\n", target >> (20 - PFN_SHIFT));
    }
    b->asked = more, b->again = now + 4000000000ull;
    say(b, ask);
    hv_virtio_config_changed(&b->vio);
}

int hv_virtio_balloon_save(const HvVirtioBalloon *b, HvStateBuf *buf) {
    if (!b || !buf) return -1;
    if (hv_virtio_save(&b->vio, buf) != 0) return -1;
    uint32_t target = __atomic_load_n(&b->target, __ATOMIC_ACQUIRE);
    hv_sbuf_u32(buf, target);
    hv_sbuf_u32(buf, b->applied);
    hv_sbuf_u64(buf, b->inflated_pfns);
    hv_sbuf_u64(buf, b->deflated_pfns);
    hv_sbuf_u64(buf, b->given_back);
    hv_sbuf_u64(buf, b->taken_back);
    hv_sbuf_u64(buf, b->partial);
    hv_sbuf_u64(buf, b->out_of_ram);
    hv_sbuf_u64(buf, b->failed);
    hv_sbuf_i32(buf, b->told_pattern);
    return buf->err ? -1 : 0;
}

int hv_virtio_balloon_load(HvVirtioBalloon *b, HvStateReader *r, int dry_run) {
    if (!b || !r) return -1;
    size_t vio_pos = r->pos;
    if (hv_virtio_load(&b->vio, r, 1) != 0) return -1;
    uint32_t target = hv_sread_u32(r);
    uint32_t applied = hv_sread_u32(r);
    uint64_t inflated_pfns = hv_sread_u64(r);
    uint64_t deflated_pfns = hv_sread_u64(r);
    uint64_t given_back = hv_sread_u64(r);
    uint64_t taken_back = hv_sread_u64(r);
    uint64_t partial = hv_sread_u64(r);
    uint64_t out_of_ram = hv_sread_u64(r);
    uint64_t failed = hv_sread_u64(r);
    int32_t told_pattern = hv_sread_i32(r);
    if (r->err || (told_pattern != 0 && told_pattern != 1)) {
        r->err = 1;
        return -1;
    }
    if (dry_run) return 0;

    HvStateReader vr = *r;
    vr.pos = vio_pos;
    if (hv_virtio_load(&b->vio, &vr, 0) != 0) return -1;
    __atomic_store_n(&b->target, target, __ATOMIC_RELEASE);
    b->applied = applied;
    b->inflated_pfns = inflated_pfns;
    b->deflated_pfns = deflated_pfns;
    b->given_back = given_back;
    b->taken_back = taken_back;
    b->partial = partial;
    b->out_of_ram = out_of_ram;
    b->failed = failed;
    b->told_pattern = told_pattern;
    return 0;
}
