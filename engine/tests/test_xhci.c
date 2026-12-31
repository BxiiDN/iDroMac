/* The xHCI controller (devices/xhci.c) without a Mac: does the guest read every event once and in order,
   however slowly it reads, and does a port reset take its time? (Events written over unread ones cost
   macOS 13 its keyboard and pointer for 4 minutes, one boot in four.) */
#include <math.h>
#include <unistd.h>
#include "xhci.c"
static uint8_t ram[1 << 20];
void *hv_phys_ptr(HvMachine *m, uint64_t pa, uint64_t n) { (void)m; return pa + n <= sizeof ram ? ram + pa : NULL; }
int hv_phys_read(HvMachine *m, uint64_t pa, void *b, unsigned n) { void *p = hv_phys_ptr(m, pa, n); if (!p) return -1; memcpy(b, p, n); return 0; }
int hv_phys_write(HvMachine *m, uint64_t pa, const void *b, unsigned n) { void *p = hv_phys_ptr(m, pa, n); if (!p) return -1; memcpy(p, b, n); return 0; }
void hv_machine_wake(HvMachine *m) { (void)m; }
static int irq; void hv_pci_set_intx(HvPciDev *d, int l) { (void)d; irq = l; }
void hv_pci_init(HvPciDev *d, uint16_t a, uint16_t b, uint32_t c, uint16_t e, uint16_t f) { (void)d; (void)a; (void)b; (void)c; (void)e; (void)f; }
void hv_pci_add_bar(HvPciDev *d, int b, uint64_t s, int w) { (void)d; (void)b; (void)s; (void)w; }
int hv_pcie_attach(HvPcie *b, HvPciDev *d) { (void)b; (void)d; return 0; }
int hv_pci_dev_save(const HvPciDev *d, HvStateBuf *b) { (void)d; (void)b; return 0; }
int hv_pci_dev_load(HvPciDev *d, HvStateReader *r, int dry) { (void)d; (void)r; (void)dry; return 0; }
static HvXhci X; static HvMachine *M;
#define RING(s) (0x10000 + 0x8000 * (s))
static int segs, size; static uint32_t rd_i, rd_s; static int ccs; static uint64_t next_id, bad;
static void setup(int nseg, int sz) {
    memset(ram, 0, sizeof ram); memset(&X, 0, sizeof X); X.m = M; X.pci.opaque = &X; pthread_mutex_init(&X.mu, NULL); reset(&X);
    segs = nseg; size = sz; rd_i = rd_s = 0; ccs = 1; next_id = 1; bad = 0;
    for (int s = 0; s < nseg; s++) { uint64_t e[2] = {RING(s), (uint64_t)sz}; memcpy(ram + 0x1000 + 16 * s, e, 16); }
    bar_write(&X.pci, 0, RT + 0x28, (uint64_t)nseg, 4); bar_write(&X.pci, 0, RT + 0x38, RING(0), 8); bar_write(&X.pci, 0, RT + 0x30, 0x1000, 8);
    bar_write(&X.pci, 0, OP, 5, 4); bar_write(&X.pci, 0, RT + 0x20, 3, 4);
}
static int consume(int max) { /* the guest's side */
    int n = 0;
    while (n < max) {
        uint32_t t[4]; memcpy(t, ram + RING(rd_s) + 16 * rd_i, 16);
        if ((int)(t[3] & 1) != ccs) break;
        if (t[0] != (uint32_t)next_id) bad++;
        next_id++; n++;
        if ((int)++rd_i == size) { rd_i = 0; if ((int)++rd_s == segs) rd_s = 0, ccs ^= 1; }
    }
    bar_write(&X.pci, 0, RT + 0x38, (RING(rd_s) + 16 * rd_i) | 8, 8);
    return n;
}
int main(void) {
    int fail = 0; srand(1);
    for (int nseg = 1; nseg <= 2; nseg++) for (int sz = 16; sz <= 1024; sz *= 4) for (int slow = 0; slow < 3; slow++) {
        setup(nseg, sz);
        uint64_t sent = 0;
        /* the start of the controller reported its connected ports: take those out */
        for (uint32_t t[4];; rd_i++) {
            memcpy(t, ram + RING(0) + 16 * rd_i, 16);
            if (!(t[3] & 1)) break;
        }
        consume(0);
        for (int r = 0; r < 4000; r++) {
            int burst = rand() % (slow == 2 ? nseg * sz + 500 : slow ? 40 : 4);
            while (burst-- > 0 && sent + 1 - next_id < (uint64_t)(nseg * sz + 900)) event(&X, ++sent, 0, TRB_PORT_STATUS << 10);
            consume(1 + rand() % (slow ? 60 : 8));
        }
        while (consume(100000)) {}
        int ok = !bad && next_id == sent + 1;
        printf("segments %d of %4d, pace %d: sent %llu read %llu out of order %llu %s\n", nseg, sz, slow, (unsigned long long)sent, (unsigned long long)next_id - 1, (unsigned long long)bad, ok ? "ok" : "FAILED"); fail |= !ok;
    }
    /* a port reset: PR for 10 ms, then enabled with PRC and one event */
    setup(1, 64); uint32_t i0 = X.intr[0].index; uint32_t P = PORTREGS;
    bar_write(&X.pci, 0, P, 0x611, 4); uint64_t a = bar_read(&X.pci, 0, P, 4); bar_write(&X.pci, 0, P, 0x611, 4); usleep(5000); uint64_t b = bar_read(&X.pci, 0, P, 4); usleep(7000); hv_xhci_poll(&X); uint64_t c = bar_read(&X.pci, 0, P, 4);
    int ok = (a & 0x12) == 0x10 && (b & 0x12) == 0x10 && (c & 0x12) == 2 && (c & PORT_PRC) && X.intr[0].index == i0 + 1 && irq;
    printf("port reset: at once %llx, 5 ms %llx, 12 ms %llx, events %u %s\n", (unsigned long long)a, (unsigned long long)b, (unsigned long long)c, X.intr[0].index - i0, ok ? "ok" : "FAILED");
    fail |= !ok;
    /* a trackpad's scrolling: nothing before the guest's driver has asked for it; then movements the guest has not taken yet become
       one, and every phase arrives */
    struct HvXhciDev *d = &X.dev[PAD]; uint8_t set[8] = {0x21, 9, 0, 3, 0, 0, 1, 0}, r[64];
    int before = hv_xhci_scroll(&X, 1, 1, 2, 2, HV_SCROLL_BEGAN);
    control(&X, PAD, set, r, sizeof r);
    int32_t left = 0, sum = 0; int order = 1, was = 0, reports = 0;
    static const int phases[] = {HV_SCROLL_MAY_BEGIN, HV_SCROLL_BEGAN, HV_SCROLL_CHANGED, HV_SCROLL_CHANGED, HV_SCROLL_CHANGED, HV_SCROLL_ENDED, HV_SCROLL_GLIDE, HV_SCROLL_GLIDES, HV_SCROLL_GLIDES, HV_SCROLL_GLIDE_ENDED};
    static const int want[] = {HV_SCROLL_MAY_BEGIN, HV_SCROLL_BEGAN, HV_SCROLL_CHANGED, HV_SCROLL_ENDED, HV_SCROLL_GLIDE, HV_SCROLL_GLIDES, HV_SCROLL_GLIDE_ENDED};
    for (int i = 0; i < 10; i++) { int moves = i && i != 5 && i != 9; left += moves ? -7 * i : 0; order &= hv_xhci_scroll(&X, 0, moves ? -7 * i : 0, 0, 5, phases[i]); }
    for (; d->rhead != d->rtail; d->rhead++, reports++) { uint8_t *p = d->reports[d->rhead % HV_XHCI_REPORTS]; int32_t v; memcpy(&v, p + 8, 4); sum += v == 1 ? 0 : (int)floor(v * 10 / 65536.0); order &= v != 0; /* as macOS counts */ was = p[12]; order &= reports < 7 && was == want[reports]; }
    ok = !before && order && reports == 7 && sum == left;
    printf("scrolling: before the driver %d, 10 movements in %d reports, sum %d of %d %s\n", before, reports, sum, left, ok ? "ok" : "FAILED");
    return fail | !ok;
}
