# WerewolfOS GSI guest architecture

## Direction

Use iDroid as a design reference for the boundaries around a guest OS: a small Android front end, a persistent guest supervisor, explicit input/display/network/audio bridges, and a guest root that survives the UI moving to the background. Do not copy iDroid's XNU-specific kernel, firmware loader, or Apple frameworks. Our guest is Android userspace and crDroid GSI.

iDroid's key architectural property is that guest processes have guest-owned kernel state and communicate with the app through narrow host links. WerewolfOS already has a native `skernel`, a shared-memory display/input channel, and a GPU bridge, but those pieces currently belong to the Silver microkernel runtime. The GSI path instead starts Android's framework in an `app_process64` helper in the Android app sandbox. Its `SystemServerProbe` replaces parts of `ServiceManager`, starts framework components in-process, and presents Launcher3/apps as tokenless overlay windows. It is a useful bring-up scaffold, but it is not an isolated Android OS runtime.

## Target shape

1. **APK shell:** setup, permission/status UI, lifecycle, orientation, full-screen input, and guest start/stop. The shell should not own framework internals.
2. **Guest supervisor:** a persistent native/Java helper process owns the GSI root, package state, framework lifecycle, logs, and restart policy. UI pause/background must not accidentally destroy or restart guest services.
3. **Guest service boundary:** define explicit adapters for Activity/task lifecycle, package/app identity, settings/content providers, Wi-Fi/connectivity, input method, audio, notifications, and power. Each adapter declares which calls are guest-native, backed by host hardware, or unsupported. Avoid fake values that imply functionality that is absent.
4. **Display/input:** deliver guest surfaces into one host-owned surface with frame pacing; route touch/key events with correct focus and IME target tokens. Avoid per-Activity overlay windows and synthetic Activity lifecycle where possible.
5. **Hardware bridges:** share host network through a real socket/network bridge; use the host keyboard/IME and audio devices through narrow APIs. A guest Wi-Fi tile must operate the host radio or be marked unavailable; a fake `wifi_on` value is not a Wi-Fi stack.
6. **Compatibility layer:** retain a small, versioned Android API shim only where app sandbox restrictions block required kernel interfaces. Keep framework code and shim diagnostics in separate modules so service failures can be isolated.

## Migration from the current bring-up scaffold

- First make the current launch surface usable: real focus/IME, guest Activity finish/back stack, network picker handoff, and no UI-triggered guest restart.
- Then inventory each service registered by `SystemServerProbe` and classify it as real guest service, host-backed adapter, deliberate stub, or unsupported. Add a boot report to the shell rather than silently returning null/defaults.
- Move the long-lived framework bootstrap out of `MainActivity`/UI lifecycle into a supervisor with a narrow command/status protocol. Keep the existing shared-memory display path during this step.
- Replace synthetic overlay Activity handling with a task/window model that preserves task tokens, results, focus, and IME ownership. The current window manager can remain the compositor while Activity/task ownership is migrated.
- Add service adapters incrementally and prove each with a small end-to-end app: text entry, network access, Activity result/Done, audio, notification, and process restart.
- Only after these contracts are stable, decide whether the GSI framework should run in a stronger namespace/container or another isolated Android runtime. Do not represent the current same-process framework bootstrap as that isolation.

## Current observed limitations

- `SystemServerProbe` runs Android framework services and guest apps in one helper process and installs a local `ServiceManager` proxy.
- Guest activities are manually created and attached as type-2038 windows, without normal Android task records.
- Guest connectivity is synthesized from the host internet preference; Wi-Fi state is mirrored for UI and does not provide a guest Wi-Fi service/HAL.
- The virtual keyboard patch supplies an input-device/key-map entry. By itself it does not establish a proper focused guest task or IME session.
- `ActivityClientController.finishActivity` had been treated as a no-op; this caused guest screens to remain after Done/finish.
- APEX service class loaders are loaded dynamically. Adding all APEX jars to the global class path previously caused a missing `libservice-connectivity.so` boot failure; keep the dynamic loader arrangement.

## iDroid reference

The upstream architecture document is <https://github.com/tiann/iDroid/blob/main/docs/architecture.md>. The reusable lessons are the guest supervisor, shared guest state, narrow host links, input/display ownership, and explicit hardware capability boundaries. iDroid replaces XNU with `ikernel` and runs iOS processes on Linux; WerewolfOS must instead preserve Android's own framework and adapt its dependencies on the host Android kernel and services.

## Building the crDroid service payload

Run `./gradlew :app:assembleDebug -PgsiRoot=/path/to/gsi-root`. The default root is
`../../gsi-root` relative to the repository. Use the extracted Android 16 crDroid
image with `system/framework/services.jar` (three DEX files) and
`system/framework/org.lineageos.platform.jar`. Gradle packages both jars and
the two secondary DEX files required by the helper. NativeRuntime stages them
in private read-only files before starting app_process64 on each boot.

The host still supplies ART, boot classes, APEX libraries, native services and
package metadata. Matching the guest payload to the host framework remains
necessary. The service payload alone cannot boot an arbitrary GSI.

## Guest applications

The same build takes SystemUI, Launcher3QuickStep and Settings from
`system/system_ext/priv-app` and Jelly from `system/product/app`. The app
stages read-only copies under `files/guest-apks/<lastUpdateTime>`.
The helper reads each archive with PackageManager.getPackageArchiveInfo
before starting SystemUI and checks its package name. Explicit activity
launches use the archive declarations, including aliases and themes.
The runtime retains package manager identities and resource overlays.
Implicit intent resolution, launcher enumeration and bootstrap application
records still require the running package manager. This index does not
install packages on the phone.
