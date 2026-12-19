#!/bin/sh
set -eu
ndk="${NDK_LLVM:-/mnt/d/git/.tools/agentos-ndk-r27d/android-ndk-r27d/toolchains/llvm/prebuilt/linux-x86_64}"
zig="${ZIG:-/mnt/d/git/.tools/agentos-host/ziglinux/ziglang/zig}"
out="${1:-/mnt/d/git/.tools/agentos-asr/package/lib/arm64-v8a}"
mkdir -p "$out"
lib="$ndk/sysroot/usr/lib/aarch64-linux-android/26"
"$zig" clang --target=aarch64-linux-android26 --sysroot="$ndk/sysroot" -isystem "$(dirname "$zig")/lib/include" -isystem "$ndk/sysroot/usr/include/aarch64-linux-android" -O2 -fPIC -c "$(dirname "$0")/mandarin.c" -o "$out/../../.."/mandarin.o
"$zig" ld.lld -shared -soname libmandarin.so -z max-page-size=16384 -z relro -z now --no-undefined -o "$out/libmandarin.so" "$lib/crtbegin_so.o" "$out/../../.."/mandarin.o -L"$lib" -ldl -lc "$lib/crtend_so.o"
