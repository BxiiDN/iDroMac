/* Which host CPU an instruction needs, and this phone taken for an older one (HV_HOST_GEN), to test without having it. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "android_host.h"

#define H1(n) (1ull << (n))
#define H2(n) (1ull << (n))

/* The first match counts: the narrower encodings come before the wider ones. h1/h2: the HWCAP or HWCAP2 bit. */
static const struct {
    uint32_t mask, value;
    const char *name;
    uint64_t h1, h2;
} needs[] = {
    /* ARMv8.0, optional */
    {0x7fe0e000, 0x1ac04000, "crc32", H1(7), 0},
    {0xffff0c00, 0x4e280800, "aes", H1(3), 0},
    {0xbfe0fc00, 0x0ee0e000, "pmull", H1(4), 0},
    {0xffe0cc00, 0x5e000000, "sha1", H1(5), 0},
    {0xffe08c00, 0x5e000000, "sha2", H1(6), 0},
    {0xffffcc00, 0x5e280800, "sha1/sha2", H1(6), 0},
    /* 8.1 */
    {0x3ffffc00, 0x38bfc000, "lrcpc", H1(15), 0}, /* LDAPR: 8.3 */
    {0x3fa07c00, 0x08a07c00, "lse", H1(8), 0},    /* CAS */
    {0xbfa07c00, 0x08207c00, "lse", H1(8), 0},    /* CASP */
    {0x3f200c00, 0x38200000, "lse", H1(8), 0},    /* LDADD ... SWP */
    {0x3fa08000, 0x08800000, "lor", H1(8), 0},   /* LDLAR, STLLR: no HWCAP of their own */
    {0xbf20f400, 0x2e008400, "rdm", H1(12), 0},
    {0xff20f400, 0x7e008400, "rdm", H1(12), 0},
    {0xbf00d400, 0x2f00d000, "rdm", H1(12), 0},
    {0xff00d400, 0x7f00d000, "rdm", H1(12), 0},
    /* 8.2 */
    {0xffff7c00, 0x1ee24000, NULL, 0, 0}, /* FCVT from half: ARMv8.0 */
    {0x7fe00000, 0x1ee00000, "fp16", H1(9), 0},
    {0x7fe00000, 0x1ec00000, "fp16", H1(9), 0},
    {0xffc00000, 0x1fc00000, "fp16", H1(9), 0},
    {0x9f60c400, 0x0e400400, "fp16", H1(10), 0},
    {0xdf60c400, 0x5e400400, "fp16", H1(10), 0},
    {0x9f7e0c00, 0x0e780800, "fp16", H1(10), 0},
    {0xdf7e0c00, 0x5e780800, "fp16", H1(10), 0},
    {0xbf7fcc00, 0x0e30c800, "fp16", H1(10), 0},
    {0xbfc0b400, 0x0f001000, "fp16", H1(10), 0},
    {0x9fc0f400, 0x0f009000, "fp16", H1(10), 0},
    {0xffc0b400, 0x5f001000, "fp16", H1(10), 0},
    {0xdfc0f400, 0x5f009000, "fp16", H1(10), 0},
    {0xbff8fc00, 0x0f00fc00, "fp16", H1(10), 0},
    {0x9ff0fc00, 0x0f10e400, "fp16", H1(10), 0}, /* to and from fixed point */
    {0x9ff0fc00, 0x0f10fc00, "fp16", H1(10), 0},
    {0xdff0fc00, 0x5f10e400, "fp16", H1(10), 0},
    {0xdff0fc00, 0x5f10fc00, "fp16", H1(10), 0},
    {0x9fe0fc00, 0x0e809400, "dotprod", H1(20), 0},
    {0x9fc0f400, 0x0f80e000, "dotprod", H1(20), 0},
    {0xffffffe0, 0xd50b7c20, "dcpop", H1(16), 0},
    {0xffe0f000, 0xce608000, "sha512", H1(21), 0},
    {0xfffffc00, 0xcec08000, "sha512", H1(21), 0},
    {0xffe0fc00, 0xce608c00, "sha3", H1(17), 0},
    {0xffc08000, 0xce000000, "sha3", H1(17), 0},
    {0xffe00000, 0xce800000, "sha3", H1(17), 0},
    {0xbf60fc00, 0x0e20ec00, "fhm", H1(23), 0},
    {0xbf60fc00, 0x2e20cc00, "fhm", H1(23), 0},
    {0xbfc0b400, 0x0f800000, "fhm", H1(23), 0},
    {0xbfc0b400, 0x2f808000, "fhm", H1(23), 0},
    {0x1e000000, 0x04000000, "sve", H1(22), 0},
    /* 8.3 */
    {0xfffffc00, 0x1e7e0000, "jscvt", H1(13), 0},
    {0xbf20e400, 0x2e00c400, "fcma", H1(14), 0},
    {0xbf20ec00, 0x2e00e400, "fcma", H1(14), 0},
    {0xbf009400, 0x2f001000, "fcma", H1(14), 0},
    {0xfe9ff800, 0xd61f0800, "pauth", H1(30), 0}, /* those that are no hints */
    {0xffff0000, 0xdac10000, "pauth", H1(30), 0},
    {0xff200400, 0xf8200400, "pauth", H1(30), 0},
    {0xffe0fc00, 0x9ac03000, "pauth", H1(31), 0},
    /* 8.4 */
    {0x3f200c00, 0x19000000, "lrcpc2", H1(26), 0},
    {0xffe07c10, 0xba000400, "flagm", H1(27), 0},
    {0xffffbc1f, 0x3a00080d, "flagm", H1(27), 0},
    {0xffffffff, 0xd500401f, "flagm", H1(27), 0}, /* CFINV */
    {0xffdfffe0, 0xd51b42a0, "dit", H1(24), 0},
    {0xfffff0ff, 0xd503405f, "dit", H1(24), 0},
    /* 8.5 */
    {0xffbe7c00, 0x1e284000, "frintts", 0, H2(8)},
    {0x9fbfec00, 0x0e21e800, "frintts", 0, H2(8)},
    {0xffffffff, 0xd50330ff, "sb", H1(29), 0},
    {0xffdfffe0, 0xd51b42c0, "ssbs", H1(28), 0},
    {0xffffffbf, 0xd500401f, "flagm2", 0, H2(7)},
    {0xffffffdf, 0xd500405f, "flagm2", 0, H2(7)},
    {0xffffffe0, 0xd50b7d20, "dcpodp", 0, H2(0)},
    {0xfe400000, 0x68000000, "mte", 0, H2(18)}, /* STGP */
    {0xbfc00000, 0x91800000, "mte", 0, H2(18)}, /* ADDG, SUBG */
    {0xdfe0fc00, 0x9ac00000, "mte", 0, H2(18)},
    {0xffe0fc00, 0x9ac01400, "mte", 0, H2(18)},
    {0xffe0fc00, 0x9ac01000, "mte", 0, H2(18)},
    {0xff200000, 0xd9200000, "mte", 0, H2(18)},
    /* 8.6 and after */
    {0xbfe0fc00, 0x0e809c00, "i8mm", 0, H2(13)},
    {0xdfe0f400, 0x4e80a400, "i8mm", 0, H2(13)},
    {0xbf40f400, 0x0f00f000, "i8mm/bf16", 0, H2(13)},
    {0xbfe0fc00, 0x2e40fc00, "bf16", 0, H2(14)},
    {0xffe0fc00, 0x6e40ec00, "bf16", 0, H2(14)},
    {0xfffffc00, 0x1e634000, "bf16", 0, H2(14)},
    {0xffffffc0, 0xd5031000, "wfxt", 0, H2(31)},
    {0x3b200c00, 0x19000400, "mops", 0, H2(43)},
};

