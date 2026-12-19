# SilverAPK AOSP/GSI guest — handoff notes (2026-12-18)

## Goal / constraints
- Real crDroid/GSI AOSP stack inside host APK `dev.silver.shell` on Realme `2c0f09d9` (never touch other devices).
- No flashing / fastboot boot / PC QEMU. Thermal guard: if battery >45 °C stop workloads. Preserve `stay_on_while_plugged_in=15`, `restricted_networking_mode=1`. Device dex/art files loaded by `app_process64` must be mode 444.
- Desktop/UI must be real GSI Launcher3 (`Launcher3QuickStep` in-process), NOT old custom desktop (`customDesktopEnabled=false`).
- Reply to user in Russian with real evidence; commit/push intended files to SilverAPK `origin/main`; keep `/tmp/aosp-eval` synced to `tools/aosp-eval`.
- Do not run synthetic adb taps/swipes while the user is actively testing.
- Requirements: loading screen → desktop; perf overlay (fps/RAM/frame ms); collapsible floating toolbar (BACK HOME REC FULL VOL LOCK OFF/BOOT); FULL off = keep guest running in PiP terminal, tap PiP preview to return fullscreen; guest volume (not host); guest nav buttons; app drawer + **launching basic apps**; stability (no hangs); ~60 fps (user accepts ~51–53 peak if stable).

## Where things are
- Probe source (authoritative): `/tmp/aosp-eval/SystemServerProbe.java`; built dex in `ssprobeout/classes.dex`; copied to:
  - `SilverAPK/app/src/main/assets/silver/system_server_probe.dex`
  - `SilverAPK/tools/aosp-eval/system_server_probe.dex` + `SystemServerProbe.java`
- Host Kotlin:
  - `app/src/main/java/dev/silver/shell/HostSurfaceView.kt` — mirror renderer, loading screen, perf overlay, toolbar, lock, OFF fade, PiP/Full callback.
  - `app/src/main/java/dev/silver/shell/MainActivity.kt` — terminal Compose UI + fullscreen Compose branch; PiP card is clickable overlay -> fullscreen.
  - `app/src/main/java/dev/silver/shell/NativeRuntime.kt` — spawns `app_process64 SystemServerProbe`, stages assets, auto-restarts probe on unexpected exit (max 8, backoff 1.5s, resets if ran >20s), clears `sfs/guest-ready` before spawn and on exit.
- Device logs: `/sdcard/Android/data/dev.silver.shell/files/Documents/logs/silver-*.log` (new session per probe start).
- Internal status: `adb -s 2c0f09d9 shell 'run-as dev.silver.shell cat files/root/sfs/host-surface.txt'`, `host-actions.txt`, `guest-ready`, `probe.pid`.

## Build/launch commands
```bash
cd /tmp/aosp-eval
JH=/home/silver/.local/silverapk-toolchain/jdk-21.0.13.1+2
D8=/home/silver/.local/silverapk-toolchain/android-sdk/build-tools/36.0.0/d8
AJ=/home/silver/.local/silverapk-toolchain/android-sdk/platforms/android-36/android.jar
$JH/bin/javac -source 17 -target 17 -classpath "$AJ:shadow/stubout" SystemServerProbe.java FakeZygoteProcess.java VirtualUid.java IBinderWrapper.java SuiClassLoader.java
rm -rf ssprobeout && mkdir ssprobeout
$D8 --min-api 34 --lib "$AJ" --lib shadow/stubout --output ssprobeout SystemServerProbe*.class FakeZygoteProcess.class VirtualUid.class IBinderWrapper.class SuiClassLoader.class shadow/classes/com/android/server/adb/'AdbService$Lifecycle.class' shadow/classes/com/android/server/usb/'UsbService$Lifecycle.class'
REPO="/run/media/silver/New Volume/My Projects/SilverAPK"
cp ssprobeout/classes.dex "$REPO/app/src/main/assets/silver/system_server_probe.dex"
cp ssprobeout/classes.dex "$REPO/tools/aosp-eval/system_server_probe.dex"
cp SystemServerProbe.java "$REPO/tools/aosp-eval/SystemServerProbe.java"
cd "$REPO"; export JAVA_HOME=$JH; export ANDROID_HOME=/home/silver/.local/silverapk-toolchain/android-sdk
./gradlew :app:assembleDebug --offline -q
adb -s 2c0f09d9 install -r app/build/outputs/apk/debug/app-debug.apk
adb -s 2c0f09d9 shell 'settings put global settings_enable_monitor_phantom_procs false; am force-stop dev.silver.shell; am start -n dev.silver.shell/.MainActivity --ez aosp true'
```
- If `shadow/stubout` or `shadow/classes` missing, rebuild from `shadow/stub` / `shadow/src` with javac (`-classpath "$AJ"` then `"$AJ:shadow/stubout"`).
- Boot takes ~60–75 s after launch; wait for `guest-ready` / Launcher in log before judging.

