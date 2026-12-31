# Building iDroMac

[Bahasa Indonesia](BUILDING.id.md)

All of the source is in this repository. The network is used only for the Rust crates listed in `Cargo.lock`.

## What you need

Linux x86-64 with:

- Android SDK: `platforms;android-36` and `build-tools;36.0.0` (`ANDROID_HOME`)
- Android NDK r28c (`ANDROID_NDK_HOME`)
- Rust 1.98 or later with the `aarch64-linux-android` target
- JDK 17 or later, cmake, ninja, make, python3, zip

## Build

```sh
git clone https://github.com/BxiiDN/iDroMac.git
cd iDroMac
./build-all.sh
```

The result is `build/android-apk/iDroMac.apk`.

| Part | Source | Result |
|---|---|---|
| GPU: Metal commands to Vulkan (Rust) | `crates/`, `shaders/` | `target/aarch64-linux-android/release/libpvg_vk.a` |
| Engine: CPU, devices, installing macOS (C) | `engine/` | `build/engine/libhayate.so` |
| App (Java, no Gradle) | `android/` | `build/android-apk/iDroMac.apk` |

If only the app has changed, run `android/build-apk.sh`.

## Signing key

The first build makes a new key in `../imacpad6-keys`. **Keep it, and never upload it.** Android updates an installed app only
with the same key. An APK signed with another key has to be installed from scratch, which deletes every Mac in the old app.

GitHub Actions (`.github/workflows/build.yml`) runs when a `v*` tag is made, or by hand. Set the secrets `KEYSTORE_BASE64` and
`KEYSTORE_PASS` to sign its APK with your key.

## Debug builds

`HAYATE_DEBUG=1 android/build-apk.sh` makes an APK that can be debugged and driven over adb; `HomeActivity.debugOpen` has
examples. Do not share that APK.

## Languages

English is in `android/res/values/strings.xml`. A new language needs its own `values-…/strings.xml` with every string, a line in
`android/res/xml/languages.xml`, and its tag and name in `Lang.java`.

## After changing a library

Run `python3 tools/notices.py` to write the app's licence list again, then bring `THIRD_PARTY_NOTICES.md` up to date.
