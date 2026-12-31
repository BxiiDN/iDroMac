<p align="center"><img src="docs/images/idromac-icon.svg" width="128" alt="iDroMac icon"></p>

<h1 align="center">iDroMac</h1>
<p align="center">by BxiiDN</p>
<p align="center">English · <a href="README.id.md">Bahasa Indonesia</a></p>

iDroMac runs Apple silicon macOS on Android phones and tablets. The app installs macOS itself, straight from Apple's servers.

![The iDroMac launcher](docs/images/launcher.png)

> **Experimental.** Version 1.1.0 has passed automated tests on a computer but has not been tried on a real device yet. With the previous version (iMacPad6), macOS 13 reached the desktop on a Xiaomi Pad 6, slowly.

**[Download the APK](https://github.com/BxiiDN/iDroMac/releases/latest)**

## Features

- **A launcher with character.** Every Mac is a monitor with a face: asleep when off, awake when running, and paused when suspended, over the last picture on its screen. Each macOS version has its own colours and scenery.
- **A dock** whose icons grow under your finger.
- **Eight themes:** Dark, Light, Black (for OLED screens), Ocean, Forest, Dusk, Paper and Blossom. Or follow Android's dark mode.
- **Device Check.** Looks at the processor, memory, storage and GPU, then rates every macOS version from 12 to 27: Good, Limited, To do or No.
- **Recommended settings** for the macOS version you choose: memory, CPU cores, disk size, resolution, engine and driver.
- **macOS setup in the app.** Language, region and account are answered before the Mac starts.
- **Suspend and resume**, larger disks, Wi-Fi and Apple Account menus, typing copied text.
- **Touch** that is direct, native or like a trackpad, with two-finger scrolling.
- **GPU drivers:** download or import Turnip in the app.
- **Seven languages:** English (the default), Indonesian, Japanese, Simplified Chinese, Thai, Hong Kong Chinese and Filipino. Change it in Settings. Native speakers have not checked the translations yet, so corrections are welcome.

![A suspended Mac, macOS 27, the Blossom theme and a running Mac](docs/images/launcher-lain.png)

![Settings in six themes](docs/images/tema.png)

<sub>Pictures from the interface tests on a computer, with example Macs.</sub>

## Requirements

| | |
|---|---|
| Android | 13 or later, 64-bit |
| CPU | ARMv8.2 with FP16 and dot product (roughly Snapdragon 845 or later) |
| GPU | Vulkan 1.2. On an Adreno with an older driver, install Turnip in the app. No Mac has been seen running on Mali, Xclipse or PowerVR yet. |
| Memory | 8 GB or more |
| Storage | About 33 to 53 GB free while installing, depending on the macOS version |

Device Check's ratings come from measurements on two devices, a Galaxy Z Fold7 and a Xiaomi Pad 6. For other devices they are estimates.

## Updating from iMacPad6

1. **Shut down** every Mac from the Apple menu > Shut Down. A Mac that is only suspended may not resume after the update.
2. Install the iDroMac APK over iMacPad6. **Do not uninstall iMacPad6**: that deletes every Mac in it.

Installed Macs stay, because the app ID (`app.imacpad6.pipa`) and the signing key are the same.

## In this repository

| Folder | Contents |
|---|---|
| `android/` | The app (Java, no Gradle) |
| `crates/` | The GPU part (Rust) |
| `shaders/` | The Metal to Vulkan shader translator (Rust) |
| `engine/` | The engine that runs macOS (C) |

To build it, run `./build-all.sh`; see [docs/BUILDING.md](docs/BUILDING.md).

## Licence and credits

GPL-3.0-or-later ([LICENSE](LICENSE)). iDroMac is a modified version of [Hiramasa](https://github.com/ushiushim0/Hiramasa) by ushiushim0, changed by BxiiDN since 26 December 2026. Its engine comes from [Henge](https://github.com/Leviidev/Henge) by Leviidev, and its shader translator from [metal2vulkan](https://github.com/steelbrain/metal2vulkan) by steelbrain. Larger disks and the display refresh signal were inspired by [iDream](https://github.com/JacobSalih/iDream). The full list is in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

iDroMac is not affiliated with or endorsed by Apple. macOS and the boot ROM belong to Apple and are not included; the app downloads them directly from Apple. The macOS licence allows virtualization only on Apple-branded hardware, and following it is your responsibility.
