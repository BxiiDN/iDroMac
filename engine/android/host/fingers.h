#ifndef HENGE_ANDROID_FINGERS_H
#define HENGE_ANDROID_FINGERS_H

#include <stdint.h>
#include "../../devices/xhci.h"

/* Two fingers on the screen as those on a Mac's trackpad (fingers.c). Distances in macOS's points, down and right positive;
   times are the touches' own (CLOCK_MONOTONIC, ns). From one thread; usb() is asked for the controller at every report. */
int hv_fingers_down(HvXhci *(*usb)(void), float slop); /* 0: this macOS takes no such scrolling. Less than slop is no movement yet */
void hv_fingers_move(float dx, float dy, int64_t t);
void hv_fingers_up(int64_t t, int glide);
int hv_fingers_stop(void);                             /* a finger came down: what glides stands still. 1: something did glide */

#endif
