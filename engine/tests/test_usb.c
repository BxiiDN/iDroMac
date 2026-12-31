/* The libusb stand-in (host/libusb_shim.c) without a Mac: usbmuxd's event loop and libirecovery's run at the same time in two threads
   while macOS is installed. What usbmuxd sends has to reach the guest in the order of its numbers, and each program's callbacks have
   to come in its own thread only. The guest here answers at once and checks the numbers, as Apple's driver does. */
#include <libusb-1.0/libusb.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include "../host/usb_host.h"

/* ---- the guest ---- */
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t cv = PTHREAD_COND_INITIALIZER;
typedef struct Rsp { HvVusbMsg m; struct Rsp *next; } Rsp;
static Rsp *head, **tail = &head;
static uint32_t session = 1, expected, packets, disorder;
static int online = 1;

static void answer(uint8_t type, uint8_t ep, const void *data, uint32_t len) {
    Rsp *r = calloc(1, sizeof *r);
    r->m = (HvVusbMsg){.type = type, .ep = ep, .len = len, .data = len ? memcpy(malloc(len), data, len) : NULL};
    *tail = r, tail = &r->next;
    pthread_cond_broadcast(&cv);
}

int hv_vusb_online(HvVirtioUsb *d, uint32_t *s) {
    (void)d;
    pthread_mutex_lock(&mu);
    int on = online;
    *s = session;
    pthread_mutex_unlock(&mu);
    return on;
}

int hv_vusb_send(HvVirtioUsb *d, uint8_t type, uint8_t ep, const void *data, uint32_t len) {
    static const uint8_t dev[18] = {18, 1, 0, 2, 0, 0, 0, 64, 0xac, 5, 1, 0x19, 0, 0, 0, 0, 0, 1}, conf[9] = {9, 2, 9, 0, 0, 1, 0, 0x80, 0};
    const uint8_t *p = data;
    (void)d;
    pthread_mutex_lock(&mu);
    if (type == HV_VUSB_REQ_RESET) answer(HV_VUSB_RSP_RESET, 0, NULL, 0);
    else if (ep == 0) answer(HV_VUSB_RSP_DATA, 0, p[3] == 1 ? dev : conf, p[1] != 6 ? 0 : p[3] == 1 ? 18 : 9);
    else {
        uint32_t seq;
        memcpy(&seq, p, 4);
        if (seq != expected) disorder++;
        expected = seq + 1, packets++;
        answer(HV_VUSB_RSP_DATA, ep, NULL, 0);
    }
    pthread_mutex_unlock(&mu);
    (void)len;
    return 0;
}

int hv_vusb_send_in(HvVirtioUsb *d, uint8_t ep, uint32_t len) {
    static const uint8_t ack[28];
    (void)d, (void)len;
    pthread_mutex_lock(&mu);
    answer(HV_VUSB_RSP_DATA, ep, ack, sizeof ack);
    pthread_mutex_unlock(&mu);
    return 0;
}

int hv_vusb_recv(HvVirtioUsb *d, uint8_t ep, HvVusbMsg *m, int ms) {
    struct timespec until;
    int got = 0;
    (void)d;
    clock_gettime(CLOCK_REALTIME, &until);
    until.tv_nsec += (ms % 1000) * 1000000L, until.tv_sec += ms / 1000 + until.tv_nsec / 1000000000, until.tv_nsec %= 1000000000;
    pthread_mutex_lock(&mu);
    for (;;) {
        Rsp **p = &head;
        while (*p && ep != 0xff && (*p)->m.ep != ep) p = &(*p)->next;
        if (*p) {
            Rsp *r = *p;
            if (!(*p = r->next)) tail = p;
            *m = r->m, got = 1;
            free(r);
            break;
        }
        if (pthread_cond_timedwait(&cv, &mu, &until)) break;
    }
    pthread_mutex_unlock(&mu);
    return got;
}

void hv_vusb_flush(HvVirtioUsb *d) { (void)d; }

/* ---- the two programs ---- */
static pthread_t mux;
static libusb_device_handle *h;
static uint32_t seq, pending;
static int foreign, stop, arrived[2], left[2];

static void sent(struct libusb_transfer *t) {
    if (!pthread_equal(pthread_self(), mux)) foreign++;
    free(t->buffer);
    pending--;
    libusb_free_transfer(t);
}

