/* The app moving cold memory out by itself (android/host/ram_tidy.c), with madvise(MADV_PAGEOUT) on a mapped file, which
   needs no swap here. Newer kernels' madvise leaves pages that are mapped twice where they are (/proc/self/reclaim does not),
   so the file is mapped once and looked at with pread. Run in a directory on a disk: test_ram_tidy FILE
     cc -O2 -Iandroid/host tests/test_ram_tidy.c -lpthread -o test_ram_tidy */
#include "../android/host/ram_tidy.c"

#define SIZE (96 * MB)
#define HOT (8 * MB)
static uint64_t *a;
static int file, stop, bad;
static uint64_t hot_rounds;

static uint64_t seen(uint64_t i) {
    uint64_t v = 0;
    return pread(file, &v, 8, (off_t)(i * 8)) == 8 ? v : 0;
}

static uint64_t value(uint64_t i, uint64_t gen) { return (i * 0x9e3779b97f4a7c15ull) ^ gen; }

/* The first HOT bytes are used all the time, the rest a page now and then: written in memory, read as a file. */
static void *hot(void *arg) {
    (void)arg;
    const uint64_t n = HOT / 8;
    for (uint64_t gen = 1; !__atomic_load_n(&stop, __ATOMIC_RELAXED); gen++, hot_rounds++) {
        for (uint64_t i = 0; i < n; i += 128) __atomic_store_n(&a[i], value(i, gen), __ATOMIC_SEQ_CST);
        for (uint64_t i = 0; i < n; i += 128)
            if (seen(i) != value(i, gen)) bad++;
    }
    return NULL;
}
static void *cold(void *arg) {
    uint64_t x = 88172645463325252ull + (uintptr_t)arg * 7919, lane = (uintptr_t)arg;
    const uint64_t first = HOT / 4096, pages = SIZE / 4096 - first;
    while (!__atomic_load_n(&stop, __ATOMIC_RELAXED)) {
        x ^= x << 13, x ^= x >> 7, x ^= x << 17;
        uint64_t p = first + x % pages, i = p * 512 + lane; /* its own word of the page: add one, and see it in the file */
        uint64_t v = __atomic_add_fetch(&a[i], 1, __ATOMIC_SEQ_CST);
        if (seen(i) != v) bad++;
        if (a[p * 512 + 511] != value(p, 7)) bad++;
        usleep(200);
    }
    return NULL;
}
static int check(int ok, const char *what) {
    printf("%s  %s\n", ok ? "ok  " : "FAIL", what);
    return !ok;
}
int main(int argc, char **argv) {
    const char *path = argc > 1 ? argv[1] : "tidy.bin";
    int fd = file = open(path, O_RDWR | O_CREAT | O_TRUNC, 0600), fails = 0;
    if (fd < 0 || ftruncate(fd, SIZE) != 0) return perror(path), 1;
    unlink(path);
    a = mmap(NULL, SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (a == MAP_FAILED) return perror("mmap"), 1;
    for (uint64_t p = 0; p < SIZE / 4096; p++) a[p * 512 + 511] = value(p, 7);
    fdatasync(fd);
    /* Always short of memory, but not so short that it moves what is in use too */
    uint64_t m[3];
    char low[32];
    meminfo(m);
    snprintf(low, sizeof low, "%llu", (unsigned long long)(m[1] / MB * 2));
    setenv("HV_TIDY_LOW", low, 1), setenv("HV_TIDY_HIGH", "9999999", 1), setenv("HV_TIDY_SWAP_KEEP", "0", 1);
    pagemap_fd = open("/proc/self/pagemap", O_RDONLY | O_CLOEXEC);
    hv_ram_tidy_add((uint8_t *)a + 100, NULL, SIZE - 200); /* not on a page boundary: only whole pages inside */
    fails += check(nranges == 1 && range[0].base == (uint8_t *)a + 4096 && range[0].bytes == SIZE - 8192, "whole pages only");
    fails += check(present((uint8_t *)a + 32 * MB, MB) == 256, "present before");
    fails += check(look(&range[0], 32, 0) == MB, "a chunk goes");
    fails += check(present(range[0].base + 32 * MB, MB) == 0, "gone");
    uint8_t in[256];
    int still = 0;
    if (mincore(range[0].base + 32 * MB, MB, in) != 0) still = 256;
    for (int i = 0; i < 256; i++) still += in[i] & 1;
    printf("      %d of 256 pages still in the file's cache\n", still);
    fails += check(look(&range[0], 32, 0) == 0, "nothing to do again");
    volatile uint64_t *p = (volatile uint64_t *)(range[0].base + 32 * MB);
    for (int i = 0; i < 200; i++) (void)p[i * 512];
    fails += check(look(&range[0], 32, 0) == 0 && range[0].chunk[32].rest == 2, "back at once: left alone for two looks");
    look(&range[0], 32, 0), look(&range[0], 32, 0);
    fails += check(look(&range[0], 32, 0) > 0, "then tried again");
    pthread_t t[4];
    pthread_create(&t[0], NULL, hot, NULL);
    for (uintptr_t i = 1; i < 4; i++) pthread_create(&t[i], NULL, cold, (void *)i);
    pthread_t tidy;
    pthread_create(&tidy, NULL, tidy_thread, NULL);
    int secs = argc > 2 ? atoi(argv[2]) : 15;
    sleep((unsigned)secs);
    stop = 1;
    for (int i = 0; i < 4; i++) pthread_join(t[i], NULL);
    int rests = 0;
    for (uint64_t i = 0; i < HOT / CHUNK - 1; i++) rests += range[0].chunk[i].again > 0;
    fails += check(rests >= 6, "what is in use is left alone");
    fails += check(hv_ram_tidy_moved_mb() > 90, "the rest was moved");
    for (uint64_t q = 0; q < SIZE / 4096; q++) if (a[q * 512 + 511] != value(q, 7)) bad++;
    fails += check(bad == 0, "every byte as written");
    printf("%llu MB moved in %d s, %llu rounds of the hot part, %d chunks resting, %d wrong\n", (unsigned long long)hv_ram_tidy_moved_mb(), secs, (unsigned long long)hot_rounds, rests, bad);
    return fails != 0;
}
