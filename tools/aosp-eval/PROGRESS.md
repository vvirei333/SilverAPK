# SilverAPK AOSP/SystemServer sandbox probe progress

Date: 2026-12-18
Device: Realme ossi `2c0f09d9` only (never HA2C7R5Q / a7c48a2).
Mode: manual app-sandbox probe via `adb -s 2c0f09d9 shell run-as dev.silver.shell sh files/run_probe.sh 75`, using `/system/bin/app_process64`, uid 10367, SELinux `u:r:runas_app`. Normal APK launch is not wired to this probe yet.

## Reached
- SystemServer phases 100, 200, 480, 500, 520, 550, 600 and **1000**.
- All core services through `VirtualizationSystemService` start; phase-1000 `onBootPhase` completes for every remaining service.
- `ActivityManagerService.finishBooting()` **returns OK**: `bootAnimationComplete()`, fake `ZygoteProcess.bootCompleted()`, `VMRuntime.bootCompleted()`, storage checkpoint, `startBootPhase(1000)`, on-hold process replay, boot property writes (intercepted, real device props untouched), and BOOT_COMPLETED broadcasts.
- Real SystemUI APK loaded in-process with a `SuiClassLoader` (SystemUI dex + `lineageos.*` + patched `HandlerExecutor`):
  - `SUI-cs done started=179 remaining=0 passes=3`, `SystemUI startup complete`.
  - Core startables STARTED: `CentralSurfaces`, `ShadeController`, `ShadeStartable`, `StatusBarStartable`, `KeyguardViewConfigurator`, `SceneContainerStartable`, `WMShell`, `SystemActions`, `CommandQueueInitializer`, etc.
- **First frame reached for in-process SystemUI**: local WMS has 5 windows (`StatusBar`, `NotificationShade`, `ScreenDecorOverlay`, `ScreenDecorOverlayBottom`, `ShellDropTarget`); `StatusBar` is VISIBLE, `mHasSurface=true`, `SurfaceControl.isValid()=true`, `ViewRootImpl.mFirstFramePresentedTimeNs` set, BLAST buffers allocated in SurfaceFlinger (`VRI[StatusBar]#0`, 1240x84), and SurfaceFlinger layer tree contains our process's own layers under `Display 0 name="Built-in Screen"` (pid=10367, uid=10367), including `WindowToken{... type=2000}` -> `StatusBar` and `type=2040` -> `NotificationShade`. `NotificationShade`/`ScreenDecor*` are currently hidden/INVISIBLE after initial layout (shade closed / keyguard hidden).
- Probe stays alive through the timeout run (`rc=137`, no fatal main-loop exception).

## Closed blockers
- `AdbService$Lifecycle` / `UsbService$Lifecycle` failures: shadow no-op Lifecycles; fake local `usb` service.
- LockSettings SyntheticPassword keystore migration: pre-seed `files/system_databases/locksettings.db` rows.
- BatteryService shutdown: fake HealthInfo `batteryCapacityLevel=5`.
- PackageManager `inode == 0`: patch `PackageSetting.mUserStates[*].mCeDataInode=1` on local `package` service publish.
- AlarmManagerService NPE on null `PendingIntent`: AlarmMonitor removes listener-only alarms with `operation=null`.
- DEX files loaded by `app_process64` under app UID must be mode `444`; `run_probe.sh` chmods probe/patch dex files.
- `ServiceManager.addService` from app UID is rejected; local ServiceManager proxy returns app-local wrappers.
- `finishBooting()` zygote hook: `FakeZygoteProcess` via reflection; `GpuService` Looper handled by BootCompleter.
- SystemUI permission / package UID mismatches while running with virtual calling uid 1000 and package uid 10289:
  - `appops` (`checkPackage -> 0`), `package` (`getPackagesForUid(1000)` includes `com.android.systemui`, `getPackageUid -> 1000`), permissive `activity` `check*Permission`, `getContentProvider` package fallback for SystemUI.
  - `media_projection` (`getActiveProjectionInfo -> null`, `hasProjectionPermission -> true`, `addCallback -> null`).
  - `notification` wrapper (`shouldHideSilentStatusIcons`/`getPrivateNotificationsAllowed -> false`, returns defaults on SystemUI `SecurityException`) so `NotificationListener` does not crash main.
  - `accessibility` wrapper swallows `setPictureInPictureActionReplacingConnection` (and `MODIFY_ACCESSIBILITY_DATA` denials), resets `AccessibilityManager.sInstance`; prevents `wmshell.main` crash during `PipInputConsumer`.