## Bugs found/fixed recently
- `No data directory found for package android` crash on app drawer: fixed by setting `ActivityThread.currentActivityThread().mInitialApplication = launcher app` after `LoadedApk.makeApplication` (in `startLauncherInProcess`). App drawer now renders real GSI apps (AudioFX, Browser, Calculator, Calendar, Camera, Clock, Contacts, Files, Gallery, Game Space, MatLog, Messaging, Music, Phone, Play Store, Recorder, Sandbox, Settings, Treble, Weather).
- Probe was SIGKILL'd (`rc=137`) ~117 s after start in every run, causing "guest hangs": root cause = `android.display` thread dies early from `KeyCharacterMap.load(-1)` -> `UnavailableException` (AppLaunchShortcutManager via InputManagerService), and `wmshell.main` dies from released-Surface NPE; uncaught death of monitored handler thread makes system_server Watchdog kill the process ~60 s later. Fix in `keepGuestAwake()` (10 s handler): calls `com.android.server.Watchdog.getInstance().setAllowRestart(false)` + probe power userActivity/wakeUp. VERIFIED in build57: probe started 18:44:42, log `Watchdog allowRestart=false` 18:45:39, ran past old kill time 18:46:39 until force-stopped 18:46:54 (132 s, still logging HostStatus) — no rc=137. Watchdog now only logs, does not kill probe.
- `ServiceManager` in probe: `activity` proxy swallows `setActivityLocusContext` (was throwing SecurityException in RecentsView `UiThreadHelper`).
- FULL off PiP bug: every new `HostSurfaceView` constructor deleted `sfs/guest-ready`, so PiP preview (and re-entering fullscreen) showed loading/black and looked like guest was off; fixed by removing the `.also { it.delete() }` in `HostSurfaceView` ctor (NativeRuntime clears marker before spawn/on exit instead). PiP preview now shows live guest; tap on preview overlay in `MainActivity` terminal card sets `displayFullscreen=true`. Verify PiP shows live guest and FULL off/on preserves guest.
- Note `SurfaceView` fullscreen HostSurfaceView is destroyed when displayFullscreen=false; probe keeps running in background; PiP HostSurfaceView attaches to same shared display.

## In-progress / key open problem: launching apps
- Real Launcher3 icon taps (even when drawer opens) did not reach `ActivityTaskManager` proxy: tap closed drawer (startActivitySafely state change) but no `ATMS call startActivity` log. Likely deferred launch after state animation or ProxyActivityStarter path; not fully diagnosed.
- Workaround implemented in build 57 (untested at handoff time):
  - `processHostInput` ACTION_UP: if tap on Launcher decor (`dist<40`, `<700ms`, no guest active) calls `tryGuestLaunchOnTap(x,y)`.
  - `findTaggedAppView` traverses Launcher decor children topmost-first using `getLocationOnScreen` and checks view tag class starts with `com.android.launcher3.model.data.` / `shortcuts.` / `widget.` (skips `FolderInfo`).
  - `tagComponentString` extracts `componentName`/`targetComponent`/`intent.component`/`intent.package`/`packageName`; `PKG:` resolved with `IPackageManager.getLaunchIntentForPackage`.
  - `launchGuestActivity(spec, incomingIntent)`: resolves ActivityInfo via probe `IPackageManager`, creates data dirs under `ANDROID_DATA/guest_apps/<pkg>`, sets appInfo dataDir/credential/device dirs, gets LoadedApk via `ActivityThread.getPackageInfoNoCheck`, classloader `SuiClassLoader(apkPath, system)` set into LoadedApk.mClassLoader, `makeApplication`, dp context fix, `app.onCreate()`, sets `mInitialApplication` to guest app while open, creates Activity via `Instrumentation.newActivity`, setTheme, callActivityOnCreate/Start/Resume, adds decor as overlay type 2038 title `GuestApp:<pkg>` with MATCH_PARENT size, posts `repairGuestWindowVisibility(title)` at 400/1200 ms (sets policyVisibility=3, drawState=3, performShowLocked, scheduleAnimationLocked, windowFocusChanged(true)).
  - `chooseHostInputTarget` returns `mirrorFindRootView("GuestApp:")` if guest active. `mirrorZ` default=15 puts GuestApp above Launcher(5) under NotificationShade(20)/StatusBar(30).
  - `closeGuestActivity` calls pause/stop/destroy, removeViewImmediate, restores `mInitialApplication` to launcher app, goes Launcher NORMAL. BACK/HOME/REC close guest first.
  - ATMS proxy intercepts any `startActivity*` method with Intent -> calls `launchGuestActivity` and returns int 0/-1 (never forwards to host ATMS).
