<p align="center">
  <img alt="Platform: Android arm64" src="https://img.shields.io/badge/platform-Android%20arm64-3ddc84?style=flat-square&logo=android&logoColor=white">
  <img alt="Runtime: native, no VM" src="https://img.shields.io/badge/runtime-native%20%2F%20no%20VM-475569?style=flat-square">
  <img alt="Guest: Silver ELF" src="https://img.shields.io/badge/guest-Silver%20ELF-334155?style=flat-square">
  <img alt="Status: prototype" src="https://img.shields.io/badge/status-prototype-d97706?style=flat-square">
</p>

<h1 align="center">SilverAPK</h1>

<p align="center"><em>Own iDroid-style native Silver stack on Android — no VM, no hypervisor, no root.</em></p>

SilverAPK runs unmodified static **Silver/WerewolfOS** ELF userland natively
inside an ordinary Android app sandbox. It is not a virtual machine: there is
no crosvm, no Gunyah/KVM, no guest kernel boot and no partition image. The APK
starts a normal child process (`libskernel.so`) from its own
`nativeLibraryDir`; that helper loads the static Silver ELF at a low virtual
address, installs a seccomp-BPF filter that traps Silver `svc #0` calls coming
from guest code, and bridges them to the Android host.

Runtime/Bionic code stays in high VA and keeps using Android's own Linux
syscalls. Guest code lives at `0x40000000…` with a dedicated stack at
`0x60000000`, so the trap can distinguish the two without a hypervisor.

The no-VM data path is Android host -> APK (`libskernel.so`) -> Silver
syscalls -> Silver/WerewolfOS userland: files, sockets, IPC and spawned ELFs
are translated in the app sandbox.  A full bare-metal Silver kernel or a
second Android system image cannot be nested inside the app sandbox without
KVM/root; the separate QEMU GSI runs exercise Android userspace on the Silver
kernel's Linux ABI personality and are only a lab harness until a device boot
path exists.  Host hardware (display surface, touch input) can later be
exposed through the same APK bridge as additional Silver-side devices.

## What works today (2026-12-17)

Verified on a Realme GT Neo 5 (`2c0f09d9`, Android 16 GSI `tdgsi_arm64_ab-user`)
with the debug APK installed via `adb install -r`:

- `me.weishu.kernelsu`/root is **not** required; the shell runs as the app UID
  (`u0_a367`) with Android app seccomp mode 2.
- `NativeRuntime` stages the Silver assets into the app's `files/silver/`
  directory and launches `libskernel.so` with `progs/silverd` as the root
  task; `silverd` then spawns `scout` and the interactive Howl shell
  (`progs/howl`).
- `silvershell` boots to its fastfetch banner (`WerewolfOS 1.0.3`,
  `Silver Microkernel 1.0.3`, `Platform: Android host / SilverAPK native`) and
  the `howl ready. Type 'help' for commands.` prompt.
- Typed/forwarded input works: `am start ... --ez autostart true --es command help`
  produced the full Howl command list in `adb logcat -s SilverAPK` (no
  Wolfser command remains in the rebuilt shell).
- Convenient logging: each run writes a timestamped session log to app
  storage (`Documents/logs/silver-*.log`, last 12 kept); `Export`, `Share`
  and `Copy` publish it via MediaStore into `Download/WerewolfOS/` as
  `silver-*.txt` (shown in the system Files/Documents app).
- Recent commands are remembered in `silver_ui` prefs and shown as one-tap
  chips under the command box; a fixed `net` row offers `ping 10.0.2.2`,
  `dns example.com`, `wget http://example.com` and `ifconfig` shortcuts.
- When Android's global Restricted networking mode is enabled, the UI shows a
  warning card explaining that guest `socket()` calls will be denied and how
  to temporarily disable/restore the setting for network tests.
- AOSP host snapshot: on each start the app writes `/sfs/aosp-host.txt`
  (Android build/display/CPU/memory/battery/network/home activity) from the
  phone's AOSP host into the guest filesystem; verified on Realme with
  `cat /sfs/aosp-host.txt`.
