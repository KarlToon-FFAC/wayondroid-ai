#!/usr/bin/env bash
set -euo pipefail
# Build the existing standalone AAudio helper for our ARM64 development host.
: "${NDK_LLVM:?Set NDK_LLVM to the NDK toolchains/llvm/prebuilt/linux-x86_64 directory}"
out=${1:?Pass a directory for libvine_pulse.so}
src=$(cd "$(dirname "$0")/../../../app/src/main/cpp/audio/pulse" && pwd)
mkdir -p "$out"
"$NDK_LLVM/bin/aarch64-linux-android26-clang++" -std=c++17 -O2 -fPIE -pie -static-libstdc++ \
  -Wl,-z,max-page-size=16384 -Wl,-z,relro,-z,now \
  "$src"/{vine_pulse_main,pa_wire,pa_server,aaudio_backend}.cpp \
  -laaudio -landroid -llog -ldl -o "$out/libvine_pulse.so"
