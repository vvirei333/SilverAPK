# SilverAPK AOSP/SystemServer sandbox probe progress

Date: 2026-12-18
Device: Realme ossi `2c0f09d9` only (never HA2C7R5Q / a7c48a2).
Mode: manual app-sandbox probe via `adb -s 2c0f09d9 shell run-as dev.silver.shell sh files/run_probe.sh 95`, using `/system/bin/app_process64`, uid 10367, SELinux `u:r:runas_app`. Normal APK launch is not wired to this probe yet.

## Reached
- SystemServer phases 100, 200, 480, 500, 520, 550, 600.
- Services through MediaCommunicationService, AppCompatOverridesService, HealthConnectManagerService, SensitiveContentProtectionManagerService, VirtualizationSystemService.
- SystemServer stays alive entire 95s timeout run (`rc=137`, no fatal main-loop exception) after fixes below.
- User 0 onStartUser, FallbackHome activity launch attempt, SystemUI start attempts.

## Closed blockers
- `AdbService$Lifecycle` failure: shadow no-op Lifecycle in probe dex.
- LockSettings SyntheticPassword keystore migration: pre-seed `files/system_databases/locksettings.db` rows `migrated_all_users_to_sp_and_bound_keys=true`, `migrated_weaver_disabled_on_unsecured_users=true`.
- BatteryService shutdown: fake HealthInfo `batteryCapacityLevel=5`.
- PackageManager `inode == 0 or app uninstalled with keep-data`: patch all `PackageSetting.mUserStates[*].mCeDataInode=1` when `package` service is published in local ServiceManager proxy (425 packages).
- AlarmManagerService NPE on null `PendingIntent`: AlarmMonitor removes listener-only alarms with `operation=null` from `mAlarmStore.mAlarms` (TIME_TICK, AutomaticOnOffKeepaliveTracker, WriteBufferAlarm).
- Test `app_process64` abort: test dex files loaded by app_process64 under app UID must be mode 444; run_probe.sh now chmods own dex files 444.
- `ServiceManager.addService` from app UID: rejected by framework with `SecurityException: App UIDs cannot add services.` (not SELinux). Real servicemanager bridge is closed; local services exist only in-process.
- No AVC denials for addService/connectLocal seen in logcat auditd; zygote connect fails with `java.io.IOException: Permission denied` (DAC `/dev/socket/zygote` likely 660 root:system; `runas_app` has no permission; `ls -lZ /dev/socket/zygote` itself denied even from shell).

## Current blocker
- `ActivityManager`/`ProcessList` calls `Process.start` -> `ZygoteProcess.startViaZygote` -> `LocalSocket.connect("/dev/socket/zygote")` -> `IOException: Permission denied`. No app processes can be started through real zygote: SystemUI, FallbackHome/settings, bluetooth, phone, WebViewLoader, networkstack, etc.
- SystemServer stops progressing after phase 600 (waiting on SystemUI/Home process starts); no phase 1000 / BOOT_COMPLETED.
- Real servicemanager cannot be used as a parent-child bridge because app UIDs cannot add services, and local AMS/PMS/WMS only exist in the in-process ServiceManager proxy.

## Next plan
- Hook/avoid `Process.start`/zygote for phase 1000 (fake ProcessRecord success or call startBootPhase(PHASE_BOOT_COMPLETED)).
- Run SystemUI in-process: separate thread with Looper, load SystemUI APK via PathClassLoader/LoadedApk, create ContextImpl/Resources from local PMS, instantiate SystemUIApplication/SystemUIService, stub ActivityThread static calls if needed; local ServiceManager proxy returns local AMS/PMS/WMS.
- Verify WMS/SF window creation.
