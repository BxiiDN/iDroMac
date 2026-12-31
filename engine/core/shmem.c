/* The engine's memory, shared with copies of its process (direct.c).

   A copy made by fork gets private pages of everything that is private memory: what one process then writes, the others do
   not see. Direct execution goes from one to the other in the middle of the engine's work, so all that work touches has to
   be MAP_SHARED: its variables (.data and .bss, remapped below before anything has used them), the machine's tables and what
   comes from hv_shared_calloc. Mutexes and conditions in there need PTHREAD_PROCESS_SHARED. */
#include "shmem.h"

#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>

#if defined(__linux__) && defined(__aarch64__)
#include <link.h>
#include <stdio.h>
#include <sys/syscall.h>
#include <unistd.h>

#include "codekeep.h"

int hv_image_shared; /* 1: .data and .bss are */
static int wanted = -1;
static uint8_t *arena;
static uint64_t arena_used;

struct Image { uintptr_t a, file_end, end; };

static int find_image(struct dl_phdr_info *i, size_t size, void *arg) {
    (void)size;
    struct Image *im = arg;
    uintptr_t me = (uintptr_t)&hv_image_shared;
    for (int k = 0; k < i->dlpi_phnum; k++) {
        const ElfW(Phdr) *p = &i->dlpi_phdr[k];
        uintptr_t a = i->dlpi_addr + p->p_vaddr;
        if (p->p_type != PT_LOAD || !(p->p_flags & PF_W) || me < a || me >= a + p->p_memsz) continue;
        im->a = a & ~(uintptr_t)4095, im->file_end = a + p->p_filesz, im->end = (a + p->p_memsz + 4095) & ~(uintptr_t)4095;
        return 1;
    }
    return 0;
}

static int asked(void) {
    const char *e = getenv("HV_DIRECT");
    return e && atoi(e);
}

/* Before any other code of this library or program: nobody writes to its variables meanwhile. So HV_DIRECT has to be set
   by then (the app: before it loads the library). Not otherwise: a program that forks for itself (test_state) wants its
   variables apart. */
__attribute__((constructor(101))) static void share_image(void) {
    struct Image im = {0, 0, 0};
    if (!asked()) return;
    if (!dl_iterate_phdr(find_image, &im) || !im.a) return;
    int fd = (int)syscall(__NR_memfd_create, "hv-image", 1u /* MFD_CLOEXEC */);
    if (fd < 0) return;
    /* What the file gave, and a little more: a program's .bss begins with the C library's variables it refers to. */
    size_t n = ((im.file_end + 65536 + 4095) & ~(uintptr_t)4095) - im.a;
    if (n > im.end - im.a) n = im.end - im.a;
    int ok = ftruncate(fd, (off_t)(im.end - im.a)) == 0;
    for (size_t at = 0; ok && at < n;) {
        ssize_t w = pwrite(fd, (const void *)(im.a + at), n - at, (off_t)at);
        if (w <= 0) ok = 0;
        else at += (size_t)w;
    }
    if (ok) ok = mmap((void *)im.a, im.end - im.a, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, fd, 0) == (void *)im.a;
    close(fd);
    hv_image_shared = ok;
}

int hv_share_on(void) {
    if (wanted >= 0) return wanted;
    wanted = 0;
    if (!asked()) return 0;
    if (!hv_image_shared) {
        fprintf(stderr, "direct: this process's variables cannot be shared: everything is translated\n");
        return 0;
    }
    int fd = (int)syscall(__NR_memfd_create, "hv-shared", 1u);
    if (fd < 0) return 0;
    if (ftruncate(fd, (off_t)HV_SHARE_SIZE) == 0) {
        void *p = hv_fix_map(HV_SHARE_AT, HV_SHARE_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_NORESERVE, fd);
        if (p != MAP_FAILED) arena = p, wanted = 1;
    }
    close(fd);
    if (!wanted) fprintf(stderr, "direct: no place for the shared memory: everything is translated\n");
    return wanted;
}

int hv_in_shared(const void *p) { return arena && (uintptr_t)p - (uintptr_t)arena < HV_SHARE_SIZE; }

void *hv_shared_calloc(size_t n, size_t size) {
    if (!hv_share_on()) return calloc(n, size);
    size_t bytes = (n * size + 64 + 16383) & ~(size_t)16383; /* few and large: whole pages each, its size in front */
    uint64_t at = __atomic_fetch_add(&arena_used, bytes, __ATOMIC_RELAXED);
    if (at + bytes > HV_SHARE_SIZE) return NULL;
    *(size_t *)(void *)(arena + at) = bytes;
    return arena + at + 64;
}

void hv_shared_free(void *p) {
    if (!p) return;
    if (!hv_in_shared(p)) {
        free(p);
        return;
    }
    uint8_t *q = (uint8_t *)p - 64;
    madvise(q, *(size_t *)(void *)q, MADV_REMOVE); /* the memory; its addresses are not used again */
}

#else
int hv_share_on(void) { return 0; }
int hv_in_shared(const void *p) { (void)p; return 0; }
void *hv_shared_calloc(size_t n, size_t size) { return calloc(n, size); }
void hv_shared_free(void *p) { free(p); }
#endif

void hv_mutex_init(pthread_mutex_t *m, int recursive) {
    pthread_mutexattr_t a;
    pthread_mutexattr_init(&a);
    if (recursive) pthread_mutexattr_settype(&a, PTHREAD_MUTEX_RECURSIVE);
    if (hv_share_on()) pthread_mutexattr_setpshared(&a, PTHREAD_PROCESS_SHARED);
    pthread_mutex_init(m, &a);
    pthread_mutexattr_destroy(&a);
}

void hv_cond_init(pthread_cond_t *c) {
    pthread_condattr_t a;
    pthread_condattr_init(&a);
    if (hv_share_on()) pthread_condattr_setpshared(&a, PTHREAD_PROCESS_SHARED);
    pthread_cond_init(c, &a);
    pthread_condattr_destroy(&a);
}

void *hv_fix_map(uint64_t at, size_t bytes, int prot, int flags, int fd) {
#ifdef __linux__
    void *p = mmap((void *)(uintptr_t)at, bytes, prot, flags | MAP_FIXED_NOREPLACE, fd, 0);
    if (p == MAP_FAILED || (uintptr_t)p == at) return p;
    munmap(p, bytes); /* a kernel that does not know the flag takes the address as a hint */
#else
    (void)at, (void)bytes, (void)prot, (void)flags, (void)fd;
#endif
    return MAP_FAILED;
}
