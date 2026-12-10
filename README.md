<p align="center">
  <img src="assets/banner.svg" alt="SilverAPK — an Android host for WerewolfOS" width="100%">
</p>

<p align="center">
  <img alt="Platform: Android arm64" src="https://img.shields.io/badge/platform-Android%20arm64-3ddc84?style=flat-square&logo=android&logoColor=white">
  <img alt="VM: crosvm + Gunyah" src="https://img.shields.io/badge/VM-crosvm%20%2B%20Gunyah-475569?style=flat-square">
  <img alt="Guest: RAM-only" src="https://img.shields.io/badge/guest-RAM--only-334155?style=flat-square">
  <img alt="Status: prototype" src="https://img.shields.io/badge/status-prototype-d97706?style=flat-square">
</p>

<h1 align="center">SilverAPK</h1>

<p align="center"><em>A rooted-Android host for the WerewolfOS microkernel — no partition written, the guest lives in RAM.</em></p>

Android app that hosts the WerewolfOS project on a rooted ARM64 device: it
starts the Silver microkernel and the full OS inside a `crosvm + Gunyah` VM,
downloads verified firmware from GitHub Releases, and collects the host
device profile that the kernel and OS need.

No partition is written. Android keeps running; the guest lives in RAM.

## Features

- **Boot menu** — Silver kernel, Silver + toolbox, WerewolfOS (SFS, Linux ABI,
  Denial) and the hosted XNU / OneiOS payload.
- **Gunyah runner** — a foreground root service starts the staged crosvm with
  `--hypervisor gunyah`, hugepages and the documented `prepare-lend-mthp`
  preparation. Serial output is streamed into the app and can be exported.
- **Firmware manager** — fetches `manifest.json` from GitHub Releases, checks
  SHA-256 and size, and installs images under
  `Android/data/dev.silver.shell/files/firmware/`.
- **Device profile** — after an explicit first-launch consent, collects SoC,
  kernel, memory map, live FDT, PCI/platform devices, interrupts, kernel
  classes and GPU info. Stored locally, shareable as JSON, deletable at any
  time (deleting also forgets consent).
- **GPU pack** — detects the Adreno model and stages a verified `gpu.json`
  pack for future guest rendering.
- **Material 3 Expressive** UI; technical paths stay under Advanced.

## Requirements

| | |
|---|---|
| Device | ARM64 Android with `/dev/gunyah` (VM path) |
| Android | 14+ (API 34), tested on 16 / API 36 |
| Root | Magisk / KernelSU `su` |
| Hypervisor | Qualcomm Gunyah, kernel 6.1+ |
| crosvm | staged under `/data/local/tmp/silver/usr` |

Root is required for the VM path. The device profile only runs after the
first-launch warning; no account, IMEI or serial number is read.

## Build

```sh
export JAVA_HOME=/path/to/jdk-21
export ANDROID_HOME=/path/to/android-sdk   # compileSdk 37.1, build-tools 37
./gradlew :app:assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`.

Versions: AGP 9.3.1, Gradle 9.5.1, Kotlin 2.2.20, Compose BOM 2026.12.00,
Material3 1.5.0.

## Release payloads

Two manifests are expected on the latest GitHub Release:

- `manifest.json` — kernel/OS images (`firmware/README.md`)
- `gpu.json` — Adreno GPU pack (`firmware/gpu.example.json`)

Both are verified before use. Until a release exists the app reports the HTTP
error and stages nothing.

## Safety

Gunyah is sensitive to repeated or unprepared launches. The runner refuses a
second crosvm, refuses the unsafe FDT dump path and defaults to 512 MB. A
failed launch can end in a firmware crashdump; Android and the partitions are
not modified by the app, but save your work first.

## Status (2026-12-07)

- The Silver kernel reaches `kernel_main` and its early console inside the
  Gunyah VM (NS16550A at `0x3f8`, generic FDT probe, GICv3 from the live tree).
- Remaining blocker: the FDT at `0x80200000` is outside the shared RAM window
  and reads are flaky; virtio-pci/ITS and virtio-blk come after that.
- Device profile and Adreno pack staging are implemented; no GPU pack release
  has been published yet.

## Related repositories

- [WerewolfOS](https://github.com/vvirei333/WerewolfOS) — distribution, board
  data and RAM-only boot images.
- [Silver-microkernel](https://github.com/vvirei333/Silver-microkernel) —
  the kernel itself (git submodule of the distribution).

## Layout

```
app/src/main/java/dev/silver/shell/   UI, service, runner, profile, firmware
app/src/main/assets/run-silver-vm.sh  on-device VM contract
firmware/                             manifest schema and examples
.github/workflows/release.yml         tag build + APK upload
```

## License

MIT — see [LICENSE](LICENSE).
