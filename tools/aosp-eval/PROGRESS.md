# SilverAPK AOSP/SystemServer sandbox probe progress

Date: 2026-12-18
Device: Realme ossi `2c0f09d9` only (never HA2C7R5Q / a7c48a2).
Mode: manual app-sandbox probe via `adb -s 2c0f09d9 shell run-as dev.silver.shell sh files/run_probe.sh 60`, using `/system/bin/app_process64`, uid 10367, SELinux `u:r:runas_app`. Normal APK launch is not wired to this probe yet.

## Reached
- SystemServer phases 100, 200, 480, 500, 520, 550, 600 and **1000**.
- All core services through `VirtualizationSystemService` start; phase-1000 `onBootPhase` completes for every remaining service (manual fallback or real `finishBooting`).
- `ActivityManagerService.finishBooting()` now **returns OK**: `bootAnimationComplete()`, `ZygoteProcess.bootCompleted()` (faked no-op), `VMRuntime.bootCompleted()`, storage checkpoint commit, `startBootPhase(1000)`, on-hold process replay, `sys.boot_completed`/`dev.bootcomplete` property writes (intercepted by the probe's `SystemProperties.native_set` no-op, real device props untouched), `UserController.onBootComplete()`/`scheduleStartProfiles()` and BOOT_COMPLETED broadcasts are all executed.
- Probe stays alive through the timeout run (`rc=137`, no fatal main-loop exception).

## Closed blockers
- `AdbService$Lifecycle` and `UsbService$Lifecycle` failures: shadow no-op Lifecycles in probe dex; fake local `usb` (`IUsbManager`) service published so `UsbManager.registerDisplayPortEvents` no longer hits `MANAGE_USB`.
- LockSettings SyntheticPassword keystore migration: pre-seed `files/system_databases/locksettings.db` rows `migrated_all_users_to_sp_and_bound_keys=true`, `migrated_weaver_disabled_on_unsecured_users=true`.
- BatteryService shutdown: fake HealthInfo `batteryCapacityLevel=5`.
- PackageManager `inode == 0 or app uninstalled with keep-data`: patch all `PackageSetting.mUserStates[*].mCeDataInode=1` when `package` service is published in local ServiceManager proxy (425 packages).
- AlarmManagerService NPE on null `PendingIntent`: AlarmMonitor removes listener-only alarms with `operation=null` from `mAlarmStore.mAlarms` (TIME_TICK, AutomaticOnOffKeepaliveTracker, WriteBufferAlarm).
- Test `app_process64` abort: dex files loaded by app_process64 under app UID must be mode 444; run_probe.sh chmods own dex files 444.
- `ServiceManager.addService` from app UID: rejected by framework with `SecurityException: App UIDs cannot add services.` (not SELinux). Real servicemanager bridge is closed; local services exist only in-process.
- `finishBooting()` failed at `ZygoteProcess.bootCompleted()` (`RuntimeException: Failed to inform zygote of boot_completed`). Fixed by replacing static `Process.ZYGOTE_PROCESS` via reflection with `FakeZygoteProcess` (subclass overriding `bootCompleted()` no-op; constructor still initializes the real base class fields). `finishBooting()` proceeds through phase 1000 and returns OK. Fallback manual `startBootPhase(1000)` remains if a future failure occurs.
- `GpuService.onBootPhase(1000)` needs a Looper; `BootCompleter` posts `doBootCompletion` to the main thread after `SystemServer.run` enters `Looper.loop()`.

## Current blocker
- `Process.start` -> `ZygoteProcess.start` (final) -> `LocalSocket.connect("/dev/socket/zygote")` -> `IOException: Permission denied`. BOOT_COMPLETED broadcasts are queued, but app process starts (SystemUI, FallbackHome/settings, bluetooth, phone, GMS, etc.) still fail and get force-stopped; real zygote is unreachable from app UID (`runas_app` has no DAC access to `/dev/socket/zygote`).
- SystemUI/FallbackHome/first frame not implemented yet; normal APK launch still only Silver userland and is not integrated with the probe.
- Non-fatal warnings remain: `Typeface is not fully initialized`, `KeyCharacterMap device -1` (`InputManagerService`/`AppLaunchShortcutManager` thread exception), Ethernet `NetlinkMonitor must be running`, `lmkd`/`lowmemorykiller` connect denied, UWB/thread_network missing services, NetworkStats UID stats WTF, Bluetooth binding-died WTF.

## Next plan
- Run SystemUI in-process against local ServiceManager proxy: separate Looper/classloader, load SystemUI APK, create ContextImpl/Resources from local PMS, start `SystemUIApplication`/`SystemUIService`, stub ActivityThread static calls/permission checks as needed.
- Decide Process.start handling: either a local fake zygote socket server implementing the zygote argument protocol (returns fake pid so starts do not throw) or another bypass for ProcessList; avoid serializing Parcelables over socket RPC.
- Verify WMS/SF window creation and first frame.
- Integrate probe launch/classpath/native lib setup into `NativeRuntime.kt`/`linuxrun` and test normal APK launch on the Realme; verify stay-awake `15` and restricted networking `1`.

## Build note
- Probe sources: `SystemServerProbe.java`, `FakeZygoteProcess.java`, `shadow/src/...`, `shadow/stub/...`.
- Compile stubs (`shadow/stubout`) and shadow classes (`shadow/classes`), javac probe with `--classpath android.jar:shadow/stubout`, then D8 probe classes + `FakeZygoteProcess.class` + shadow Lifecycle classes with `--lib android.jar --lib shadow/stubout` (stub `android.os.ZygoteProcess` must be on `--lib`, not in output dex).
