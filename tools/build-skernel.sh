#!/bin/sh
# Rebuild the native bridge packaged as app/src/main/jniLibs/arm64-v8a/libskernel.so.
#
# libskernel.so is a PIE executable despite the .so suffix: Android packs
# executable ELFs in jniLibs into nativeLibraryDir, and NativeRuntime starts it
# with ProcessBuilder.
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
CC=${CC:-}
if [ -z "$CC" ]; then
    NDK=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}
    if [ -n "$NDK" ]; then
        CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android34-clang"
    else
        CC="aarch64-linux-android34-clang"
    fi
fi

OUT="$ROOT/app/src/main/jniLibs/arm64-v8a/libskernel.so"
mkdir -p "$(dirname "$OUT")"
"$CC" -O2 -Wall -Wextra -fPIE -pie -ldl -o "$OUT" "$ROOT/runtime/skernel/skernel.c"
echo "build-skernel: wrote $OUT"