- `DisplayManagerService$LocalService.getDisplayIdToMirror` NPE during layout: fake `LogicalDisplay` re-injected with restored `mInfo`/`mBaseDisplayInfo`/`mOverrideDisplayInfo`, `mPrimaryDisplayDevice`, and `mPrimaryDisplayDeviceInfo` from pristine copies.
- Dagger `DoubleCheck` reentrant scoped providers: patched in separate `doublecheck_patch.dex` (parent of `SuiClassLoader`), tolerates reentrant scoped providers (e.g. `BiometricSettingsRepositoryImpl`).
- `lineageos.app.LineageGlobalActions` loader split: `SuiClassLoader` defines `lineageos.*` in SystemUI's loader, fixing `IllegalAccessError` / `GlobalActionsComponent`.
- Fonts: `SystemFonts.getSystemPreinstalledFontConfigFromLegacyXml()` + `buildSystemFallback` + `buildSystemTypefaces` + `Typeface.setSystemFontMap` (292 entries).
- **WMShell `StageCoordinator` reentrancy crash during layout** (`mStatusBarHider` null because `SplitScreenController.onInit` -> `createRootTask` ran WMS layout synchronously in-process and `HandlerExecutor.execute` ran `TaskOrganizer` callbacks inline before `onInit` finished): added `sui_patch.dex` overriding `com.android.wm.shell.common.HandlerExecutor` to always `Handler.post()` `android.window.TaskOrganizer*` runnables. WindowManager layout WTF gone; windows complete layout and draw.

## Current blockers
- Local WMS display layer is an extra/offscreen `Display 0 name="Built-in Screen"` layer owned by uid 10367; physical SurfaceFlinger output still composites the real system_server/UI display. In-process SystemUI first frame is presented into the local WMS/SF layers but not physically visible over the host UI yet. Attaching to the physical display will need a permitted path (e.g. host-provided surface/display token or overlay) since uid 10367 cannot use privileged SF display APIs.
- `wmshell.main` dies later on `NullPointerException: mNativeObject of Surface(name=<released>) ...` in `StageCoordinator` sync transaction callback (released task leash); non-fatal to main UI thread but kills WMShell handler thread.
- `SysUiBg` dies on `MediaSessionService.enforcePackageName` (`com.android.systemui` uid 1000 vs package uid 10289); non-fatal but should be wrapped.
- `AxPlatformServiceImpl` fails `TETHER_PRIVILEGED`/`WRITE_SETTINGS`; `PowerUI` NPE (`hashCode` on null) remains.
- `android.display` thread dies at `KeyCharacterMap.load(-1)` (`AppLaunchShortcutManager`), affecting input; `EthernetServiceThread` `NetlinkMonitor must be running`.
- `Process.start` -> real zygote socket still `IOException: Permission denied`, so separate app processes (launcher, settings, bluetooth, phone, etc.) still fail and are force-stopped.
- Normal APK launch (`NativeRuntime.kt`/`linuxrun`) still only runs Silver userland and is not integrated with the probe/SystemUI stack.

## Next plan
- Integrate probe launch/classpath/patched dex files/native `libsilver_aosp_stubs.so` and `sui_patch.dex` deployment into `NativeRuntime.kt`/`linuxrun`; test normal APK launch on the Realme; verify stay-awake `15` and `restricted_networking_mode=1`.
- Decide how to surface local WMS output on the physical display / host surface (or replace host UI path) within app UID limits.
- Fix remaining non-fatal thread crashes (`wmshell.main` released leash, `SysUiBg` media session package mismatch, `android.display` KCM, `PowerUI`, `AxPlatformServiceImpl`).
- Continue zygote/process-start strategy (fake zygote socket/protocol or bypass) if other app processes are needed for full crDroid UI.

## Build note
- Probe sources: `SystemServerProbe.java`, `FakeZygoteProcess.java`, `VirtualUid.java`, `IBinderWrapper.java`, `SuiClassLoader.java`, `shadow/src/...`, `shadow/stub/...`.
- Compile stubs (`shadow/stubout`) and shadow classes (`shadow/classes`), javac probe with `--classpath android.jar:shadow/stubout`, then D8 probe classes + `FakeZygoteProcess.class` + `VirtualUid.class` + `IBinderWrapper.class` + `SuiClassLoader.class` + shadow Lifecycle classes with `--lib android.jar --lib shadow/stubout` (stub `android.os.ZygoteProcess` must be on `--lib`, not in output dex).
- Native hooks: `silver_aosp_stubs.c` -> `libsilver_aosp_stubs.so` (NDK clang; deploy to app `files/` and `app/src/main/jniLibs/arm64-v8a/`); devices use `PROBE_STUB_LIB=$PWD/libsilver_aosp_stubs.so`.
- Patch dexes:
  - `doublecheck_patch.dex` from `patch/src/dagger/internal/DoubleCheck.java` (loaded as parent of `SuiClassLoader`).
  - `sui_patch.dex` from `sui_patch_src/com/android/wm/shell/common/HandlerExecutor.java` + stub `ShellExecutor.java` at compile time; only `HandlerExecutor.class` is dexed and placed first in `SuiClassLoader` dexPath; `SuiClassLoader.loadClass` special-cases `lineageos.*` and `com.android.wm.shell.common.HandlerExecutor`.