- First test of build57 (18:46:09): drawer opened, tap (758,517) found `BubbleTextView tag=AppInfo comp=com.android.calculator2/.Calculator`; `GuestLaunch start` resolved, `Application.onCreate OK pkg=com.android.calculator2 cls=com.android.calculator2.CalculatorApplication`, then failed with `IllegalAccessException` on `ActivityThread.mInstrumentation` (missing setAccessible). FIXED in build58. Build58 user taps on Settings at 18:48:01 reached `GuestLaunch newActivity FAIL java.lang.InstantiationException: com.android.settings.Settings cannot be instantiated`: `.Settings` is an **activity-alias** (crDroid Settings manifest: `<activity-alias name=.Settings targetActivity=com.android.settings.homepage.SettingsHomepageActivity>`). FIXED in build59: `launchGuestActivity` reads `ActivityInfo.targetActivity` via reflection and loads/instantiates the target class. Build59 launched 18:50:29. Retest Calculator + Settings. PiP verified visually in build58: FULL at 18:48:06 -> host-surface size 1144x720 PiP; tapping PiP overlay expanded back to 1240x2772; probe stayed alive. If tag extraction fails, `debugTagFields` logs String/ComponentName/Intent/UserHandle fields of tag; adjust `tagComponentString`. If Activity crash in onCreate, log stack shows why; may need to set `ai.uid=1000` or fix context package info, theme, or choose simpler apps (Calculator first). Also check `launchGuestActivity` `Class<?> appCl2 = (Class<?>) null;` leftover harmless.
- Known risk: `Application.onCreate` for target app may reference its app context `getSystemService` / permissions; probe AMS proxy returns 0 for check*Permission. If app crashes, log tells.

## FPS
- Probe mirror: PixelCopy windows, compose worker, 3 slots, `mirrorPcTick` poll 6 ms, input poll 4 ms, host draw cap 8 ms; observed avg render 2–4 ms, write 5–7 ms, latency ~13–20 ms; peak reported by user 51–53 fps during page swipes (logs show 52.9 fps). FPS target ~60; further ideas: reduce poll to 2–4 ms, 4 slots, optimize `mirrorPcCompose` (avoid full bitmap copy / dirty full tiles), reduce host draw cap/busy poll, ensure Watchdog/handler load low. `mirrorPcTick` has bug: `staleRefresh = now - gMirrorLastCaptureNs >= 480ms` is always false because `gMirrorLastCaptureNs=now` was just set. `perf` overlay measures host draw rate when dirty; fps counter decays to 0 when static (normal).
- Probe `keepGuestAwake` handler runs on main looper every 10 s; cheap.

## Files not yet committed/pushed at handoff time
- `HostSurfaceView.kt`, `MainActivity.kt`, `NativeRuntime.kt`, probe source/dex (asset + tools), `tools/aosp-eval/PROGRESS.md` maybe older uncommitted changes (README, runtime/skernel, other probes) exist — do NOT blindly commit unrelated user/other work; only stage intended files. Check `git status` in `/run/media/silver/New Volume/My Projects/SilverAPK`.
- Last pushed commit: `d530cfc` ("runtime: input routing, boot loader, perf overlay, floating toolbar, phantom killer fix"). Builds 54–57 are uncommitted.

## Testing tips
- `adb -s 2c0f09d9 shell 'input swipe 620 2000 620 600 300'` opens drawer (device 1240x2772); icon grid source coords: columns x≈211/474/758/1030; rows y≈517/877/1237/1597/1957 (Calculator col3,row1; Settings col2,row5). Only test when user not actively touching.
- Check current top host activity: `adb shell "dumpsys activity activities | grep topResumedActivity"` (host app should stay `dev.silver.shell/.MainActivity`; probe must never forward to host ATMS).
- Check probe alive: `adb shell "ps -A -o PID,PPID,RSS,NAME | grep -E 'app_process|silver'"`.
- Host `host-surface.txt` perf `0.0fps` when guest idle is expected; during swipes should be 30–53.
- Thermal: `adb shell 'dumpsys battery | grep temperature'` (tenths °C); last ~37–39 °C.


## 2026-12-18 19:05 update: build60 — main-thread KeyCharacterMap crash / virtual keyboard
- Build59 verified: Calculator launches and receives touches (display changed to 255,557); Settings launched too (`com.android.settings/.Settings` alias -> `com.android.settings.homepage.SettingsHomepageActivity`, `GuestLaunch SUCCESS pkg=com.android.settings`). PiP live preview + tap-to-fullscreen works. Probe survived >132 s (Watchdog allowRestart=false).
- New crash when user opened Messaging at 18:52:28: `SystemServer.main FAIL android.view.KeyCharacterMap$UnavailableException: Could not load key character map for device -1` from `AppCompatDelegateImpl.preparePanel` -> `doInvalidatePanelMenu` posted Runnable on main looper. Because the exception propagates out of `Looper.loop`/`SystemServer.run`, the probe main thread exits and process exits rc=0; NativeRuntime auto-restarts it -> ~2 min reloader screen, user sees "app killed / hang". Same root cause as earlier android.display death (`KeyCharacterMap.load(-1)`).
- Root cause: `KeyCharacterMap.load(-1)` asks `InputManagerGlobal.getInputDevice(-1)`; probe's `InputManagerGlobal.mInputDevices` SparseArray has no key -1 (probe InputManagerService has no virtual keyboard device), so it throws.
- Build60 fix (compiled, 197184 bytes, APK built OK, NOT YET DEVICE-VERIFIED because battery hit 45.7 °C > 45 °C guard and app was force-stopped to cool):
  - Save host ServiceManager into `gHostServiceManager` in `patchServiceManager`.
  - `installVirtualKeyboardFix()` in SystemServerProbe: gets probe `InputManagerGlobal.getInstance()`, ensures `mInputDevices` populated, fetches host `"input"` IInputManager via saved host ServiceManager, tries host `getInputDevice(-1)` then host `getInputDeviceIds()` first device; fallback any probe InputDevice; puts that InputDevice into probe `InputManagerGlobal.mInputDevices` at key -1; tests `KeyCharacterMap.load(-1)`; logs `virtual keyboard fix installed src=... devName=... keyboardType=...`; if device list resets, re-adds on next check. Called at start of `startLauncherInProcess()` and every 10 s in `keepGuestAwake()`; keepalive first delay changed 1000ms -> 100ms.
  - If host `getInputDevice(-1)` returns null, host first id device used; KCM parcel creates valid native pointer in probe process. If that test FAILS, inspector logs reason; then alternative is to call probe `InputManagerGlobal.createVirtualKeyboard` or register a real virtual keyboard via InputManagerService, or fallback custom InputDevice+KeyCharacterMap(0) if getKeyboardType not called.
