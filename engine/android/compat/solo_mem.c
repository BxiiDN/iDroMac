/* memcpy and its like for the engine (see solo.c). Long ones are the C library's where that is. */
#include <arm_neon.h>
#include <string.h>

#include "solo.h"

static inline int home(void) {
    HvThread *t = hv_tp()[HV_TP_SLOT];
    return !t || !t->here;
}
#define LONG 512
typedef struct __attribute__((packed, may_alias)) { uint64_t v; } U8;
typedef struct __attribute__((packed, may_alias)) { uint32_t v; } U4;
typedef struct __attribute__((packed, may_alias)) { uint16_t v; } U2;

/* Up to 64 bytes: all of them read before any is written. */
static inline void copy64(uint8_t *d, const uint8_t *s, size_t n) {
    if (n >= 16) {
        uint8x16_t a = vld1q_u8(s), z = vld1q_u8(s + n - 16);
        if (n > 32) {
            uint8x16_t b = vld1q_u8(s + 16), y = vld1q_u8(s + n - 32);
            vst1q_u8(d + 16, b), vst1q_u8(d + n - 32, y);
        }
        vst1q_u8(d, a), vst1q_u8(d + n - 16, z);
    } else if (n >= 8) {
        uint64_t a = ((const U8 *)s)->v, z = ((const U8 *)(s + n - 8))->v;
        ((U8 *)d)->v = a, ((U8 *)(d + n - 8))->v = z;
    } else if (n >= 4) {
        uint32_t a = ((const U4 *)s)->v, z = ((const U4 *)(s + n - 4))->v;
        ((U4 *)d)->v = a, ((U4 *)(d + n - 4))->v = z;
    } else if (n) {
        uint8_t a = s[0], b = s[n / 2], z = s[n - 1];
        d[0] = a, d[n / 2] = b, d[n - 1] = z;
    }
}
void *hv_solo_memmove(void *to, const void *from, size_t n) {
    uint8_t *d = to;
    const uint8_t *s = from;
    if (n <= 64) {
        copy64(d, s, n);
        return to;
    }
    if (n >= LONG && home()) return memmove(to, from, n);
    if ((uintptr_t)d - (uintptr_t)s >= n) { /* forwards; the end is read first */
        uint8x16x4_t end = vld1q_u8_x4(s + n - 64);
        uint8_t *last = d + n - 64;
        for (; n > 64; n -= 64, d += 64, s += 64) vst1q_u8_x4(d, vld1q_u8_x4(s));
        vst1q_u8_x4(last, end);
    } else {
        uint8x16x4_t start = vld1q_u8_x4(s);
        for (; n > 64; n -= 64) vst1q_u8_x4(d + n - 64, vld1q_u8_x4(s + n - 64));
        vst1q_u8_x4(d, start);
    }
    return to;
}
void *hv_solo_memcpy(void *to, const void *from, size_t n) { return hv_solo_memmove(to, from, n); }
void *hv_solo_memset(void *to, int c, size_t n) {
    uint8_t *d = to;
    if (n >= LONG && home()) return memset(to, c, n);
    uint8x16_t v = vdupq_n_u8((uint8_t)c);
    if (n < 16) {
        for (size_t i = 0; i < n; i++) d[i] = (uint8_t)c;
        return to;
    }
    uint8_t *last = d + n - 16;
    const uint8x16x4_t v4 = {{v, v, v, v}};
    for (; n > 64; n -= 64, d += 64) vst1q_u8_x4(d, v4);
    for (; n > 16; n -= 16, d += 16) vst1q_u8(d, v);
    vst1q_u8(last, v);
    return to;
}
int hv_solo_memcmp(const void *a, const void *b, size_t n) {
    const uint8_t *p = a, *q = b;
    size_t i = 0;
    for (; i + 8 <= n && ((const U8 *)(p + i))->v == ((const U8 *)(q + i))->v; i += 8) {}
    for (; i < n; i++)
        if (p[i] != q[i]) return p[i] - q[i];
    return 0;
}
