/* Two fingers on the phone's screen, as the scrolling of a Mac's trackpad (devices/xhci.c: hv_xhci_scroll): what is under them
   follows dot by dot, and glides on when they leave.

   The screen says where the fingers are when it likes, and the app hears of it later still, a few at a time. Passed on as they
   come, two of these movements fall into one picture of the Mac and none into the next: a page that jerks although every number
   is right. So a thread asks at an even pace, two times for every picture of the Mac's 60 a second, where the fingers were a
   moment ago (LATE), between the two places known around that time, or, where the later one is not here yet, a little beyond the
   last (AHEAD) at the speed they had. */

#include "fingers.h"
#include "clocks.h"
#include <math.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <sys/resource.h>
#include <time.h>

#define TICK 8333333LL   /* ns */
#define LATE 8000000LL   /* how long ago: by then the place is known */
#define AHEAD 8000000LL
#define FADE 325e6       /* a glide's speed falls to 1/e in this time, as macOS's own do */
#define SLOWEST 0.02e-6  /* and ends at this one: points a ns */
#define LOOK_BACK 90000000LL /* the fingers' speed is that of their last 90 ms */
#define RESTED 50000000LL    /* and none after they rested this long */
#define PLACES 64

enum { IDLE, TOUCHING, SCROLLING, LEAVING, GLIDING };

static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t go = PTHREAD_COND_INITIALIZER;
static struct {
    HvXhci *(*usb)(void);
    int started, state, began, glide;
    int axes;                                /* 1 x, 2 y: a movement mostly along one is taken as along it */
    float slop, far_x, far_y;
    struct { int64_t t; double x, y; } at[PLACES]; /* where they were, from where they began to move */
    unsigned n;
    double x, y;                             /* as far as the Mac knows: whole points */
    int64_t up;
    double vx, vy;                           /* points a ns, when they left */
} f;

#define FRAME (1e9 / 60)

static int tell(int dx, int dy, double vx, double vy, int phase) {
    HvXhci *x = f.usb ? f.usb() : NULL;
    return x && hv_xhci_scroll(x, -dx, -dy, (float)(-vx * FRAME), (float)(-vy * FRAME), phase); /* a wheel's signs */
}

/* Where the fingers were at t. */
static void place(int64_t t, double *x, double *y) {
    unsigned i = f.n, first = f.n > PLACES ? f.n - PLACES : 0;
    while (i > first && f.at[(i - 1) % PLACES].t > t) i--;
    if (i == f.n) { /* no later one is known */
        __typeof__(f.at[0]) *z = &f.at[(i - 1) % PLACES];
        *x = z->x, *y = z->y;
        if (f.state != SCROLLING) return;
        for (i--; i > first && z->t - f.at[i % PLACES].t < AHEAD;) i--;
        __typeof__(f.at[0]) *a = &f.at[i % PLACES];
        if (z->t - a->t < AHEAD / 2) return;
        double k = (double)(t - z->t < AHEAD ? t - z->t : AHEAD) / (double)(z->t - a->t);
        *x += (z->x - a->x) * k, *y += (z->y - a->y) * k;
    }
    else if (i == first) *x = f.at[i % PLACES].x, *y = f.at[i % PLACES].y;
    else {
        __typeof__(f.at[0]) *a = &f.at[(i - 1) % PLACES], *b = &f.at[i % PLACES];
        double k = (double)(t - a->t) / (double)(b->t - a->t);
        *x = a->x + (b->x - a->x) * k, *y = a->y + (b->y - a->y) * k;
    }
}

/* On to there, in whole points (macOS rounds up a part of one). */
static void on_to(double x, double y, double vx, double vy, int first, int then) {
    int dx = (int)(x - f.x), dy = (int)(y - f.y);
    if (!dx && !dy) return;
    tell(dx, dy, vx, vy, f.began ? then : first);
    f.began = 1, f.x += dx, f.y += dy;
}

/* How fast they were when they left. */
static void speed(void) {
    unsigned first = f.n > PLACES ? f.n - PLACES : 0, i = f.n - 1;
    __typeof__(f.at[0]) *z = &f.at[i % PLACES];
    f.vx = f.vy = 0;
    if (!f.glide || f.up - z->t > RESTED) return;
    while (i > first && f.up - f.at[i % PLACES].t < LOOK_BACK) i--;
    __typeof__(f.at[0]) *a = &f.at[i % PLACES];
    if (z->t - a->t < 8000000) return;
    f.vx = (z->x - a->x) / (double)(z->t - a->t), f.vy = (z->y - a->y) / (double)(z->t - a->t);
    if (hypot(f.vx, f.vy) < 0.1e-6) f.vx = f.vy = 0;
}