- Messaging secondary issue: `GuestLaunch Application.onCreate FAIL java.lang.IllegalArgumentException: uid 1000 cannot schedule job in com.android.messaging` (JobScheduler uid/package check), AsyncTask #1/#2 RuntimeException, onResume InvocationTargetException; Activity still created. May need to skip/replace Application or grant job scheduling for guest apps after KCM fixed; verify Messaging/other AppCompat apps no longer crash main.
- Next steps:
  1. Wait for battery < ~42 °C before launching build60.
  2. Install build60, launch, wait ready (~60–75 s), verify log line `virtual keyboard fix installed ...` and `KeyCharacterMap.load(-1)` works. Test opening Messaging (and another AppCompat app) — probe must not exit rc=0. Check `adb logcat -d | grep KeyCharacterMap` not from host fatal.
  3. Test FULL off -> PiP live preview -> tap PiP expands fullscreen again (already worked build58/59).
  4. Consider making main-thread uncaught exceptions non-fatal in general (e.g. wrapper/looper protection or catching), but KCM fix should remove common crash.
  5. Commit/push build60 intended files after verification; keep HANDOFF/PROGRESS in sync to repo `tools/aosp-eval/`.
- Thermal incident: 19:07 MSK battery reached 45.7 °C; force-stopped `dev.silver.shell` (probe) to cool. Do not run synthetic taps/swipes; let device cool first.


