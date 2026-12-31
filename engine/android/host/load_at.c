/* Loads the engine's library where macOS never puts anything of a program's: core/direct.c needs that. Android puts libraries at
   0x7x........, in the middle of what is a heap to macOS. A library of its own, which the app loads first; the usual
   System.loadLibrary("hayate") then finds the engine loaded already. If this fails that loads it as ever, and direct.c, which
   looks at where it is, leaves everything to the translator. */
#include <android/dlext.h>
#include <dlfcn.h>
#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/mman.h>
#include <sys/random.h>

#define AT 0x2600000000ull /* free up to 0x2700000000 (core/codekeep.h) */
#define ROOM (1ull << 30)  /* for the library: 187 MB, most of it .bss */

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *unused) {
    (void)vm, (void)unused;
    const char *want = getenv("HV_DIRECT");
    if (!want || !atoi(want)) return JNI_VERSION_1_6;
    uint32_t r = 0;
    if (getrandom(&r, sizeof r, 0) != sizeof r) r = 0;
    void *at = (void *)(uintptr_t)(AT + (r % ((3ull << 30) >> 14) << 14)); /* somewhere else each time */
    void *p = mmap(at, ROOM, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE | MAP_FIXED_NOREPLACE, -1, 0);
    if (p != at) {
        if (p != MAP_FAILED) munmap(p, ROOM);
        return JNI_VERSION_1_6;
    }
    const android_dlextinfo how = {.flags = ANDROID_DLEXT_RESERVED_ADDRESS, .reserved_addr = p, .reserved_size = ROOM};
    if (!android_dlopen_ext("libhayate.so", RTLD_NOW, &how)) {
        fprintf(stderr, "direct: %s\n", dlerror());
        munmap(p, ROOM);
    }
    return JNI_VERSION_1_6;
}