const char *hv_host_insn_needs(uint32_t w, uint64_t *h1, uint64_t *h2) {
    for (unsigned i = 0; i < sizeof needs / sizeof *needs; i++)
        if ((w & needs[i].mask) == needs[i].value) {
            *h1 = needs[i].h1, *h2 = needs[i].h2;
            return needs[i].name;
        }
    *h1 = *h2 = 0;
    return NULL;
}

/* What the kernel says on phones of each generation. */
static const struct {
    const char *name;
    unsigned long h1, h2;
} gens[] = {
    {"8.0", 0x8ff, 0},           /* Cortex-A53, A72, A73: Snapdragon 835, 680 */
    {"8.1", 0x19ff, 0},          /* no phone's: atomics and RDM alone */
    {"8.2", 0x119fff, 0},        /* Cortex-A55, A75 to A77: Snapdragon 845 to 870 */
    {"8.2ssbs", 0x10119fff, 0},  /* Cortex-A78, X1: Snapdragon 888, Tensor G1 and G2 */
    {"8.4", 0x4fb7fffful & ~(1ul << 22), 0}, /* no phone's: with pointer authentication, without 8.5 */
    {"9.0", 0xffbffffful, 0x3e1c5}, /* Cortex-X2, A710 and after, without SVE: Snapdragon 8 Gen 1 */
};

int hv_host_gen(unsigned long *h1, unsigned long *h2) {
    const char *g = getenv("HV_HOST_GEN");
    for (unsigned i = 0; g && i < sizeof gens / sizeof *gens; i++)
        if (!strcmp(g, gens[i].name)) {
            *h1 &= gens[i].h1, *h2 &= gens[i].h2;
            return 1;
        }
    return 0;
}

static uint64_t refused, looked;

void hv_host_refuse(uint32_t *w, uint32_t n, uint64_t pc) {
    unsigned long have1, have2;
    hv_android_hwcaps(&have1, &have2);
    __atomic_fetch_add(&looked, n, __ATOMIC_RELAXED);
    for (uint32_t i = 0; i < n; i++) {
        uint64_t h1, h2;
        const char *name = hv_host_insn_needs(w[i], &h1, &h2);
        if (!name || ((have1 & h1) == h1 && (have2 & h2) == h2)) continue;
        if (__atomic_fetch_add(&refused, 1, __ATOMIC_RELAXED) < 3000)
            fprintf(stderr, "hostgen: refused %08x (%s) in the block at %llx, word %u\n", w[i], name, (unsigned long long)pc, i);
        w[i] = 0x0000dead; /* UDF: SIGILL when it is reached, as on that phone */
    }
}

int hv_host_refusing(void) {
    static int on = -1;
    if (on < 0) on = getenv("HV_HOST_GEN") != NULL;
    return on;
}

void hv_host_refuse_report(FILE *f) {
    if (hv_host_refusing())
        fprintf(f, "hostgen: %s: %llu instructions written, %llu refused\n", getenv("HV_HOST_GEN"), (unsigned long long)looked, (unsigned long long)refused);
}