## 2026-12-18 19:22 final status (user paused for rest)
- Committed/pushed WIP at f2fa46b (build59). Builds 60-65 changes are committed in the next commit (build65 source+dex; APK built but NOT installed).
- Installed on device at pause: build64 (19:20:21). Probe session `silver-20261218-192022.log`; guest-ready 19:21:24.
- Verified after f2fa46b:
  - build60 virtual keyboard fix works: `virtual keyboard fix installed src=host(-1) devName=Virtual devId=-1 kcm=KeyCharacterMap keyboardType=4` before guest-ready.
  - build61 main-looper resume: new logic in SystemServerProbe main catch; if main-thread uncaught exception occurs, logs `resuming main looper to keep guest OS alive` and continues `Looper.loop()`; probe stays alive instead of rc=0 exit. (Not yet observed in log because build62/64 didn't hit a main-thread crash during tests, but code built.)
  - build62 LauncherState classloader fix + provider callingPackage `android`; Contacts tap no longer blocks/freezes; provider fake in build63/64 returns empty MatrixCursor + Bundle; no Timeout waiting for provider logs after fix.
  - build64 fake Settings provider (`call` + `query` defaults incl. device_provisioned=1) STILL showed blank white Settings screen at 19:21:40 screenshot. Need debug: likely fake `call` parsing wrong (IContentProvider.call args: AttributionSource, String callingPackage, String method, String argKey, Bundle extras; our parser expects String#1=method, String#2=key after first String authority — verify actual method strings GET_global etc), or SettingsHomepageActivity finished due to some other check (adb logcat tag SettingsHomepageActivity may show "Device is not provisioned, exiting Settings" or fragments failed). Also fake holder may fail in ActivityThread.installProvider (see UserInfoController stack at 19:18:22: installProvider line 9064 threw, AsyncTask #1). Add logging to fake provider call/query + `installProvider` exception cause.
  - build65 built but not installed: HostSurfaceView `refreshMirrorFrame` uses `tileBmp.copyPixelsFromBuffer(tb)` directly (no Kotlin per-pixel R/B swap/setPixels); probe MIRROR_PC_SLOT_COUNT=4, mirror poll 4ms, staleRefresh fix. Next: install build65, check colors and fps during screen swipes / in-app animations. If colors inverted, check copyPixelsFromBuffer byte order vs copyPixelsToBuffer (should match RGBA bytes exactly).
- User feedback at pause: "все ладно на отдых" — stop workloads/rest. Battery was ~45°C earlier; user said ignore temperatures for now.
- Next AI steps:
  1. Install build65, verify mirror colors and fps logs (probe Mirror frame fps should rise; host perf overlay during continuous animation should approach 50-60).
  2. Fix Settings blank: inspect fake Settings call/query; ensure `device_provisioned=1`; perhaps use LayerType/real fragments; test Settings and Contacts screenshots.
  3. Add Toast/host message when launchGuestActivity fails (Phone/Browser/Play Store).
  4. Commit/push remaining changes; update HANDOFF/PROGRESS.

## 2026-12-19 — runbook for next agent (latest commits: 54d56a5, fd82eb5)
- DEVICE: Realme `2c0f09d9` is currently DISCONNECTED from adb (only `HA2C7R5Q` Y700 and `a7c48a2` Redmi are visible). NEVER run adb commands against those two. Ask user to reconnect Realme; check `adb devices -l` for `2c0f09d9`.
- Latest code: commit `fd82eb5` (build66 probe + build65 host mirror optimization). APK built at `app/build/outputs/apk/debug/app-debug.apk` (build66). Last version actually installed/verified on Realme was build64.
- Build66 contains unverified fixes:
  1. `makeFakeProviderHolder`: set `ProviderInfo.applicationInfo` (packageName android, uid 1000, sourceDir framework-res.apk). Before this, `ActivityThread.installProvider` / `installProviderAuthoritiesLocked` used `info.applicationInfo.uid` = null -> NPE -> `ContentResolver.acquireProvider` failed -> Settings NameValueCache got null -> `device_provisioned` default 0 -> `SettingsHomepageActivity.onCreate` called `finish()` -> blank white screen. This is the prime suspect fix for blank Settings.
  2. Fake settings provider now logs first 12 calls: `fake call method=... key=... extras=... -> ...` and `fake query settings uri=... proj=... key=... -> ...`. Use these to verify `device_provisioned` returns `"1"`.
- Build65 host mirror: `HostSurfaceView.refreshMirrorFrame` now uses `tileBmp.copyPixelsFromBuffer(tb)` directly (raw RGBA bytes from probe tiles) instead of Kotlin per-pixel R/B swap + `setPixels`; probe `MIRROR_PC_SLOT_COUNT=4`, poll 4 ms, `staleRefresh` bug fixed. NOT visually verified: check colors (no R/B swap) and fps during page swipes/in-app animations.
- Step-by-step when Realme is back:
  1. `adb -s 2c0f09d9 install -r app/build/outputs/apk/debug/app-debug.apk`
  2. `adb -s 2c0f09d9 shell 'settings put global settings_enable_monitor_phantom_procs false; am force-stop dev.silver.shell; am start -n dev.silver.shell/.MainActivity --ez aosp true'`
  3. Wait ~60–75 s; find latest log `ls -t /sdcard/Android/data/dev.silver.shell/files/Documents/logs/silver-*.log | head -1`; verify `virtual keyboard fix installed`, `Watchdog allowRestart=false`, `guest-ready`.
  4. Tap Settings (drawer: swipe up 620,2000→620,600 300ms; Settings icon col2 row5 ≈ x=474,y=1957). Check log for `fake call method=... key=device_provisioned ... -> 1` / `fake query settings ...`; verify `GuestLaunch SUCCESS pkg=com.android.settings`, screenshot shows Settings categories (not white). If still white: grep logcat `adb logcat -d -v time -s ActivityThread SettingsHomepageActivity Settings` for `Unable to get context` / installProvider / "Device is not provisioned"; check if fake call log appears at all (if absent, `ContentResolver.acquireProvider` / `getContentProvider` path not hitting proxy; add logging in proxy `getContentProvider` and check `holder.provider!=null`; check `Binder.allowBlocking(gFakeProviderBinder)` in `installProviderAuthoritiesLocked` doesn't fail with local Binder).
  5. Verify Calculator still opens/taps, Contacts opens without provider timeout/hang (empty list ok), Messaging crash does not kill probe (`resuming main looper` / `resumed main looper caught` in log; probe stays alive), BACK/HOME/REC toolbar buttons work (classloader fix in build62), FULL off PiP live preview + tap expands, VOL guest stream.
  6. Verify build65 mirror: colors correct; probe `Mirror frame ... fps=` and host `host-surface.txt perf=`; compare fps and animations. If colors wrong, inspect `copyPixelsFromBuffer` byte order vs probe `copyPixelsToBuffer` and revert/adjust.
  7. Test stability >3–5 min idle + interactions; probe must not exit (`grep 'probe exited'`).
- Known remaining limitations (do not spend time now, user said "без гуглов"): Play Store (`com.android.vending` FinskyApp config fail/NPE), Browser (`org.lineageos.jelly` WebView blocked in privileged uid 1000 process), Phone (`getVoiceMailNumber READ_PHONE_STATE` via host telephony service). Fake providers return empty cursors so apps show empty data; Settings defaults served via fake call/query.
- Unrelated pre-existing modified files in repo (do NOT commit): README.md, doublecheck_patch.dex, libsilver_aosp_stubs.so, publish_probe.dex, service_probe.dex, sui_patch.dex, runtime/skernel/host_drivers.h, tools/aosp-eval/PublishProbe.java, tools/aosp-eval/ServiceProbe.java.
- Build commands are at top of HANDOFF.md; probe source `/tmp/aosp-eval/SystemServerProbe.java` == repo `tools/aosp-eval/SystemServerProbe.java` (keep synced; dex to both `app/src/main/assets/silver/system_server_probe.dex` and `tools/aosp-eval/system_server_probe.dex`).

## 2026-12-19 (builds 70+) — GPU-direct output + guest apps (commits 1ae4987, 9057ae8, ace2a4f)

**GPU-direct (CPU no longer composes frames).** Host `GpuBridge.kt` creates a container layer
`silver-guest-root` under the Activity window (`ViewRootImpl.mSurfaceControl`, layer -1) and hands it to the
probe: probe broadcasts `dev.silver.shell.GPU_REQUEST` through the HOST AMS (`broadcastIntentWithFeature`,
binder in hidden `Intent.putExtra(String, IBinder)`), host receiver replies via
`IIntentReceiver$Stub.performReceive`. Probe reparents its WMS `DisplayContent.mSurfaceControl` into it
(layerStack 0), scales by `sfs/gpu-rect`, writes `sfs/gpu-active`. Host overlay stays transparent; the GSI
wallpaper is blitted once on the base SurfaceView (`ensureBaseWallpaper`). Device needs
`settings put global hidden_api_policy 1` and host `VMRuntime.setHiddenApiExemptions`.
- `gpuWatchWindows()` (poll loop): for Launcher3 / `GuestApp:<pkg>` logs the visibility chain, force-shows a
  hidden `Leaf`/window (`setVisibleRequested`, `performShowLocked`), fixes ViewRootImpl visibility and clears the
  SF HIDDEN flag on the whole chain (`gpuForceShowChain`) — WMS keeps hiding these token-less overlay windows
  after SystemUI shade transitions. `guest-ready` is now written when the bridge attaches (before: only inside
  the launcher "hidden" repair path → host could sit on "Booting 94%" forever).
- Compile stubs: `shadow/stub/android/app/{Instrumentation,IAppTask}.java` (+ `IIntentReceiver`), compiled into
  `shadow/stubout`; **stubout must precede android.jar on javac classpath** (`/tmp/svdbg/build.sh`).

**Guest apps.** All launched in-process via `launchGuestActivity` (no task/ActivityRecord). Fixed so far:
- Settings white screen = `finish()` because `device_provisioned/user_setup_complete` were 0 for the app
  identity (`ensureProvisioned` writes them via system + `createPackageContext("com.android.settings")`, and
  the fake settings map ignores writes of 0) and because `isTaskRoot()==false` ("Activity has been started,
  finishing"): `forceTaskRoot` proxies `Activity.mWindowControllerCallback`.
- `Activity.mMainThread` is set, `ActivityThread.mInstrumentation` = `GuestInstrumentation`: app
  `startActivity` → `launchGuestActivity` of the target (BACK walks `gGuestBackStack`).
- `finish()` from apps: an `ActivityClientRecord` is registered for our token (guest ATM's `ActivityResultItem`
  no longer kills the main loop). `AppBindData` is bound temporarily (appInfo + LoadedApk) so
  `AppGlobals.getInitialPackage()` is non-null (Files `TaskDescription` icon crash).
- Fake local services: `iphonesubinfo` (Dialer voicemail permission crash). Fake `isms/isub`-like names that do
  not exist on this ROM are skipped (`ISms`, `ISimPhoneBook`, `IEuiccController` not found).
- Verified launching with content: Settings, Clock, Contacts, Messaging, Calculator, Dialer, Files (→ FilesActivity).
- **Still failing:** Calendar/Etar — guest NMS `getNotificationChannels` returns null (`PreferencesHelper`
  record creation tried for all uids; the app's call evidently reaches a different NMS path/instance).
- Known: guest hammers `IBiometricsFingerprint` HAL (hwservicemanager log flood, thousands/s) from the main
  thread; hwservidemanager spam is host-side. Not fixed yet.
- Helper scripts: `/tmp/svdbg/{build.sh,g.sh,cmd.sh,threads.sh}` (`cmd.sh tree|launch|back|home|dump|...`).

### Follow-up 2026-12-19 04:45–05:05 (commits 1ffc2f5, 22a4338, 0f83899)
- Calendar fixed: `installNullSafeWrapper("notification", "android.app.INotificationManager")` at boot (null
  `ParceledListSlice` → empty) + `NotificationManager.sService` cache cleared. Reusable for other services.
- Biometric storm: `stopBiometricLoops()` quits Fingerprint/Face handler threads; `installHwServiceFilter()`
  blocks `*biometrics*` lookups via the Java hwservicemanager. **The hwservicemanager flood (~2000 lines/s)
  still continues** — the requester uses libhwbinder directly and was not identified.
- Host → guest settings: host writes `sfs/host-settings.txt` (`table;key=value` + `config;fontScale/night`),
  probe `applyHostSettings()` puts values into the fake settings map and `applyGuestConfiguration()` applies
  font scale / night mode to launcher, SystemUI and guest-app resources.
- Perf overlay shows vsync rate when nothing is drawn (drawn-frame count still in `sfs/guest-fps`).
- Guest commands BACK / RECENTS / HOME verified via `cmd.sh` (state transitions logged); on-screen buttons
  not clicked by hand after these changes.


## 2026-12-19 05:50 — two-window UI + Guest Settings (latest)
- Recents has TWO SilverAPK tasks: MainActivity = control (runtime terminal + log + AOSP Start/Stop + PiP live preview + "Settings" button), GuestActivity = full-screen guest window (label "WerewolfOS Guest", exported=true, singleTask, taskAffinity dev.silver.shell.guest). Start AOSP or tapping PiP opens GuestActivity; FULL inside GuestActivity returns to control window (PiP).
- GPU direct follows the visible host view: `GpuBridge.activate()`/`deactivate()` + `GpuBridge.isActive(view)`; probe consumes `files/root/sfs/gpu-reset` in its 150 ms poll loop and re-requests a container; only active HostSurfaceView writes `gpu-rect`. Verified switching control<->guest twice, rect 48 1332 1144 720 (PiP) <-> 0 0 1240 2772 (full), guest not scaled small.
- Guest settings live in a separate in-app screen (MainActivity top bar Settings / extra `--ez settings true` onNewIntent): Internet from host, Bluetooth in guest, RAM limit (Auto/1/1.5/2/3/4 GB -> `-Xmx<MB>m` on next AOSP start), Guest console command field.
- Internet toggle needs `adb shell pm grant dev.silver.shell android.permission.WRITE_SECURE_SETTINGS` after a fresh install (permission declared in manifest; retained across install -r). It writes host global `restricted_networking_mode` 0/1. Reading that key in the app throws SecurityException (@hide, S+), so UI state is persisted in SharedPreferences `guest_settings` and putInt result is checked. Default OFF = restricted_networking_mode=1. With ON, probe `nettest example.com:443` -> DNS resolves + TCP connect OK; with OFF -> UnknownHostException. Probe reads `files/root/sfs/guest-settings.txt` every slow poll (internet=1 -> wifi_on/mobile_data=1, airplane_mode_on=0; bluetooth -> bluetooth_on; other keys -> gFakeSettings). `GuestSettings.write(context)` rewrites it.
- Verified: Messaging real JobScheduler overwrite fixed (fake kept), 16-launch app run all SUCCESS; internet toggle verified both directions; stay_on_while_plugged_in=15 preserved. restricted_networking_mode left at 1 (toggle OFF).
- `files/root/sfs/host-debug.txt` may contain old debug lines from internet-toggle debugging; no longer written except nothing (logging removed from screen).


## 2026-12-19 06:23 — latest status after CPU/clipboard/boot-race fixes
- Commit after eaefea1 adds probe-only changes (rebuild via /tmp/svdbg/build.sh).
- HOST-ONLY fingerprint storm: `IBiometricsFingerprint` flood (~5.5k/s, host hwservicemanager 48% CPU + host system_server FingerprintHandler thread) continues with SilverAPK force-stopped; it is a host crDroid GSI bug (host system_server pid 3393 thread `FingerprintHand...`), NOT the guest/probe. Do not spend time stopping guest biometric threads.
- Probe CPU idle: background `silver-input-poll` (6 ms; post to main only on events), background `silver-gpu-poll` (1 s stats + posted main listener scan, no Choreographer frame callbacks; guest-fps `vsyncFps=60 ms=16 draws=<delta>`), guest-cmd poll 250 ms, host status poll 1000 ms, gpu-rect cached by mtime/size, ThreadGroup.enumerate in stopBiometricLoops, reflection caches. Idle: main ~3%/core, total probe ~10%/core (was 15-37%).
- `wrapClipboardService`: permissive in-memory IClipboard registered on addService("clipboard"), ClipboardManager.sService cleared. Fixes Calculator READ_CLIPBOARD SecurityException in onAttachedToWindow (which aborted first traversal and left an empty desktop when launched early).
- Guest launch deferral: launchGuestActivity queues until Launcher3 model loaded (>=1.2 s after resume + LauncherModel.isModelLoaded(); 10 s fallback; 400 ms retries). Verified early launch during Launcher3 start: `GuestLaunch deferred ...` -> `deferred -> now starting` -> SUCCESS with Calculator UI visible.
- GPU-watch: Launcher3 policy repair skipped while notification shade expanded (`isShadeExpanded()`), interval 500 ms.
- 16-launch stress: 16/16 SUCCESS, probe alive. Non-fatal boot errors remain: EthernetServiceThread NetlinkMonitor, android.display KeyCharacterMap(-1) (early fix still ~1.1 s late), wmshell.main released Surface NPE. Non-fatal main-looper restarts: Documentsui LauncherActivity triggers handleLaunchActivity NPE in guest ATMS; Dialer/Calendar 2nd round `connection is null`.


## 2026-12-19 06:44 — Jelly/WebView fix
- Manifest adds `<queries>` for com.android.webview, com.google.android.webview, com.android.chrome, org.lineageos.jelly, com.android.browser (needed for host PM visibility).
- Probe: `wrapWebViewUpdateService` (addService "webviewupdate") answers waitForAndGetProvider with PackageInfo of com.android.webview fetched under VirtualUid 1000 (flags 0x24c0 for legacy signatures); `installWebViewBypass` before Jelly/Browser/Firefox Application.onCreate creates WebView provider via WebViewFactory.getProviderClass() + create(WebViewDelegate) under VirtualUid 1000 and puts it into `WebViewFactory.sProviderInstance` (later getProvider returns it before the privileged-uid check).
- Verified Jelly launches and renders UI at 60fps; typing URL/page load not yet tested.
- Reflection caches etc from commit 7910cc4; probe builds after that: WebView wrapper + flags only.


## 2026-12-19 06:57 — startActivities ATMS fix + openurl
- ATMS wrapper now intercepts every `startActivit*` (including `startActivities` with Intent[]); fixes Documentsui LauncherActivity NPE in ActivityThread.handleLaunchActivity (was bypassing interception and causing `resuming main looper`). Verified Documentsui no longer restarts main looper.
- Guest cmd `openurl <url>` opens ACTION_VIEW intent via guest resolver. Jelly receives it and shows search screen, but page content still not rendered in WebView (blank) — further WebView rendering/network debugging needed.
- Still open: Dialer/Calendar second-round `connection is null` (framework `bindServiceCommon` NPE) caught by main-looper resume.


## 2026-12-19 06:58 — CORRECTION on Documentsui
- `startActivit*` ATMS interception (commit 95c1da5) did NOT eliminate the Documentsui NPE: stress shows `resumed main looper caught NullPointerException PackageItemInfo.packageName ... ActivityThread.handleLaunchActivity` on each Documentsui launch, caught by the resume loop; FilesActivity opens fine. Still an open non-fatal issue.
- Jelly WebView content stays blank even with internet allowed (Chromium logs `BIND_EXTERNAL_SERVICE failed, calling package not owned` in Chrome_ProcessLauncherThread). Jelly UI opens only.
- All 16 app launches SUCCESS on 95c1da5; probe alive; Dialer `connection is null` and Calendar 2nd-round `connection is null` remain non-fatal.


## 2026-12-19 07:23 — main-looper stability fixed
- `GuestInstrumentation.execStartActivity` now returns `null` (was ActivityResult(0,null) which triggered ActivityThread.sendActivityResult ClientTransaction on synthetic token → handleLaunchActivity NPE).
- Synthetic ActivityClientRecord now has activityInfo/intent/packageInfo; ATMS proxy wraps `getActivityClientController()` with `IActivityClientController` proxy that returns defaults for activity*/finish*/PiP/rotation calls on synthetic tokens; AMS proxy intercepts startActivit* and returns true for `refContentProvider`/false for `decContentProvider` (fake providers have null ContentProviderConnection; fixes Dialer/Calendar `connection is null` NPE).
- Verified build 07:20: stress SUCCESS=21 FAIL=0 MAINFAIL=0, no resumed-main-looper exceptions; Dialer first launch, Calendar 2nd launch, Documentsui clean.


## 2026-12-19 07:59 — latest fixes (read this first)
- Shade flash fix: never skip repairs while shade open; fast 45 ms shade watcher (`startShadeFastWatch`) + `scheduleShadeCloseWatch` force `gpuWatchWindows()`; polBad repairs correct title. Verified repair <=225ms after DirectExpand, 85ms after DirectCollapse.
- App animations: GuestApp window TRANSLUCENT, alpha 0/scale 0.86, animator starts when window has surface (`scheduleGuestAppearWatch` 20 ms), 280 ms DecelerateInterpolator; close 200 ms fade/scale with immediate Launcher repair; logs `GuestLaunch anim-in start/done`.
- Dark mode: forced night=1 / ui_night_mode=2 via `applyGuestConfiguration` global (`ActivityThread.applyConfigurationToResources`) + per app after creation; fixes Launcher drawer black text; test app night=32.
- Guest internet: `wrapConnectivityService` returns fake validated Wi-Fi network/caps/linkprops when `guest-settings.txt` internet=1 (`gGuestInternetEnabled`). Verified with AospTest: connectivity validated=true + network OK. Host restricted_networking_mode must be 0 (host Settings toggle) for actual sockets.
- Vulkan: Java hooks alone are NOT enough for libhwui (native property_get). `adb shell setprop debug.hwui.renderer skiavk` IS set on Realme right now; verified both host and probe load `/vendor/lib64/hw/vulkan.adreno.so` and test animation ~59 fps; property is not persistent across reboot. Host `HwuiHook` lib and probe stub Java property hook still installed for Java-side queries.
- Host-installed APK support: host PMS fallback in launchGuestActivity + wrapPackageService; manifest `<queries>` has com.silver.aosptest + MAIN/LAUNCHER intent.
- Test APK: `tools/aosp-test/AospTest.apk` installed on host (`adb install -r`), launched in guest with `launch com.silver.aosptest/.MainActivity`. Auto-runs tests; 60 fps animation; buttons Second act/WebView/Clipboard/Network/Sound. WebView constructor currently NPE String.length null for host-installed APK; Jelly WebView provider creation works (native provider installed) but page render not verified. ToneGenerator Init failed, notify invalid pkg for host-installed test pkg.