- Host Surface + touch **shared-memory device** (`HostSurfaceView.kt` +
  Silver syscall `130` `SYS_HOST_DISPLAY_MAP`): the app maps the 1 MiB
  `filesDir/root/dev/display` device and `libskernel.so` maps the same pages
  into the guest at `0x70000000`. Guest -> APK frames are ARGB8888 pixels in
  the mapped window (`16x9` etc.); APK -> guest touches are a mapped 256-entry
  input ring. No `/sfs` polling for frames or input (diagnostic status still
  in `/sfs/host-surface.txt`). The bundled Silver ELF `fbprobe`
  (`run /sfs/fbprobe`) exercises both directions; verified on Realme:
  `fbprobe: mapped shared display device`, `drew 16x9 color bars`,
  `input type=0/1/2 x=... y=... pressure=...`, `done frames=50
  inputEvents=103`; Surface showed the guest palette and
  `state=running size=1144x450 frame=467 dev=mapped guest=16x9 seq=51`.
- Guest -> crDroid/AOSP host service commands on the same shared device
  (ring at `0x90000`, bundled Silver ELF `aospcmd`): `run /sfs/aospcmd` asks
  the APK to show an Android `Toast`, write the `ClipboardManager`, and post a
  `NotificationManager` notification (`POST_NOTIFICATIONS`, channel
  `silver_host_bridge`), acking each op in `/sfs/host-ack.txt`. Verified on
  Realme: `aospcmd: queued toast=1 clipboard=1 notify=1`, acks
  `toast-shown`/`clipboard-set`/`notification-posted`, and `dumpsys
  notification` shows `pkg=dev.silver.shell id=4200` with title `crDroid GSI
  host bridge` and the guest message text.
- Extended host command ring ops (same `aospcmd` ELF): `op=4` starts an
  Android `ToneGenerator` tone (`result=tone-started`), `op=5` triggers a
  `VibratorManager` one-shot vibration (`result=vibrated`, `VIBRATE`
  permission), and `op=6` starts an AOSP Settings activity via `Intent`
  (`result=intent-started:android.settings.SETTINGS`; `dumpsys window`
  confirmed focus moved to `com.android.settings/.SubSettings`).
- Shared PCM audio ring (`0xA0000`, mono 16-bit 44100 Hz): guest `aospcmd`
  queues a 440 Hz square wave (22050 bytes); the APK drains it into an
  `AudioTrack` and acks `op=audio-pcm result=played ... total=22050`.
  Verified on Realme: `dumpsys audio` lists
  `AudioPlaybackConfiguration ... type:android.media.AudioTrack u/pid:10367/... package:dev.silver.shell`.
- Shared key input ring (`0xB0000`, 64 slots of keyCode/action):
  `MainActivity.dispatchKeyEvent` forwards DPAD/volume keys into the mapped
  device; bundled Silver ELF `keyprobe` (`run /sfs/keyprobe`) reads them via
  syscall-130 mapping. Verified on Realme: `keyprobe: key code=20 action=1`,
  `code=23 action=0/1` (DPAD_CENTER), `code=24 action=0/1` (VOLUME_UP).
- AOSP framework evaluation in the APK sandbox (`SYS_SPAWN_LINUX_ARGS` /
  `linuxrun`): `libskernel.so` can fork/exec host Android binaries with app
  UID/SELinux and inherited stdio; `NativeRuntime` stages `hello_aosp.dex`
  read-only, points `CLASSPATH` at it and `ANDROID_DATA` at the app files
  cache. Verified on Realme via guest command
  `linuxrun /system/bin/app_process64 /system/bin HelloAosp`: ART 2.1.0 loads
  `android.app.ActivityThread`, `ApplicationPackageManager`,
  `WindowManager`, `InputManager` and `services.jar` classes
  `SystemServer` (46 methods), `WindowManagerService` (471),
  `ActivityManagerService` (717), `PowerManagerService` (309),
  `PhoneWindowManager` (348), `PackageManagerService` (329).
- Framework runtime probe in APK guest (`FrameworkBoot.dex`, same `linuxrun`
  path): real Android `HandlerThread`/`Looper`/`Handler` delivered a message;
  `ServiceManager.listServices()` returned 314 services and live binder
  descriptors for `activity` (`IActivityManager`), `activity_task`
  (`IActivityTaskManager`), `package` (`IPackageManager`), `display`
  (`IDisplayManager`), `audio` (`IAudioService`), `vibrator_manager`,
  `input`, `power`, `mount`, `batterystats`, `notification`, `clipboard`;
  `Looper.prepareMainLooper()`, `ActivityThread.systemMain()` and
  `getSystemContext()` succeeded, and
  `com.android.server.SystemServiceManager` instantiated with methods
  `startBootPhase/2`, `startService/1`, `startServiceFromJar/2`.
