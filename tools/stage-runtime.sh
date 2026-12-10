#!/bin/sh
# Build the APK's bundled crosvm runtime (app/src/main/assets/runtime.tar.gz).
#
# The tarball is a release artifact, not source: a root filesystem containing
# `usr/bin/crosvm` and `usr/lib/...` (the DroidVM layout). It is deliberately
# git-ignored so the repo stays small and reproducible; run this after pulling
# the runtime off the device:
#
#   adb pull /data/data/cn.classfun.droidvm ./droidvm-root
#   tools/stage-runtime.sh ./droidvm-root
set -eu

SRC=${1:?usage: $0 <root containing usr/>}
OUT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)/app/src/main/assets/runtime.tar.gz

[ -x "$SRC/usr/bin/crosvm" ] || {
    echo "stage-runtime: $SRC/usr/bin/crosvm not found" >&2
    exit 1
}
[ -d "$SRC/usr/lib" ] || {
    echo "stage-runtime: $SRC/usr/lib not found" >&2
    exit 1
}

tmp=$OUT.tmp
tar czf "$tmp" -C "$SRC" usr
mv "$tmp" "$OUT"
echo "stage-runtime: wrote $OUT"
echo "stage-runtime: version marker is written by the app (RUNTIME_VERSION)"
