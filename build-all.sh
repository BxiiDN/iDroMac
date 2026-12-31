#!/usr/bin/env bash
# The whole of iDroMac.apk on Linux, from this repository alone: the GPU part (Rust: crates/ with shaders/), the engine
# (C: engine/), then the app (Java: android/). The network is used only for the Rust crates in Cargo.lock.
# Needs ANDROID_HOME (build-tools 36.0.0, platform 36), ANDROID_NDK_HOME (r28c), Rust 1.98 or later with the
# aarch64-linux-android target, JDK 17+, cmake, ninja, make, python3 and zip.
set -euo pipefail
cd "$(dirname "$0")"
bin=$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin
target=${CARGO_TARGET_DIR:-$PWD/target}

CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$bin/aarch64-linux-android30-clang \
  cargo rustc --locked --release --target aarch64-linux-android -p hayate-pvg --crate-type staticlib

make -C engine -f android/Makefile NDK="$ANDROID_NDK_HOME" CMAKE="$(command -v cmake)" B="$PWD/build/engine" PIC=1 PVG_VK=1 \
  PVG_VK_LIB="$target/aarch64-linux-android/release/libpvg_vk.a" -j"$(nproc)" hayate-lib

HAYATE_LIB=$PWD/build/engine/libhayate.so android/build-apk.sh