- System-service diagnostics in APK guest (`ServiceProbe.dex`,
  `PublishProbe.dex`): `libandroid_servers` fails to load
  (`libadb_pairing_server.so` in `/apex/com.android.abdd`-style APEX linker
  namespace, not visible to the app classloader namespace); direct
  `ServiceManager.addService` fails `SecurityException: App UIDs cannot add
  services.`; per-service constructor/start blockers logged for
  `LightsService`, `PowerManagerService` (`unable to assign nonce handle:
  system_server/is_power_save_mode`), `BatteryService` (`IHealth service
  instance default isn't available`), `ClipboardService` (`BinderProxy cannot
  be cast to IUserManager`), `NotificationManagerService` (calling package
  mismatch / AMS content-provider lookup).
- Local framework bootstrap probe in APK guest (`LocalBootstrapProbe.dex`,
  run with `linuxrun /system/bin/app_process64 /system/bin
  LocalBootstrapProbe`): injects an in-process `IServiceManager` proxy
  (local add/get/check + delegate host, `isDeclared` local), wraps host
  binders as dual `IBinder+IUserManager` / `IBinder+IActivityManager` /
  `IBinder+IContentService` dynamic proxies (local fake
  `ContentProviderHolder` for `getContentProvider`, no-op content
  observers, `getCurrentUserId()=0`), patches
  `ActivityThread.systemMain()` context and `currentApplication()` package
  fields to `dev.silver.shell`, registers interface `LocalServices` stubs,
  and loads generated concrete stub
  `silver.stub.ActivityTaskManagerInternalStub` from
  `local_bootstrap_stubs.dex` (`tools/aosp-eval/StubGen.java` +
  `abstract_methods.py`). Starts `SystemServerInitThreadPool` for
  `UiModeManagerService`. Publishes a fake AIDL
  `android.hardware.health.IHealth/default` dual proxy and installs a JNI
  `RegisterNatives` hook for `ServiceManager.waitForServiceNative` (in
  `libsilver_aosp_stubs.so`, which also implements
  `LightsService.setLight_native`) so `BatteryService` takes the AIDL health
  path. Verified in APK guest log `silver-20261217-162652.log`: all 14
  probed crDroid `SystemService`s pass `startService` with zero failures
  (`LightsService`, `ClipboardService`, `TwilightService`,
  `CachedDeviceStateService`, `SystemConfigService`, `FeatureFlagsService`,
  `SensorNotificationService`, `UiModeManagerService`,
  `DropBoxManagerService`, `BinaryTransparencyService`,
  `TradeInModeService`, `ThermalManagerService`, `BatteryService`,
  `NotificationManagerService`) and publish local services (`lights`,
  `clipboard`, `system_config`, `feature_flags`, `uimode`, `dropbox`,
  `transparency`, `tradeinmode`, `thermalservice`, `battery`,
  `batteryproperties`, `notification`, plus the fake AIDL health entry).
- Real `SystemServer` bootstrap attempt in the APK sandbox
  (`tools/aosp-eval/SystemServerProbe.java`, run via `app_process64` as app
  UID under `run-as`): loads the APEX/Bionic helper libraries from
  `jniLibs`, loads `/system/lib64/libandroid_servers.so`, and adds the staged
  `services.jar` dexes plus `service-configinfrastructure`,
  `service-art`, `service-crashrecovery`, `service-permission` and
  `org.lineageos.platform.jar` to CLASSPATH. JNI `RegisterNatives` hooks cover
  `SystemProperties.native_set`, `SystemServer.startMemtrackProxyService`/
  `startIncrementalService`/`setIncrementalServiceSystemReady`/
  `startISensorManagerService`, all 7 `PowerManagerService` natives,
  `BatteryStatsService.nativeWaitWakeup` (returns `-1`) /
  `getRailEnergyPowerStats`, `MessageQueue`/`InputManager` registration and
  all 105 `NativeInputManagerService$NativeImpl` methods. The probe installs
  an in-process `IServiceManager` proxy with fake local services
  (`apexservice`, `idmap`, `IHealth/default`, `network_management`,
  `jobscheduler`, `vold`, `netd`, `dnsresolver`), fake `IApexService` (36
  active APEX packages), fake `LogicalDisplay`/`DisplayInfo`, non-fatal
  `Log.wtf`, and pre-creates APEX service classloaders. Real
  `com.android.server.SystemServer.main` now completes
  `startBootstrapServices`, `startCoreServices`, boot phases 100, 200, 480,
  500, 520, 550, 600 and **1000**, starts every remaining system service
  through `VirtualizationSystemService`, and `ActivityManagerService.finishBooting()`
  returns OK (phase 1000, on-hold replay, boot property writes intercepted
  locally, `UserController.onBootComplete()` and BOOT_COMPLETED broadcasts).
  Zygote boot notification is bypassed by replacing `Process.ZYGOTE_PROCESS`
  with `FakeZygoteProcess` (no-op `bootCompleted`); `AdbService$Lifecycle`
  and `UsbService$Lifecycle` are shadowed no-ops and fake local `usb`/telecom/
  health/net services are published. Current blocker: `Process.start` still
  reaches the final `ZygoteProcess.start` and fails with
  `IOException: Permission denied` on `/dev/socket/zygote`, so app process
  starts (SystemUI, FallbackHome/settings, bluetooth, phone, GMS) fail.
  No in-process SystemUI/Launcher, first frame, or real `zygote64` yet; the
  probe still runs via `run-as`/`app_process64`, not `linuxrun`. See
  `tools/aosp-eval/PROGRESS.md`.
