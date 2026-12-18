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
- `SysUiBg` MediaSession package mismatch: wrapped local `media_session` (`ISessionManager`) service to return defaults on `packageName does not belong` / SystemUI uid errors. Diagnostics in probe: binder `IPackageManager` wrapper returns `getPackageUid(com.android.systemui,0,0)=1000` and `getPackagesForUid(1000)` includes `com.android.systemui`, but local `PackageManagerInternal.getPackageUid(systemui,0,0)=10289` (real PMS); `getPackagesForUid(1000)` on binder includes systemui, `(10367)=null`, `(10289)=[com.android.systemui]`.
- **WMShell `StageCoordinator` reentrancy crash during layout** (`mStatusBarHider` null because `SplitScreenController.onInit` -> `createRootTask` ran WMS layout synchronously in-process and `HandlerExecutor.execute` ran `TaskOrganizer` callbacks inline before `onInit` finished): added `sui_patch.dex` overriding `com.android.wm.shell.common.HandlerExecutor` to always `Handler.post()` `android.window.TaskOrganizer*` runnables. WindowManager layout WTF gone; windows complete layout and draw.

## Current blockers
- Local WMS display layer is an extra/offscreen `Display 0 name="Built-in Screen"` layer owned by uid 10367; physical SurfaceFlinger output still composites the real system_server/UI display. In-process SystemUI first frame is presented into the local WMS/SF layers but not physically visible over the host UI yet. Attaching to the physical display will need a permitted path (e.g. host-provided surface/display token or overlay) since uid 10367 cannot use privileged SF display APIs.
- `wmshell.main` released SurfaceControl NPE in `SyncTransactionQueue$SyncCallback` (`StageCoordinator$$ExternalSyntheticLambda1.runWithTransaction` -> `SurfaceControl$Transaction.setPosition` on released leash): `HandlerExecutor.execute` now catches this specific callback, clears stale `mRunnables`, closes transaction, and sends next queued `SyncCallback`; no more `UNCAUGHT in wmshell.main`, log shows `HandlerExecutor recovered SyncTransactionQueue (queue=1)`.
- `AxPlatformServiceImpl` fails `TETHER_PRIVILEGED`/`WRITE_SETTINGS` at `TetheringManager.isTetheringSupported`; `PowerUI` NPE in `PowerManagerService.getLastShutdownReasonInternal` (`hashCode` on null).
- `android.display` thread dies at `KeyCharacterMap.load(-1)` (`AppLaunchShortcutManager`), affecting input; `EthernetServiceThread` `NetlinkMonitor must be running`.
- `Process.start` -> real zygote socket still `IOException: Permission denied`, so separate app processes (launcher, settings, bluetooth, phone, etc.) still fail and are force-stopped.
- Experiment A (host layer redirect): called `Transaction.setLayerStack(sc,0)`, `setLayer(sc,0x7fffffff)`, `setPosition(sc,0,0)` on WMS window layers (StatusBar, NotificationShade, ScreenDecorOverlay/Bottom) and their ViewRootImpl SurfaceControls at t+0.5s/t+1.5s. Result: layers detach from our offscreen display container to ROOT/Offscreen Hierarchy, NOT under host physical display; no other layers in HWC list; screencap shows only host SystemUI. No new Permission Denial from SurfaceFlinger.
- Experiment B (display surface): `DisplayControl.getPhysicalDisplayIds()` returns `[4630946336619243650]` but `getPhysicalDisplayToken(id)` returns `null` for uid 10367. `DisplayContent` in this ROM has no `mDisplayToken`; `DisplayContent.mSurfaceControl` is just a WMS container layer (`Display 0 name="Built-in Screen"#...`) created via `makeSurfaceBuilder().setContainerLayer()...` with `setLayerStack(mSurfaceControl, mDisplayId)`. A standalone `SurfaceControl.Builder` layer `silver-host-overlay` with layerStack 0 also lands in Offscreen Hierarchy (root), not composited on physical display.
- Note: device `files/local_bootstrap_stubs.dex` was overwritten (only ActivityTaskManagerInternalStub, missing `silver.stub.FakeDisplayDevice`), causing boot phase 500 NPE; rebuilt from `stubout` with both classes.
- Shared-memory mirror prototype implemented: `files/root/dev/display` extended to 15,024,128 bytes; legacy region (`0..0x100000`, input/cmd/audio/legacy pixels) preserved; mirror header at `0x100000` (`magic=0x534D4952`, version, w=1240, h=2772, tileH=64, tileCount=44, frameSeq, timestamp, 44 tileSeq at `0x100040`), tile data at `0x102000` with seqlock per 64-row tile (`stride=317440`). `HostSurfaceView` maps full file, reads only changed tiles into 44 ARGB tile bitmaps, draws via `lockHardwareCanvas()`, and redraws only on dirty tile/frame/touch; `NativeRuntime` no longer truncates display file to 1 MB.
- Probe mirror renderer uses `PixelCopy.request(ViewRootImpl.mSurface, tileBitmap)` per visible WMS window (works for Compose status bar; software `View.draw` on Compose went blank), composites in z-order into 1240x2772 bitmap, writes tiles with per-tile seqlock; runs 4 fps. PixelCopy latency ~25-50 ms steady; probe log `Mirror frame=... visible=1 nonBlack=18606 renderMs=~20-25 writeMs=~2`; Activity status file shows `mirror=1240x2772 f=... mirrorFrames=...`.
- Fullscreen immersive Activity mode added: `MainActivity` accepts `--ez display_fullscreen true` (also "Fullscreen display" button), hides system bars with `WindowInsetsControllerCompat` + `BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE`, cutout `ALWAYS`; `HostSurfaceView` fills `fillMaxSize`.
- Natural local SystemUI status bar content is mostly hidden in probe state (only BatteryStatusEventComposeChip drawn; status bar Clock/icon containers are GONE/alpha 0 because SystemUI state/command initialization not complete). For the prototype, probe force-shows targeted status bar views (`PhoneStatusBarView` containers + Clock/icon containers/BatteryMeterView, skipping debug/chip/keyguard views); Activity full-screen screenshot (`/tmp/aosp-eval/mirror16.png`) shows probe-rendered clock/chip inside Activity SurfaceView. Forcing NotificationShade visible produces a surface and captures view content, but QS Compose content remains hidden until real shade expansion state is wired; next step is wiring shade expansion / status bar state properly.
- Activity CPU after dirty-redraw optimization: `dev.silver.shell` ~10% in `top` (probe `app_process64` ~18% during active 4 fps mirror; note probe still during SystemUI startup). `NativeRuntime` staging check: probe logs `local_bootstrap FakeDisplayDevice present`.
- Local WMS/SF display is offscreen (`Display 0 name="Built-in Screen"` owned by uid 10367 in SF offscreen hierarchy); `dumpsys display` on host shows only real display 0. Plan: render into Activity `SurfaceView` (either transferred Surface + `SurfaceControl.setDisplaySurface`, or existing shared-memory `root/dev/display` bridge + `HostSurfaceView`).
- Normal APK launch (`NativeRuntime.kt`/`linuxrun`) still only runs Silver userland and is not integrated with the probe/SystemUI stack.
- `libsilver_aosp_stubs.so` already has 16 KB page alignment (`p_align 0x4000` on all LOAD segments).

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
