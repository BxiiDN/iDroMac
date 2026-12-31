#ifndef HENGEVM_VIRTIO_BALLOON_H
#define HENGEVM_VIRTIO_BALLOON_H

#include <stdint.h>

#include "virtio.h"
#include "state_io.h"

/* virtio memory balloon (device type 5), which macOS drives with AppleVirtIOBalloon. The host asks for a
   number of pages; the guest's kernel takes that many from its own free memory (dropping caches if it must)
   and says which; their host pages go back to the OS. Guest RAM is real memory on the phone, outside Henge's
   footprint, so this is the one way to get it back from a running Mac when iOS runs short.
   Pages are 4 KB in the protocol, 16 KB on the host: a host page is given back once all four of its quarters are in the balloon.

   Apple's driver (27.2) mixes the two up. It holds num_pages against its count H of 4 KB pages handed over, and hands over, or takes
   back, the difference in pages of 16 KB; then it holds the same num_pages against the new H at once and "corrects" that. So here
   num_pages always says H, by the lists that came, and a request is H and a quarter of what is wanted more or less. */
typedef struct HvVirtioBalloon {
    HvVirtio vio;
    uint8_t *ram;
    uint64_t ram_pa, ram_size;
    int ram_fd;                  /* the file under guest RAM (holes are punched in it), or -1: madvise */
    uint32_t target;             /* 4 KB pages wanted, set from any thread; asked for under the device lock */
    uint32_t applied;            /* what num_pages says */
    uint32_t told;               /* the target last written about in the log */
    uint32_t each;               /* 4 KB pages that one page of a request moves: 4, or 1 from a driver that does not mix them up */
    uint32_t asked;              /* pages in the request that has not been answered, or 0 */
    uint64_t again;              /* when it may be asked anew, ns */
    /* Counters (16 KB host pages unless said otherwise) */
    uint64_t inflated_pfns, deflated_pfns, given_back, taken_back, partial, out_of_ram, failed;
    int told_pattern;
} HvVirtioBalloon;

/* ram_fd: the guest RAM's file, or -1 for anonymous memory. */
HvVirtioBalloon *hv_virtio_balloon_create(HvMachine *m, HvPcie *bus, uint8_t *ram, uint64_t ram_pa, uint64_t ram_size, int ram_fd);
/* Any thread: how many bytes the guest should hand over (0 = all back). */
void hv_virtio_balloon_set_target(HvVirtioBalloon *b, uint64_t bytes);
/* Bytes the guest has handed over, by the page numbers it sent. */
uint64_t hv_virtio_balloon_actual(const HvVirtioBalloon *b);
/* Device lock held (the machine tick): tells the guest about a new target. */
void hv_virtio_balloon_poll(HvVirtioBalloon *b);
/* Snapshot save/load (returns 0 on success, -1 on error). */
int hv_virtio_balloon_save(const HvVirtioBalloon *b, HvStateBuf *buf);
int hv_virtio_balloon_load(HvVirtioBalloon *b, HvStateReader *r, int dry_run);

#endif