- `skernel` bridges: print/klog/print-dec/print-hex, host display device map (130), sleep, uptime,
  read (stdin), exit, whoami, platform-info (real Android host `Build`
  manufacturer/model/device, Android release/build id, display resolution and
  density, ABI passed from the app), memory info (v1/v2), health,
  host-backed SFS/fs syscalls (open/read/write/create/mkdir/unlink/rmdir/
  rename/replace/chdir/getcwd/read_dir/usage) mapped to the app sandbox root,
  fork-based spawn (`spawn`/`spawn_path`/`spawn_args`, wait/kill/console), and
  shared nameservice/mailbox IPC (register/unregister/lookup, send/try_send,
  receive with Silver tick timeouts, task_list/task_alive). Unsupported
  syscalls report an error instead of being faked.
- The shell runs packaged utility ELFs (`ls`, `cat`, `echo`, `say`, `utils`,
  `sl`) as ordinary child processes of `libskernel.so`; `run <path>` loads
  another Silver ELF from SFS.
  Verified on device: `ls`, `cat`, `echo`, `say`, `seq`, `head`, `tail`, `wc`,
  `grep`, `cp`, `find`, `sl`, shell redirection (`>`/`>>`), and external
  `run /sfs/hello` (`Hello from ELF!`).
- Nameservice/IPC uses a shared MAP_SHARED table: `register`/`unregister`/
  `lookup`, `send`/`receive` mailbox with sender identity and timeout ticks,
  and `task_list`/`task_alive`; verified in the APK with an ELF probe
  (`IPC OK!`: register, lookup self + parent `howl`, send and receive a
  message).
- Service supervision (`skernel-0.6`): the runtime boots `silverd` as the
  root Silver task; `silverd` spawns and supervises the interactive Howl shell
  (program 3, the same `silvershell` ELF staged as `progs/howl`) and Scout
  (program 2). `SYS_SPAWN` maps program ids (1 `silverd`, 2 `scout`, ...) and
  publishes program id/argument in the shared task table before releasing the
  child; `SYS_DRIVER_BOUND` reports no host MMIO devices bound so the UART
  `howler` is skipped, and `SYS_CAP_GRANT` is accepted for the supervisor
  protocol. Verified on device with direct bridge harness and the APK:
  `svc` reports `scout running restarts 0` and `howl running restarts 0`;
  `ps` shows `silverd` program 1, `scout` argument = silverd task id, and
  `howl`; `svc restart howl` kills the old shell and `silverd` starts a new
  one with a new task id while keeping the same app stdin/stdout. Repeated
  `bg silverd` / `spawn howl` return the existing singleton task instead of
  starting a second shell on the same pipe, and a reaped child's table slot is
  cleared so restarts do not consume task-table entries. The packaged UART
  `howler` driver (program 4, built from `uart_driver`) is started, queries
  `SYS_UART_INFO` (`skernel-0.8` reports no host PL011), exits
  `STATUS_NOT_APPLICABLE`, and `silverd` parks it as
  `howler not present on this platform; disabled` (`svc`: `howler down
  restarts 0`) instead of retrying forever. The same applies to the packaged
  virtio-net driver (program 12): `SYS_PCI_READ`/`SYS_PCI_WRITE`
  (`skernel-0.10`) report no PCIe ECAM window, the native `net_driver` prints
  `VIRTIO-NET NOT FOUND`, exits `STATUS_NOT_APPLICABLE`, and `silverd` parks
  both `net_driver` and its dependent `net_server` with zero restarts.
