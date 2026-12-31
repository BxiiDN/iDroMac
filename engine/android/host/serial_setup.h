/* A script for macOS's single-user shell, typed in over the UART (serial_setup.c). */
#ifndef HENGE_ANDROID_SERIAL_SETUP_H
#define HENGE_ANDROID_SERIAL_SETUP_H

/* Once the machine is made, before it runs, with "serial=3 -s" on the kernel's command line. The script is read at
   once. 0, or -1 with nothing started. */
int hv_serial_setup_start(const char *script_path);

/* How far it is: "" not asked for, "boot" until the shell answers, "send", "run", then what the script last said
   ("step ...", "result ..."). Copied to `out`. */
void hv_serial_setup_status(char *out, size_t n);

#endif
