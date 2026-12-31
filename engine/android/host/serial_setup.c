/* The app's setup for a Mac whose Data volume it cannot write itself (macOS encrypts it with a key only macOS makes):
   macOS's own launchd has a single-user mode ("-s" on the kernel's command line) in which a root shell reads the
   console, and the console is the UART ("serial=3"). This types a script into that shell and reads what it says.

   Every line sent is answered with how much has come, so that nothing depends on how fast the Mac is, and a line that
   got lost is sent again. Only what the shell has built in is used. The script says how it goes with lines
   "$T step ..." and, last, "$T result ..." ($T is set for it: TAG).

   The script holds a password: from the first line of it on, nothing of the UART goes to the log but those lines. */
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include "machine.h"
#include "pl011.h"
#include "serial_setup.h"
#include "vm.h"

#define TAG "IMP6-42 " /* the shell makes it of $((40+2)): what was typed, and is echoed, never has it */
#define CHUNK 160 /* of the script a line; the console's line editor takes at most 1024 */

static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t said = PTHREAD_COND_INITIALIZER;
static char status[200];   /* under mu, with all below */
static int banner, up, reading, quiet, over;
static long got = -1;
static char line[256];
static int line_len;

static char *text; /* the script, as printf %b reads it: one line of plain ASCII */
static size_t text_len;

static void (*log_to)(void *, uint8_t);
static void *log_opaque;

static void say(const char *s) {
    for (; *s; s++) log_to(log_opaque, (uint8_t)*s);
}

/* A whole line from the Mac. */
static void on_line(void) {
    /* launchd's "Entering single-user mode." or its banner: another process's words may break one of them. */
    if (strstr(line, "single-user mode") || strstr(line, "Single-user boot")) banner = 1;
    const char *p = strstr(line, TAG); /* after a prompt, or another process's words */
    if (!p) return;
    p += strlen(TAG);
    if (!strncmp(p, "up", 2)) up = 1;
    else if (!strncmp(p, "ready", 5)) reading = 1;
    else if (!strncmp(p, "got ", 4) && p[4] >= '0' && p[4] <= '9') got = atol(p + 4);
    else if (!strncmp(p, "step ", 5) || !strncmp(p, "result ", 7)) {
        if (over) return;
        snprintf(status, sizeof status, "%s", p);
        over = !strncmp(p, "result ", 7);
        if (quiet) say("iDroMac setup: "), say(status), say("\n");
    } else return;
    pthread_cond_broadcast(&said);
}

/* A CPU's thread, with the device lock held. */
static void on_output(void *opaque, uint8_t c) {
    (void)opaque;
    pthread_mutex_lock(&mu);
    int hush = quiet;
    if (c == '\n' || c == '\r') {
        line[line_len] = 0;
        if (line_len) on_line();
        line_len = 0;
    } else if (line_len < (int)sizeof line - 1) line[line_len++] = (char)c;
    pthread_mutex_unlock(&mu);
    if (!hush) log_to(log_opaque, c);
}

static void type(const char *s) {
    HvMachine *m = hv_vm_machine();
    for (; *s; s++)
        for (;;) {
            pthread_mutex_lock(&m->dev_mu);
            int ok = hv_pl011_receive(hv_vm_board()->uart, (uint8_t)*s);
            pthread_mutex_unlock(&m->dev_mu);
            if (ok) break;
            usleep(2000);
        }
}

/* Waits, mu held, until *flag is not `was` or the seconds are over; whether it changed. */
static int await(const int *flag, int seconds) {
    struct timespec t;
    clock_gettime(CLOCK_REALTIME, &t);
    t.tv_sec += seconds;
    while (!*flag)
        if (pthread_cond_timedwait(&said, &mu, &t) != 0) break;
    return *flag;
}

static void set_status(const char *s) {
    snprintf(status, sizeof status, "%s", s);
    fprintf(stderr, "hayate: setup: %s\n", s);
}

static void *setup_thread(void *unused) {
    (void)unused;
    pthread_setname_np(pthread_self(), "hengevm.setup");
    pthread_mutex_lock(&mu);
    set_status("boot");
    while (!await(&banner, 60)) {}
    while (!up) {
        pthread_mutex_unlock(&mu);
        type("\rT=IMP6-$((40+2)); echo \"$T up\"\r");
        pthread_mutex_lock(&mu);
        await(&up, 5);
    }
    set_status("send");
    /* "OFFSET LENGTH TEXT" a line; an empty line asks how much is there. */
    while (!reading) {
        pthread_mutex_unlock(&mu);
        type("stty -echo 2>/dev/null; A=; echo \"$T ready\"; while IFS= read -r L; do [ \"$L\" = IMP6-END ] && break; "
             "O=${L%% *}; R=${L#* }; N=${R%% *}; D=${R#* }; [ \"$O\" = ${#A} ] && [ \"$N\" = ${#D} ] && A=$A$D; "
             "echo \"$T got ${#A}\"; done; eval \"$(printf %b \"$A\")\"\r");
        pthread_mutex_lock(&mu);
        await(&reading, 15);
    }
    quiet = 1;
    size_t at = 0;
    while (at < text_len) {
        size_t n = text_len - at < CHUNK ? text_len - at : CHUNK;
        /* Neither at a chunk's start nor at its end a blank: the shell's fields end there. */
        while (n > 1 && at + n < text_len && (text[at + n] == ' ' || text[at + n - 1] == ' ')) n--;
        char out[CHUNK + 40];
        snprintf(out, sizeof out, "%zu %zu %.*s\r", at, n, (int)n, text + at);
        got = -1;
        pthread_mutex_unlock(&mu);
        type(out);
        pthread_mutex_lock(&mu);
        struct timespec t;
        clock_gettime(CLOCK_REALTIME, &t);
        t.tv_sec += 10;
        while (got < 0)
            if (pthread_cond_timedwait(&said, &mu, &t) != 0) break;
        if (got >= 0 && (size_t)got <= text_len) at = (size_t)got; /* else the same again */
    }
    set_status("run");
    pthread_mutex_unlock(&mu);
    type("IMP6-END\r");
    memset(text, 0, text_len);
    return NULL;
}

/* The script as one line for printf %b: 0 when it has no room. */
static int encode(FILE *f) {
    size_t cap = 1 << 18;
    text = malloc(cap);
    if (!text) return 0;
    int c;
    while ((c = fgetc(f)) != EOF) {
        if (text_len + 8 > cap) return 0;
        if (c == '\n') text_len += (size_t)sprintf(text + text_len, "\\n");
        else if (c < ' ' || c > '~' || c == '\\') text_len += (size_t)sprintf(text + text_len, "\\0%03o", (unsigned)c);
        else text[text_len++] = (char)c;
    }
    text[text_len] = 0;
    return text_len > 0;
}

int hv_serial_setup_start(const char *script_path) {
    HvVmapple *b = hv_vm_board();
    FILE *f = b && b->uart && !text ? fopen(script_path, "r") : NULL;
    if (!f) return -1;
    int ok = encode(f);
    fclose(f);
    pthread_t t;
    if (!ok) return -1;
    log_to = b->uart->output;
    log_opaque = b->uart->output_opaque;
    b->uart->output = on_output;
    if (pthread_create(&t, NULL, setup_thread, NULL) != 0) {
        b->uart->output = log_to;
        return -1;
    }
    pthread_detach(t);
    return 0;
}

void hv_serial_setup_status(char *out, size_t n) {
    pthread_mutex_lock(&mu);
    snprintf(out, n, "%s", status);
    pthread_mutex_unlock(&mu);
}
