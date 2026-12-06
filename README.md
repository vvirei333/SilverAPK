# SilverAPK — Silver Shell (Kotlin / Compose Material 3 Expressive)

APK front-end for the Y700 VM work: start a Silver guest under
`crosvm + Gunyah`, watch its serial console, and later show its frames in a
Surface. The same shell is intended to host the OneiOS `xnuhost` payload.

## What it does today

- Material 3 Expressive UI (`MaterialExpressiveTheme`, dynamic colour,
  `LargeFlexibleTopAppBar`, segmented payload picker, memory slider).
- Root probe (`su -c id`) and a foreground service.
- Extracts `assets/run-silver-vm.sh` and runs it with `su`:
  `CONFIRM=1 SILVER_DIR=… MEM_MB=… KERNEL=… sh run-silver-vm.sh --run`.
- Streams the guest serial output into the in-app log (and therefore adb/logcat).
- Start requires a confirmation dialog because an unprepared Gunyah launch
  previously produced a Qualcomm crashdump.
- Stop kills the crosvm process (`pkill -f 'crosvm.*silver'`).

It does **not** write a partition and does not replace Android.

## Supported configuration

| | Minimum | Recommended |
|---|---|---|
| Device | ARM64 Android device with `/dev/gunyah` (VM path) | Lenovo Y700 Gen 3, TB321FU / SM8650 |
| Android | **14 (API 34)** — required by the `specialUse` foreground service | 16 (API 36), the tested unit |
| Firmware / ROM | stock or Treble ROM, unlocked bootloader, root | stock ZUXOS 1.5.10.184 |
| Root | Magisk / KernelSU `su` | Magisk |
| RAM | 6 GB | 8-12 GB |
| Free storage | 3 GB | 4+ GB (SFS image + kernel) |
| Hypervisor | `/dev/gunyah` for the VM payload | SM8650 with 2 MiB mTHP and `prepare-lend-mthp-mode single` |
| crosvm | DroidVM's Gunyah-enabled crosvm (prototype) | bundled crosvm in a later version |
| Kernel | 6.1 GKI or newer headers for Gunyah | 6.1.124 (the tested unit) |

A custom ROM is **not** required for the APK path: Android keeps running and
the guest is a Gunyah VM. A custom ROM only becomes relevant for a bare-metal
Silver port. The OneiOS hosted payload needs Android 12+ Treble and root, but
no hypervisor.

## Requirements

- Y700 (TB321FU, SM8650), Android 16, Magisk root.
- DroidVM installed: its Gunyah-enabled crosvm is used at
  `/data/data/cn.classfun.droidvm/usr/bin/crosvm` with the app's libraries.
  (The stock AVF crosvm in `/apex/com.android.virt` is not a general VMM here.)
- A guest kernel pushed to the tablet, e.g.

  ```sh
  adb push Image /data/local/tmp/silver/silver.img
  ```

- The SFS disk is optional until the block milestone.

## Build

Normal Android Studio project (AGP 8.13, Kotlin 2.2, compileSdk 36, Compose
BOM 2026.12.00, Material3 1.5.0).

```sh
./gradlew :app:assembleDebug
```

The wrapper is committed. Set `sdk.dir` in `local.properties` (or
`ANDROID_HOME`) to an SDK with platform 36 and build-tools 36. If your
installed versions differ, adjust `gradle/libs.versions.toml`.

## Google / Material 3 guidance

- Edge-to-edge (`enableEdgeToEdge`) with `Scaffold` insets and IME padding.
- Material 3 **Expressive**: `MaterialExpressiveTheme`, `MotionScheme.expressive()`,
  dynamic colour on Android 12+, `expressiveLightColorScheme()` otherwise,
  `LargeFlexibleTopAppBar` with a subtitle, segmented payload picker.
- Adaptive monochrome icon, predictive back (`enableOnBackInvokedCallback`),
  runtime `POST_NOTIFICATIONS` request, foreground-service type
  `specialUse`, accessible labels on icons and 48 dp touch targets.
- All user-facing strings live in `strings.xml`.

## Limits

- The VM is only as safe as the crosvm/hugepage setup. Do not start it from a
  bare `su` shell; the APK service exists to wrap it.
- The kernel must be linked for the crosvm/Gunyah guest map (see
  `../platforms/legion-y700-kirby/docs/14-APK-VM.md`). The QEMU image is not
  automatically valid here.
- OneiOS is a second payload (hosted XNU, no Gunyah) and is not wired yet.
- The UI is a shell: display/input/virtio-gpu come after the console boot.
