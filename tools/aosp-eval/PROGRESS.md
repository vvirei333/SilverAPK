# SilverAPK AOSP/SystemServer sandbox probe progress

Date: 2026-12-17/18
Device: Realme ossi `2c0f09d9` only (never HA2C7R5Q / a7c48a2).
Mode: manual app-sandbox probe via `adb -s 2c0f09d9 shell run-as dev.silver.shell sh files/run_probe.sh 95`, using `/system/bin/app_process64`, uid 10367. Normal APK launch is not wired to this probe yet.

## Reached
- SystemServer phases 100, 200, 480, 500, 520, 550, 600.
- Services through MediaCommunicationService, AppCompatOverridesService, HealthConnectManagerService, SensitiveContentProtectionManagerService, VirtualizationSystemService.
- User 0 onStartUser, FallbackHome activity launch attempt, SystemUI start attempts.

## Key fixes in /tmp/aosp-eval (copied here)
- `SystemServerProbe.java`: fake local services, WTF handler, uncaught handler, fake display device injection, font future completion, fake HealthInfo (batteryCapacityLevel=5), local phone/telephony.registry/carrier_config fakes, DB dir redirect, fake FRP.
- `shadow/.../AdbService$Lifecycle.java`: shadow no-op AdbService lifecycle (sandbox lacks /data/misc/adb).
- `silver_aosp_stubs.c` / `libsilver_aosp_stubs.so`: native hooks (matches repo lib).
- `run_probe.sh`: CLASSPATH includes service-appsearch/compos/media-s/healthfitness/virtualization jars.

## Device-side setup needed for probe
- `/data/user/0/dev.silver.shell/files/system_databases/locksettings.db` rows:
  - `migrated_all_users_to_sp_and_bound_keys` = `true` (user 0)
  - `migrated_weaver_disabled_on_unsecured_users` = `true` (user 0)
- fake FRP file `files/fake_frp` size 102400 prepared by probe.

## Current blockers
1. Exact process start failures in sandbox: `com.android.systemui inode == 0 or app uninstalled with keep-data`; need understand availability of zygote/package data dirs for spawned app processes (not a VM/9p issue; this is real Android app sandbox).
2. `AlarmManagerService.getAlarmOperationBundle` NPE: `PendingIntent.isActivity()` on null.
3. Non-fatal: Typeface not initialized (PocketLock/ShutdownActivity), Display brightness permission, KeyCharacterMap device -1, Ethernet NetlinkMonitor.
