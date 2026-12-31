# iDroMac's engine

The C engine that runs macOS inside iDroMac: the ARM64 JIT and direct execution, the `vmapple` machine's devices, and the stack
that installs macOS. `build-all.sh` in the repository's root builds it into `libhayate.so`.

| Folder | What is in it |
|---|---|
| `core/` | The CPU: JIT, memory, exceptions |
| `devices/` | The machine: interrupts, disks, USB, serial port, GPU front end |
| `host/`, `resume/` | Starting, stopping, suspending |
| `android/` | Android's side: host layer, JNI (`app/jni`), Makefile |
| `third_party/`, `android/third_party/` | Libraries, each with its own licence |
| `tests/` | Tests, see below |

Tests run on an ARM64 Linux host or device; targets and flags are at the top of `android/Makefile`.

## Origin and licence

GPL-2.0-or-later ([LICENSE](LICENSE), [docs/licensing.md](docs/licensing.md)); inside iDroMac it is distributed under the GPL,
version 3. The engine is a modified version: most of it is [Henge](https://github.com/Leviidev/Henge) by Leviidev, taken on
9 November 2026 (commit `17e9ed9`) and changed for Android as
[hamachi-engine](https://github.com/ushiushim0/hamachi-engine) by ushiushim0 (commit `9f87154`). BxiiDN has changed it for iDroMac
since 26 December 2026: handing memory back to Android and moving cold memory to compressed swap, macOS's setup over the serial
port, translator fixes, and refresh signals for the display. Henge's own README is [docs/README-upstream-henge.md](docs/README-upstream-henge.md). Its iOS app
is left out. Please report problems with iDroMac to [iDroMac](https://github.com/BxiiDN/iDroMac/issues), not to those projects.
