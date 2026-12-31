/* The display's refresh events (devices/pvg_lite.c): asked for or not, unseen, the switch, and nothing while paused. */
#include "../devices/pvg_lite.c"

static uint8_t page[0x4000];
static atomic_int pends, wakes;

void hv_gicv3_pend(HvGic *g, int irq) { (void)g; if (irq == 49) atomic_fetch_add(&pends, 1); }
void hv_machine_wake(HvMachine *m) { (void)m; atomic_fetch_add(&wakes, 1); }
void *hv_phys_ptr(HvMachine *m, uint64_t pa, uint64_t n) { (void)m; return pa == 0x8000 && n <= sizeof page ? page : NULL; }
int hv_machine_add_mmio(HvMachine *m, uint64_t pa, uint64_t size, void *o, uint64_t (*r)(void *, uint64_t, unsigned),
                        void (*w)(void *, uint64_t, uint64_t, unsigned), const char *n) {
    (void)pa, (void)size, (void)o, (void)r, (void)w, (void)n;
    m->nmmio++;
    return 0;
}
HvPvgMetal *hv_pvg_metal_create(HvPvgLite *l) { (void)l; return NULL; }
void hv_pvg_metal_submit(HvPvgMetal *m, HvPvgLite *l, uint32_t ch, uint32_t *c, uint32_t n) { (void)m, (void)l, (void)ch, (void)c, (void)n; }
int hv_pvg_metal_snapshot(HvPvgMetal *m, uint8_t *b, uint32_t w, uint32_t h) { (void)m, (void)b, (void)w, (void)h; return -1; }
int hv_pvg_metal_frame(HvPvgMetal *m, const uint8_t **p, uint32_t *w, uint32_t *h) { (void)m, (void)p, (void)w, (void)h; return -1; }
void hv_pvg_metal_unmap(HvPvgMetal *m, uint32_t k) { (void)m, (void)k; }
void hv_pvg_metal_cursor_moved(HvPvgMetal *m) { (void)m; }
void hv_pvg_metal_set_layer(HvPvgMetal *m, void *l) { (void)m, (void)l; }
uint64_t hv_pvg_metal_gpu_frames(HvPvgMetal *m) { (void)m; return 0; }
void hv_dma_written(HvMachine *m, uint64_t pa, uint64_t n) { (void)m, (void)pa, (void)n; }

#ifdef __ANDROID__
int hv_pvg_capture_enabled(void) { return 0; }
void hv_pvg_capture_command(HvPvgLite *l, uint32_t ch, const uint32_t *c, uint32_t n) { (void)l, (void)ch, (void)c, (void)n; }
#endif

static int bad;
#define CHECK(c) do { if (!(c)) printf("FAIL %d: %s\n", __LINE__, #c), bad = 1; } while (0)
#define EVENTS (*(uint32_t *)(page + 0x100))
#define MASK (*(uint32_t *)(page + 0x104))

int main(void) {
    HvMachine *m = calloc(1, sizeof *m);
    m->ncpus = 1;
    HvPvgLite *p = hv_pvg_lite_create(m, NULL, 0, 0, 49, 48);
    CHECK(!hv_pvg_lite_vblank(p)); /* no display yet */
    p->display_pa = 0x8000;
    MASK = 7;
    CHECK(!hv_pvg_lite_vblank(p) && !EVENTS && !pends); /* not asked for */
    MASK = 0xf, EVENTS = 2;
    CHECK(hv_pvg_lite_vblank(p) && EVENTS == 0xa && pends == 1 && wakes == 1); /* the others stay */
    CHECK(gfx_read(p, 0x1014, 4) == 1 && gfx_read(p, 0x1014, 4) == 0);
    int again = 0;
    for (int i = 0; i < 16; i++) again += hv_pvg_lite_vblank(p);
    CHECK(again == 2); /* unseen: every eighth */
    EVENTS = 0;
    CHECK(hv_pvg_lite_vblank(p));
    EVENTS = 0, m->stw_active = 2;
    CHECK(!hv_pvg_lite_vblank(p) && !EVENTS); /* paused to be saved */
    m->stw_active = 1;
    CHECK(hv_pvg_lite_vblank(p)); /* the CPUs' own stops are not that */
    m->stw_active = 0;

    int before = pends;
    hv_pvg_lite_set_vblank(p, 1);
    hv_pvg_lite_set_vblank(p, 1);
    for (int i = 0; i < 1000; i++) usleep(1000), __atomic_store_n(&EVENTS, 0, __ATOMIC_RELEASE);
    int n = pends - before;
    printf("%d a second\n", n);
    CHECK(n > 40 && n < 80); /* one thread; usleep(1000) takes a little more, so may the second */
    hv_pvg_lite_set_vblank(p, 0);
    usleep(60000);
    before = pends;
    usleep(200000);
    CHECK(pends == before);
    EVENTS = 0;
    hv_pvg_lite_set_vblank(p, 1);
    usleep(100000);
    CHECK(pends > before);
    m->stw_active = 2;
    hv_pvg_lite_quiesce(p);
    EVENTS = 0;
    usleep(100000);
    CHECK(!EVENTS);
    printf(bad ? "test_pvg_vblank: failed\n" : "test_pvg_vblank: ok\n");
    return bad;
}
