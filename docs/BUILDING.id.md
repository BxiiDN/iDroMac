# Membangun iDroMac

[English](BUILDING.md)

Semua sumbernya ada di repo ini. Internet hanya dipakai untuk mengambil crate Rust yang tercatat di `Cargo.lock`.

## Yang dibutuhkan

Linux x86-64 dengan:

- Android SDK: `platforms;android-36` dan `build-tools;36.0.0` (`ANDROID_HOME`)
- Android NDK r28c (`ANDROID_NDK_HOME`)
- Rust 1.98 ke atas dengan target `aarch64-linux-android`
- JDK 17 ke atas, cmake, ninja, make, python3, zip

## Membangun

```sh
git clone https://github.com/BxiiDN/iDroMac.git
cd iDroMac
./build-all.sh
```

Hasilnya `build/android-apk/iDroMac.apk`.

| Bagian | Sumber | Hasil |
|---|---|---|
| GPU: perintah Metal ke Vulkan (Rust) | `crates/`, `shaders/` | `target/aarch64-linux-android/release/libpvg_vk.a` |
| Mesin: CPU, perangkat, pemasangan macOS (C) | `engine/` | `build/engine/libhayate.so` |
| Aplikasi (Java, tanpa Gradle) | `android/` | `build/android-apk/iDroMac.apk` |

Kalau hanya aplikasinya yang berubah, jalankan `android/build-apk.sh` saja.

## Kunci tanda tangan

Build pertama membuat kunci baru di `../imacpad6-keys`. **Simpan kunci itu dan jangan pernah mengunggahnya.** Android hanya mau
memperbarui aplikasi yang sudah terpasang kalau kuncinya sama. APK dengan kunci lain harus dipasang dari awal, dan semua Mac di
dalam aplikasi lama ikut terhapus.

GitHub Actions (`.github/workflows/build.yml`) berjalan saat tag `v*` dibuat atau dijalankan manual. Isi secret `KEYSTORE_BASE64` dan
`KEYSTORE_PASS` supaya APK-nya memakai kunci Anda.

## Versi debug

`HAYATE_DEBUG=1 android/build-apk.sh` membuat APK yang bisa di-debug dan dikendalikan lewat adb. Contohnya ada di
`HomeActivity.debugOpen`. Jangan bagikan APK ini.

## Setelah mengganti pustaka

Jalankan `python3 tools/notices.py` untuk memperbarui daftar lisensi di aplikasi, lalu sesuaikan `THIRD_PARTY_NOTICES.md`.
