#ifndef HENGE_ANDROID_CLOCKS_H
#define HENGE_ANDROID_CLOCKS_H

void hv_clocks_start(void);    /* once, with the guest's CPUs */
void hv_clocks_touch(void);    /* the user did something: what follows is waited for */
void hv_clocks_set(int mode);  /* HV_CLOCKS, see clocks.c */

#endif