- Real host-backed networking (`skernel-0.11`): `libskernel.so` now emulates
  one modern virtio-net PCI function (1af4:1041) at 0:1.0 backed by shared
  DMA memory `0x50000000..` and a trap-and-emulated BAR4 (`0x51000000`,
  decoded from its SIGSEGV handler). `net_driver` and `net_server` are staged
  as ordinary Silver ELFs and run unchanged: `VIRTIO-NET FOUND ON PCI 0:1.0`,
  queues of 16 descriptors, device MAC read from config, mailbox attached.
  A separate host child process (`runtime/skernel/net_bridge.h`) translates
  guest Ethernet frames to ordinary unprivileged Android sockets: ARP for the
  gateway/DNS addresses, ICMP echo replies, DNS A queries via a UDP fallback
  to the host resolver, TCP proxying with MSS/sequence/window handling and
  UDP relay. Verified on the Realme (`2c0f09d9`) over the app's socket
  network:
  - `ping 10.0.2.2` -> `PING 10.0.2.2: OK`
  - `dns example.com` -> `example.com -> 104.20.23.154`
  - `wget http://example.com` -> `HTTP 200, 577 bytes -> /tmp/index.html`
  - `svc` -> `scout`/`howl`/`net_driver`/`net_server` running with
    `restarts 0`, `howler down`.
  Note: Android's global Restricted networking mode (or background firewall)
  denies `socket()` with EPERM/ECONNREFUSED inside app processes (including
  `Os.socket`); the bridge logs `[net-bridge] host socket blocked` and
  reports resolution failure instead of hanging. Broadcast service discovery
  remains future work.

## Build

```sh
export JAVA_HOME=/path/to/jdk-21
export ANDROID_HOME=/path/to/android-sdk   # compileSdk 37.1, build-tools 37
./gradlew :app:assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`.

The native bridge and Silver shell asset are packaged from the repo:

```
runtime/skernel/skernel.c              seccomp/ELF bridge source
app/src/main/jniLibs/arm64-v8a/libskernel.so   built PIE executable
app/src/main/assets/silver/silvershell         static Silver shell ELF
tools/build-skernel.sh                 rebuild libskernel.so with an NDK clang
```

Rebuild the bridge after editing `skernel.c`:

```sh
ANDROID_NDK_HOME=/path/to/ndk tools/build-skernel.sh
```

`libskernel.so` is a PIE executable renamed to `.so` so Android extracts it to
`nativeLibraryDir`; `packaging.jniLibs.useLegacyPackaging = true` keeps it as a
real executable file for `ProcessBuilder`.

Test on a connected device:

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb logcat -c
adb shell am start -n dev.silver.shell/.MainActivity \
  --ez autostart true --es command help
adb logcat -d -s SilverAPK:I
```

## Safety

No partition is written or read for flashing, no root shell is used, and no
VM/hypervisor device is opened. The guest runs in the app's ordinary sandbox;
`Stop` kills the child process.

## Related repositories

- [WerewolfOS](https://github.com/vvirei333/WerewolfOS) — OS, Silver kernel
  userspace, GSI/QEMU bring-up docs and platform profiles.
- [Silver-microkernel](https://github.com/vvirei333/Silver-microkernel) — the
  kernel itself.

## Layout

```
runtime/skernel/skernel.c              native low-VA ELF loader + SIGSYS bridge
app/src/main/assets/silver/silvershell static Silver shell asset
app/src/main/assets/silver/{ls,cat,echo,say,utils,sl,silverd,scout,net_driver,net_server,howler}  spawned ELFs
runtime/skernel/net_bridge.h           host socket bridge used by the emulated virtio-net
runtime/skernel/tests/net_bridge_test.c  host tests for ARP/ICMP/DNS/TCP/UDP translation
app/src/main/jniLibs/arm64-v8a/        packaged libskernel.so
app/src/main/java/dev/silver/shell/    NativeRuntime + Compose UI
tools/build-skernel.sh                 rebuilds libskernel.so
```

## License

MIT — see [LICENSE](LICENSE).
