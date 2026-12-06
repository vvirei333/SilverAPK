#!/system/bin/sh
# Silver VM runner prototype for the Y700 (TB321FU, SM8650).
#
# This is the on-device contract the APK's root service will use. It borrows
# the Gunyah-enabled crosvm that DroidVM ships (the only known working VMM on
# this firmware) and treats a bare invocation as dangerous: `--run` refuses to
# start unless CONFIRM=1 is set, because an unprepared Gunyah launch can end in
# a Qualcomm crashdump.
#
# Modes:
#   --dry-run   print the exact command (default)
#   --dump-fdt  ask crosvm to write its generated guest FDT; no VM is desired
#   --run       start the VM (CONFIRM=1 required)
#
# Environment:
#   DROIDVM       DroidVM data dir (default /data/data/cn.classfun.droidvm)
#   CROSVM        crosvm binary (default $DROIDVM/usr/bin/crosvm)
#   CROSVM_LIBS   LD_LIBRARY_PATH (default $DROIDVM/usr/lib:$DROIDVM/lib)
#   SILVER_DIR    kernel/dtb/log dir (default /data/local/tmp/silver)
#   KERNEL        arm64 Image (default $SILVER_DIR/silver.img)
#   DISK          optional raw disk image (SFS), attached as virtio-blk
#   MEM_MB        guest RAM in MiB (default 512; 1024 can exhaust the host)
#   HYPERVISOR    crosvm hypervisor backend (default gunyah)
#   CONFIRM       must be 1 for --run
#
# Nothing here writes a partition; the VM is RAM-only and exits with Android
# intact.
set -eu

DROIDVM=${DROIDVM:-/data/data/cn.classfun.droidvm}
SILVER_DIR=${SILVER_DIR:-/data/local/tmp/silver}
# Prefer the runtime that the APK stages under SILVER_DIR (world-readable, so
# an app-launched root shell can use it). Fall back to DroidVM's copy.
if [ -e "$SILVER_DIR/usr/bin/crosvm" ]; then
    CROSVM=${CROSVM:-$SILVER_DIR/usr/bin/crosvm}
    CROSVM_LIBS=${CROSVM_LIBS:-$SILVER_DIR/usr/lib}
else
    CROSVM=${CROSVM:-$DROIDVM/usr/bin/crosvm}
    CROSVM_LIBS=${CROSVM_LIBS:-$DROIDVM/usr/lib:$DROIDVM/lib}
fi
KERNEL=${KERNEL:-$SILVER_DIR/silver.img}
DISK=${DISK:-}
MEM_MB=${MEM_MB:-512}
HYPERVISOR=${HYPERVISOR:-gunyah}
LOG=${LOG:-$SILVER_DIR/vm.log}
MODE=${1:---dry-run}

# Android 6.1 Gunyah needs /dev/gunyah_share for GH_SHARE_BLOB; without it
# crosvm fails right after GH_VM_START with ENOENT. Load the staged module.
if [ ! -e /dev/gunyah_share ] && [ -d "$SILVER_DIR/modules" ]; then
    for ko in "$SILVER_DIR"/modules/*.ko; do
        [ -e "$ko" ] || continue
        insmod "$ko" 2>/dev/null || true
    done
fi
# Gunyah counts lent memory against RLIMIT_MEMLOCK (Android default is 64 KB).
ulimit -l unlimited 2>/dev/null || ulimit -l 8388608 2>/dev/null || true
export DROIDVM_SHIM_PARCEL_MB=${DROIDVM_SHIM_PARCEL_MB:-512}

# App-launched root shells here lose capability sets, so `test -x` and even
# stat() on other apps' 0700 data dirs can fail while the file is still
# readable/executable. Check existence only and report the real error below.
if [ ! -e "$CROSVM" ]; then
    echo "silver-vm: crosvm not found at $CROSVM" >&2
    echo "silver-vm: set CROSVM=/path/to/crosvm to override" >&2
    exit 1
fi
if [ ! -r "$KERNEL" ]; then
    echo "silver-vm: kernel not found at $KERNEL" >&2
    exit 1
fi

COMMON="run --disable-sandbox --mem $MEM_MB --serial type=stdout,hardware=sbsa,num=1"
if [ -n "$DISK" ]; then
    if [ ! -r "$DISK" ]; then
        echo "silver-vm: disk not found at $DISK" >&2
        exit 1
    fi
    COMMON="$COMMON --block path=$DISK,ro=false"
fi

quote() {
    # Enough for the dry-run display; paths here do not contain spaces.
    printf '%s' "$1"
}

case "$MODE" in
    --dry-run)
        echo "LD_LIBRARY_PATH=$CROSVM_LIBS $CROSVM $COMMON \\"
        echo "  --hypervisor $HYPERVISOR --protected-vm-pseudo-unprotected \\"
        echo "  --hugepages --prepare-lend-mthp-mode single \\"
        echo "  $(quote "$KERNEL")"
        echo
        echo "Add --dump-device-tree-blob PATH to inspect the generated FDT."
        echo "Set CONFIRM=1 and use --run to actually start it."
        ;;
    --dump-fdt)
        OUT=${OUT:-$SILVER_DIR/silver-guest.dtb}
        # No --hypervisor by default: the point is to get the FDT without
        # creating a Gunyah VM. If the binary insists on a backend, retry with
        # HYPERVISOR=gunyah only after the device is known to survive it.
        DUMP_HYPERVISOR=${DUMP_HYPERVISOR:-}
        echo "silver-vm: dumping guest FDT to $OUT"
        set +e
        if [ -n "$DUMP_HYPERVISOR" ]; then
            LD_LIBRARY_PATH=$CROSVM_LIBS "$CROSVM" $COMMON \
                --hypervisor "$DUMP_HYPERVISOR" \
                --dump-device-tree-blob "$OUT" "$KERNEL"
        else
            LD_LIBRARY_PATH=$CROSVM_LIBS "$CROSVM" $COMMON \
                --dump-device-tree-blob "$OUT" "$KERNEL"
        fi
        rc=$?
        set -e
        echo "silver-vm: crosvm rc=$rc"
        if [ -s "$OUT" ]; then
            echo "silver-vm: wrote $OUT ($(wc -c < "$OUT") bytes)"
        else
            echo "silver-vm: no DTB produced" >&2
        fi
        exit 0
        ;;
    --run)
        if [ "${CONFIRM:-0}" != "1" ]; then
            echo "silver-vm: refusing to start a VM without CONFIRM=1" >&2
            echo "silver-vm: an unprepared Gunyah launch previously produced a Qualcomm crashdump" >&2
            exit 2
        fi
        mkdir -p "$(dirname "$LOG")"
        echo "silver-vm: starting, log=$LOG"
        exec env LD_LIBRARY_PATH=$CROSVM_LIBS "$CROSVM" $COMMON \
            --hypervisor "$HYPERVISOR" \
            --protected-vm-pseudo-unprotected \
            --hugepages --prepare-lend-mthp-mode single \
            "$KERNEL" >"$LOG" 2>&1
        ;;
    *)
        echo "usage: $0 [--dry-run|--dump-fdt|--run]" >&2
        exit 1
        ;;
esac