/* usbmuxd's send_packet: a number first, then the copy, then the bus. */
static void send_packet(int len) {
    uint32_t n = seq++;
    unsigned char *b = malloc((size_t)len);
    memset(b, 0x5a, (size_t)len);
    memcpy(b, &n, 4);
    struct libusb_transfer *t = libusb_alloc_transfer(0);
    libusb_fill_bulk_transfer(t, h, 4, b, len, sent, NULL, 0);
    pending++;
    libusb_submit_transfer(t);
}

static void received(struct libusb_transfer *t) {
    if (!pthread_equal(pthread_self(), mux)) foreign++;
    if (t->status != LIBUSB_TRANSFER_COMPLETED || stop) return;
    send_packet(36);
    libusb_submit_transfer(t);
}

static int plug(libusb_context *ctx, libusb_device *d, libusb_hotplug_event e, void *user) {
    int who = user != NULL;
    (void)ctx;
    if (pthread_equal(pthread_self(), mux) != !who) foreign++;
    if (e == LIBUSB_HOTPLUG_EVENT_DEVICE_ARRIVED) arrived[who]++;
    else left[who]++;
    if (!who && e == LIBUSB_HOTPLUG_EVENT_DEVICE_ARRIVED && !h) libusb_open(d, &h);
    return 0;
}

static int both = LIBUSB_HOTPLUG_EVENT_DEVICE_ARRIVED | LIBUSB_HOTPLUG_EVENT_DEVICE_LEFT;

/* libirecovery's listener, which looks ten times a second; here all the time. */
static void *irecv(void *arg) {
    libusb_context *ctx = NULL;
    libusb_hotplug_callback_handle cb;
    libusb_init(&ctx);
    libusb_hotplug_register_callback(ctx, both, LIBUSB_HOTPLUG_ENUMERATE, 0x5ac, -1, -1, plug, &foreign, &cb);
    while (!__atomic_load_n(&stop, __ATOMIC_ACQUIRE)) {
        struct timeval now = {0, 0};
        libusb_handle_events_timeout(ctx, &now);
        usleep(20);
    }
    libusb_hotplug_deregister_callback(ctx, cb);
    libusb_exit(ctx);
    return arg;
}

static void loop(int ms, int data) {
    struct timespec t0, t;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    do {
        struct timeval now = {0, 1000};
        libusb_handle_events_timeout(NULL, &now);
        while (data && pending < 8) send_packet(16384);
        clock_gettime(CLOCK_MONOTONIC, &t);
    } while ((t.tv_sec - t0.tv_sec) * 1000 + (t.tv_nsec - t0.tv_nsec) / 1000000 < ms);
}

int main(int argc, char **argv) {
    pthread_t other;
    libusb_hotplug_callback_handle cb;
    int ms = argc > 1 ? atoi(argv[1]) : 3000;
    mux = pthread_self();
    hv_libusb_shim_attach((HvVirtioUsb *)&session);
    libusb_init(NULL);
    libusb_hotplug_register_callback(NULL, both, LIBUSB_HOTPLUG_ENUMERATE, 0x5ac, -1, -1, plug, NULL, &cb);
    pthread_create(&other, NULL, irecv, NULL);
    loop(100, 0);
    if (!h) return puts("no device"), 1;
    for (int i = 0; i < 3; i++) {
        struct libusb_transfer *t = libusb_alloc_transfer(0);
        libusb_fill_bulk_transfer(t, h, 0x85, malloc(16384), 16384, received, NULL, 0);
        libusb_submit_transfer(t);
    }
    loop(ms, 1);
    /* the guest goes off the bus and comes back twice: both programs hear of each, once */
    for (int i = 0; i < 2; i++) {
        pthread_mutex_lock(&mu);
        session++, online = 0;
        pthread_mutex_unlock(&mu);
        loop(100, 0);
        pthread_mutex_lock(&mu);
        online = 1;
        pthread_mutex_unlock(&mu);
        loop(100, 0);
    }
    __atomic_store_n(&stop, 1, __ATOMIC_RELEASE);
    pthread_join(other, NULL);
    int bad = disorder || foreign || packets < 1000 || arrived[0] != 3 || arrived[1] != 3 || left[0] != 2 || left[1] != 2;
    printf("usb: %u packets, %u out of order, %d callbacks in another program's thread, arrivals %d/%d, departures %d/%d: %s\n", packets, disorder, foreign,
           arrived[0], arrived[1], left[0], left[1], bad ? "BAD" : "ok");
    return bad;
}
