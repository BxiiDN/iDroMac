/* Two fingers' scrolling (android/host/fingers.c) without a Mac: touches that come late and a few at a time have to leave as even
   steps, their sum has to be the fingers' way, and the glide after them has to go on at their speed. */
#include "../android/host/fingers.c"
#include <stdlib.h>
#include <unistd.h>

static struct { int dx, dy, phase; float vy; } got[4000];
static int n, driver = 1;
void hv_clocks_touch(void) {}
int hv_xhci_scroll(HvXhci *x, int dx, int dy, float vx, float vy, int phase) {
    (void)x, (void)vx;
    if (driver && n < 4000) got[n].dx = dx, got[n].dy = dy, got[n].vy = vy, got[n++].phase = phase;
    return driver;
}
static HvXhci *usb(void) { return (HvXhci *)&n; }
static int64_t now(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000000000LL + t.tv_nsec;
}

/* v points a ms downwards for ms, a touch every 4 ms, told as an app's busy thread does: one to four at a time. */
static void drag(double v, int ms, int glide) {
    int64_t from = now(), t = from, last = from;
    hv_fingers_down(usb, 0);
    while (t - from < ms * 1000000LL) {
        usleep(3000 + rand() % 9000);
        int64_t upto = now() - 1000000;
        for (; t + 4000000 <= upto && t - from < ms * 1000000LL; last = t) t += 4000000, hv_fingers_move(0.1f, (float)(v * (double)(t - last) / 1e6), t);
    }
    hv_fingers_up(t, glide);
}

int main(void) {
    int bad = 0;
    for (int k = 0; k < 4; k++) {
        double v = (double[]){0.4, 1, 2.4, 6}[k];
        int glide = k & 1, sum = 0, after = 0, steps = 0, uneven = 0, order = 1, was = 0;
        n = 0;
        drag(v, 400, glide);
        usleep(glide ? 1950000 : 40000);
        for (int i = 0; i < n; i++) {
            int p = got[i].phase;
            if (p == HV_SCROLL_BEGAN || p == HV_SCROLL_CHANGED) {
                sum -= got[i].dy;
                /* All but the first two and the last: a step is what the fingers do in a 120th of a second, to a point. */
                if (p == HV_SCROLL_CHANGED && i > 2 && i + 1 < n && got[i + 1].phase == HV_SCROLL_CHANGED && v > 0.5) steps++, uneven += fabs(-got[i].dy - v * 8.3333) > 1.01;
            } else after -= got[i].dy;
            order &= p == HV_SCROLL_MAY_BEGIN ? i == 0 : p == HV_SCROLL_BEGAN ? was == HV_SCROLL_MAY_BEGIN : p == HV_SCROLL_CHANGED || p == HV_SCROLL_ENDED ? was == HV_SCROLL_BEGAN || was == HV_SCROLL_CHANGED
                   : p == HV_SCROLL_GLIDE ? was == HV_SCROLL_ENDED : p == HV_SCROLL_GLIDES || p == HV_SCROLL_GLIDE_ENDED ? was == HV_SCROLL_GLIDE || was == HV_SCROLL_GLIDES : 0;
            if (got[i].dx) order = 0; /* along one axis */
            was = p;
        }
        int way = (int)(v * 400 - v * 4), want = glide ? (int)(v * FADE / 1e6) : 0;
        int ok = abs(sum - way) <= (int)(v * 4) + 2 && abs(after - want) <= want / 8 + 2 && uneven <= steps / 20 && order && was == (glide ? HV_SCROLL_GLIDE_ENDED : HV_SCROLL_ENDED);
        printf("%.1f points a ms: way %d (fingers about %d), glide %d of %d, %d of %d steps uneven, order %s: %s\n", v, sum, way, after, want, uneven, steps, order ? "ok" : "WRONG", ok ? "ok" : "WRONG");
        bad += !ok;
    }
    n = 0;
    drag(3, 200, 1);
    usleep(100000);
    int glided = hv_fingers_stop(), at = n;
    usleep(100000);
    int ok = glided && n == at && n > 3 && got[n - 3].phase == HV_SCROLL_GLIDE_ENDED && got[n - 2].phase == HV_SCROLL_MAY_BEGIN && got[n - 1].phase == HV_SCROLL_CANCELLED && !hv_fingers_stop();
    printf("a tap stops the glide: %s\n", ok ? "ok" : "WRONG");
    driver = 0;
    int none = !hv_fingers_down(usb, 0);
    printf("no driver: %s\n", none ? "ok" : "WRONG");
    return bad || !ok || !none;
}