static void tick(int64_t now) {
    int64_t t = now - LATE;
    double x, y, wx, wy;
    hv_clocks_touch();
    if (f.state == SCROLLING || (f.state == LEAVING && t < f.up)) {
        place(t - 2 * TICK, &wx, &wy);
        place(t, &x, &y);
        on_to(x, y, (x - wx) / (2 * TICK), (y - wy) / (2 * TICK), HV_SCROLL_BEGAN, HV_SCROLL_CHANGED);
        return;
    }
    if (f.state == LEAVING) {
        place(f.up, &x, &y);
        on_to(x, y, f.vx, f.vy, HV_SCROLL_BEGAN, HV_SCROLL_CHANGED);
        if (f.began) tell(0, 0, 0, 0, HV_SCROLL_ENDED);
        f.state = f.began && (f.vx || f.vy) ? GLIDING : IDLE;
        f.began = 0;
        f.at[0].x = f.x, f.at[0].y = f.y; /* from here */
        if (f.state == IDLE) return;
    }
    double e = exp(-(double)(t - f.up) / FADE);
    on_to(f.at[0].x + f.vx * FADE * (1 - e), f.at[0].y + f.vy * FADE * (1 - e), f.vx * e, f.vy * e, HV_SCROLL_GLIDE, HV_SCROLL_GLIDES);
    if (hypot(f.vx, f.vy) * e < SLOWEST) {
        if (f.began) tell(0, 0, 0, 0, HV_SCROLL_GLIDE_ENDED);
        f.state = IDLE;
    }
}

static void *run(void *arg) {
    (void)arg;
    setpriority(PRIO_PROCESS, 0, -8);
    pthread_mutex_lock(&mu);
    for (;;) {
        while (f.state < SCROLLING) pthread_cond_wait(&go, &mu);
        struct timespec ts;
        clock_gettime(CLOCK_MONOTONIC, &ts);
        int64_t next = ts.tv_sec * 1000000000LL + ts.tv_nsec;
        while (f.state >= SCROLLING) {
            tick(next);
            next += TICK;
            ts.tv_sec = next / 1000000000, ts.tv_nsec = next % 1000000000;
            pthread_mutex_unlock(&mu);
            clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, NULL);
            pthread_mutex_lock(&mu);
        }
    }
    return NULL;
}

static int stop(void) {
    int glided = f.state == GLIDING || (f.state == LEAVING && (f.vx || f.vy));
    if (f.state == TOUCHING) tell(0, 0, 0, 0, HV_SCROLL_CANCELLED);
    if (f.state == SCROLLING || f.state == LEAVING) {
        double x, y;
        place(f.at[(f.n - 1) % PLACES].t, &x, &y);
        on_to(x, y, 0, 0, HV_SCROLL_BEGAN, HV_SCROLL_CHANGED);
        if (f.began) tell(0, 0, 0, 0, HV_SCROLL_ENDED);
    }
    if (f.state == GLIDING && f.began) tell(0, 0, 0, 0, HV_SCROLL_GLIDE_ENDED);
    /* Safari, which glides by itself, takes that for the end in its own time: only fingers put down again stop it. */
    if (glided) tell(0, 0, 0, 0, HV_SCROLL_MAY_BEGIN), tell(0, 0, 0, 0, HV_SCROLL_CANCELLED);
    f.state = IDLE;
    return glided;
}

int hv_fingers_down(HvXhci *(*usb)(void), float slop) {
    pthread_mutex_lock(&mu);
    stop();
    f.usb = usb;
    int r = tell(0, 0, 0, 0, HV_SCROLL_MAY_BEGIN);
    if (r) {
        f.state = TOUCHING, f.slop = slop, f.far_x = f.far_y = 0;
        pthread_t th;
        if (!f.started && !pthread_create(&th, NULL, run, NULL)) f.started = 1, pthread_detach(th);
    }
    pthread_mutex_unlock(&mu);
    return r;
}

void hv_fingers_move(float dx, float dy, int64_t t) {
    pthread_mutex_lock(&mu);
    if (f.state == TOUCHING) {
        f.far_x += dx, f.far_y += dy;
        if (hypotf(f.far_x, f.far_y) >= f.slop) {
            float ax = fabsf(f.far_x), ay = fabsf(f.far_y);
            f.axes = ay > 2 * ax ? 2 : ax > 2 * ay ? 1 : 3;
            f.state = SCROLLING, f.began = 0, f.x = f.y = 0;
            f.n = 1, f.at[0].t = t, f.at[0].x = f.at[0].y = 0;
            pthread_cond_signal(&go);
        }
    } else if (f.state == SCROLLING) {
        __typeof__(f.at[0]) *z = &f.at[(f.n - 1) % PLACES];
        double x = z->x + (f.axes & 1 ? dx : 0), y = z->y + (f.axes & 2 ? dy : 0);
        if (t > z->t) z = &f.at[f.n++ % PLACES], z->t = t;
        z->x = x, z->y = y;
    }
    pthread_mutex_unlock(&mu);
}

void hv_fingers_up(int64_t t, int glide) {
    pthread_mutex_lock(&mu);
    if (f.state == SCROLLING) {
        __typeof__(f.at[0]) *z = &f.at[(f.n - 1) % PLACES];
        f.state = LEAVING, f.up = t > z->t ? t : z->t, f.glide = glide;
        speed();
    } else if (f.state == TOUCHING) stop();
    pthread_mutex_unlock(&mu);
}

int hv_fingers_stop(void) {
    pthread_mutex_lock(&mu);
    int r = stop();
    pthread_mutex_unlock(&mu);
    return r;
}
