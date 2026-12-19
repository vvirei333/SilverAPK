# SilverAPK — handoff для следующего агента (обновлён 2026-12-19 ~08:05 MSK)

Полный бриф, чтобы продолжить без разбора истории. Предыдущая версия этого файла заменена.

## 1. Проект, устройство, правила

- Репозиторий: `/run/media/silver/New Volume/My Projects/SilverAPK` (git, `main`, всё запушено; HEAD `cb4c672`, до него `1ac2486`, `d5b1075`).
- Устройство: **только Realme `2c0f09d9`** (Android 16 / crDroid GSI). Никогда не трогать `HA2C7R5Q` (Y700) и `a7c48a2` (Redmi). Проверять `adb devices -l`.
- Правила пользователя:
  - после каждого патча: собрать → `adb -s 2c0f09d9 install -r` → commit + push `origin/main`, не спрашивая;
  - коммитить только файлы патча. НЕ коммитить чужие несвязанные правки: `README.md`, `app/src/main/assets/silver/doublecheck_patch.dex`, `publish_probe.dex`, `service_probe.dex`, `sui_patch.dex`, `runtime/skernel/host_drivers.h`, `tools/aosp-eval/PublishProbe.java`, `tools/aosp-eval/ServiceProbe.java` (осторожно с mode-only изменениями);
  - не шить, не fastboot, не QEMU, не RAM-boot; десктоп — только настоящий Launcher3/GSI (`customDesktopEnabled=false`);
  - не слать синтетические тапы, когда пользователь сам тестирует (нагрузки/`guest-cmd launch` допустимо, но пользователь часто тестирует параллельно);
  - сохранять `stay_on_while_plugged_in=15`; `restricted_networking_mode` по умолчанию 1, но сейчас на устройстве 0 — пользователь включил тумблер «Internet from host» в host Settings; тумблер пишет global 0/1;
  - отвечать по-русски, с реальными доказательствами (лог/скриншот) и статусом commit/push.
- Установленная сборка на Realme: `app-debug.apk` от `07:57:20` (соответствует `1ac2486`; `cb4c672` добавил только `tools/aosp-test/AospTest.apk`). После неё тесты пользователя выявили баги из раздела 7.

## 2. Архитектура (кратко)

- Host APK `dev.silver.shell` (`MainActivity` = окно управления с терминалом/логом/PiP-превью, `GuestActivity` = полноэкранное окно гостя, отдельная задача в Recents; `GuestSettingsScreen` = настройки гостя; `HostSurfaceView` + `GpuBridge` = GPU-direct вывод).
- Гость (real SystemServer + SystemUI + Launcher3 + приложения) крутится **внутри процесса** `app_process64 SystemServerProbe` (тот же UID 10367). Probe: `/tmp/aosp-eval/SystemServerProbe.java` (авторитетный), копии в репо: `tools/aosp-eval/SystemServerProbe.java`, `tools/aosp-eval/system_server_probe.dex`, `app/src/main/assets/silver/system_server_probe.dex`.
- GPU-direct: host создаёт `SurfaceControl` контейнер под слоем своего окна (`GpuBridge`), probe переподчиняет туда display root гостя (`gpuApplyReparent`). HostSurfaceView только рисует обои/тулбар/оверлей; CPU-зеркало — fallback.
- Два окна: `MainActivity` (control+PiP) и `GuestActivity` (fullscreen, `taskAffinity=dev.silver.shell.guest`, label «WerewolfOS Guest»). При смене видимого окна `HostSurfaceView` вызывает `GpuBridge.activate/deactivate` → файл `sfs/gpu-reset` → probe перезапрашивает контейнер; `gpu-rect` пишет только активный view.
- Файлы обмена `files/root/sfs/`: `guest-cmd` (`ms|cmd|arg`), `gpu-reset`, `gpu-rect`, `gpu-active`, `guest-fps`, `host-surface.txt`, `host-settings.txt` (хост пишет настройки), `guest-settings.txt` (хост → гость: internet/bluetooth/ram_mb), `guest-ready`, `host-actions.txt`, `host-debug.txt`.
- Настройки гостя на хосте: `GuestSettings.kt`/`GuestSettingsScreen.kt`; `WRITE_SECURE_SETTINGS` выдан `pm grant dev.silver.shell android.permission.WRITE_SECURE_SETTINGS` (после чистой установки APK выдать заново; при `install -r` сохраняется). `restricted_networking_mode` читать из приложения нельзя (@hide SecurityException) — состояние в SharedPreferences, запись проверяется результатом `putInt`.
- Host-installed APK: `launchGuestActivity` при отсутствии ActivityInfo в гостевом PMS падает на host PMS (`hostPackageManager()` fallback); `wrapPackageService` тоже fallback на host PM для `getPackageInfo/getApplicationInfo/getActivityInfo/getInstallerPackageName/...`; в манифесте `<queries>`: com.android.webview, com.google.android.webview, com.android.chrome, org.lineageos.jelly, com.android.browser, com.silver.aosptest + intent MAIN/LAUNCHER.

## 3. Сборка и отладка

- `/tmp/svdbg/build.sh` — пересобрать probe dex (javac+d8) + Gradle APK + install + запуск (`--ez aosp true`). `/tmp/svdbg/build.sh host` — только APK без пересборки probe. Сборка ~15 c + загрузка гостя ~55 c.
- `/tmp/svdbg/g.sh shot <имя>` (скриншот в `/tmp/svdbg/<имя>.png`), `g.sh grep <regex> [n] [width]`, `g.sh stat`.
- `/tmp/svdbg/cmd.sh <cmd> [arg] [sleep] [lines]` — команда гостю через `files/root/sfs/guest-cmd`: `launch <comp>`, `close`, `back`, `home`, `recents`, `tree`, `hot`, `dump`, `queue/killthread`, `tap x,y`, `nettest <host:port>`, `openurl <url>`, `shadeexp`, `shadecol`, `gpu`, `gpuleaf`.
- `/tmp/svdbg/wait.sh` — ждёт `guest-ready` в новейшем логе. Внимание: после `force-stop`/`start` wait.sh может схватить старый лог, если новый ещё не создан — проверяй `ls -lt logs`.
- `/tmp/svdbg/runapps.sh` — стресс 8 приложений × 2 (16 запусков, launch/close).
- Логи probe: `/sdcard/Android/data/dev.silver.shell/files/Documents/logs/silver-<дата>-<время>.log` (новейший `ls -t`). Внутри `run-as` `/sdcard` недоступен; `run-as dev.silver.shell cat files/...`.
- `threads.sh` на устройстве `/data/local/tmp/th.sh <сек>` — тики CPU по потокам probe.
- NDK: `/home/silver/ndk/android-ndk-r29/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android34-clang`, sysroot include рядом. Пересборка native:
  - probe stub: `clang -shared -fPIC -O2 -I<sysroot>/usr/include -Wl,-z,max-page-size=16384 -Wl,--hash-style=both -o tools/aosp-eval/libsilver_aosp_stubs.so tools/aosp-eval/silver_aosp_stubs.c` → копировать в `app/src/main/assets/silver/`, `app/src/main/jniLibs/arm64-v8a/`, `tools/aosp-eval/`.
  - host hook: `tools/aosp-eval/hwuihook.c` → `app/src/main/jniLibs/arm64-v8a/libsilver_hwuihook.so`; `HwuiHook.install()` вызывается в начале `MainActivity.onCreate`.
  - Проверка 16KB alignment: `readelf -lW ... | grep LOAD` → `0x4000`.
- Тест-APK: `tools/aosp-test/AospTest.apk` (сборка `tools/aosp-test/build.sh`: javac+d8+aapt2+zipalign+apksigner debug keystore `~/.android/debug.keystore`). Установлен на хост (`adb install -r tools/aosp-test/AospTest.apk`); запуск в госте `cmd.sh launch com.silver.aosptest/.MainActivity` (или из консоли гостя в host Settings). Автотесты стартуют через 600 мс; кнопки Second act/WebView/Clipboard/Network/Sound.

## 4. Что уже работает и проверено (свидетельства в логах/скриншотах)

- Загрузка, реальный Launcher3, обои, шторка, перф-оверлей 60 fps, плавающий тулбар BACK/HOME/REC/FULL/VOL/LOCK/OFF, PiP/окно гостя, два окна в Recents (проверено `gpu-rect 48 1332 1144 720` ↔ `0 0 1240 2772`).
- Host Settings: Internet from host (global restricted_networking_mode 0/1, SharedPreferences), Bluetooth in guest, RAM limit (пользователь выставил 3072 MB, probe стартует с `-Xmx3072m`), гостевая консоль. `stay_on_while_plugged_in=15`.
- Главный цикл: `GuestInstrumentation.execStartActivity` возвращает `null` (было ActivityResult → ClientTransaction sendActivityResult → NPE в handleLaunchActivity); synthetic ActivityClientRecord заполняется activityInfo/intent/packageInfo; `getActivityClientController()` обёрнут (дефолты для lifecycle/finish на synthetic token); AMS proxy перехватывает `startActivit*`, `refContentProvider -> true`, `decContentProvider -> false`. Стресс после этого (`d5b1075`): SUCCESS=21, FAIL=0, MAINFAIL=0, `resumed main looper caught` отсутствует; Dialer/Calendar/Documentsui без NPE.
- Clipboard: `wrapClipboardService` (permissive in-memory) — Calculator больше не падает READ_CLIPBOARD в onAttachedToWindow.
- WebView: `wrapWebViewUpdateService` (fake waitForAndGetProvider, PackageInfo com.android.webview flags 0x24c0) + `installWebViewBypass` (под VirtualUid 1000 ставит `WebViewFactory.sProviderInstance`). Jelly ставит провайдер и открывает UI; для WebView-приложений (jelly/browser/firefox/aosptest) НЕ подменяем base context на Device-Protected storage (иначе WebView бросает «cannot be used with device protected storage»). Тем не менее загрузка страницы/создание WebView в тест-APK падает NPE `String.length() on null` — открыто.
- Guest internet: `wrapConnectivityService` (addService `connectivity`): при `guest-settings internet=1` возвращает fake Network(100), NetworkCapabilities (WIFI, INTERNET, VALIDATED, TRUSTED, NOT_RESTRICTED, NOT_VPN, NOT_ROAMING), LinkProperties wlan0+DNS, metered=false. Лог: `Connectivity.getActiveNetwork online=true`, `getNetworkCapabilities online=true`; AospTest показывает `connectivity: net=present caps=true internet=true validated=true iface=wlan0`, `network: OK dns=5ms total=8ms` (raw socket работает и без этого, когда restricted_networking_mode=0).
- Тёмная тема: в `applyHostSettings` `ui_night_mode` принудительно 2, `night=1`; `applyGuestConfiguration` применяет `ActivityThread.applyConfigurationToResources` глобально + ко всем контекстам + вызывается до старта Launcher3 (`startLauncherInProcess`) и после создания каждого нового guest Application. AospTest показывает `night=32`; подписи Launcher home белые.
- Анимации открытия/закрытия: GuestApp окно `TRANSLUCENT`, старт `alpha=0 scale=0.86`; `scheduleGuestAppearWatch` каждые 20 мс ждёт `mHasSurface && !mHidden`, затем `anim-in` 280 мс; закрытие 200 мс alpha 0/scale 0.88, Launcher ремонтируется сразу. Логи `GuestLaunch anim-in start/done` (~300 мс), `guest-fps draws=59-60`, оверлей 59–60 fps.
- Шторка/центр управления: WMS скрывает tokenless GuestApp (`mPolicyVisibility=2`) при expand/collapse. Сейчас `shadeOver=false` (ремонт всегда), `startShadeFastWatch()` (45 мс) + `scheduleShadeCloseWatch()` + опрос 150 мс заставляют `gpuWatchWindows()`; ветка `polBad` ремонтирует нужный title. Лог: ремонт через 85 мс после `DirectCollapse`, 224 мс после `DirectExpand`.
- GPU/Vulkan: `debug.hwui.renderer=skiavk` сейчас выставлен на Realme через adb (`setprop`). С ним host-процесс и probe грузят `/system/lib64/libvulkan.so` и `/vendor/lib64/hw/vulkan.adreno.so`; AospTest анимация 59.1 fps, оверлей 60 fps / 16.7 мс. **Свойство не персистентное после перезагрузки**, из APK без root/adb не ставится (Java-хуки `HwuiHook`/stub не влияют на нативный `property_get` в libhwui). Опрос ввода в probe 2 мс, guest-cmd 150 мс.
- CPU probe в простое: main ~3–5% ядра, всего ~10% (было 15–37%): фоновые poll-потоки, без Choreographer-колбэка, ThreadGroup.enumerate, кэш reflection, гостевые `guest-fps` пишутся раз в секунду `vsyncFps=60 ms=16 draws=<delta>`.
- Тест-APK AospTest: FPS 59.1, night=32, clipboard/file/prefs OK, network OK, connectivity validated=true; SecondActivity кнопка не проверялась; WebView NPE; sound FAIL `ToneGenerator Init failed`; notify FAIL `Caller com.silver.aosptest:1000 trying to post for invalid pkg`; vibrate no vibrator.

## 5. Что НЕ работает / открытые баги (по приоритету, с гипотезами)

1. **Переходы внутри Settings: мелькают обои/Launcher или Settings вылетает** (жалоба пользователя 08:0x).
   - Вероятная причина мелькания: `closeGuestActivity()` всегда вызывает `repairLauncherWindowVisibility()` и показывает Launcher, даже когда `launchGuestActivity` закрывает старую Activity для запуска следующей Activity того же приложения (`if (gGuestActivity != null) closeGuestActivity(false);`) — при переходе Settings→подэкран/подэкран→назад Launcher/обои мелькают затухающим окном. Нужно: при `doPauseResume==false`/app-to-app НЕ показывать Launcher, держать старое окно/или сразу новое поверх, анонимный preview не нужен; repairLauncher только при закрытии в Launcher/Home.
   - «Вылетает»: проверить логи `GuestStart`, `GuestLaunch SUCCESS/FAIL`, `SystemServer.main FAIL`, `resumed main looper caught` при навигации по Settings (пункты → подэкраны). Возможные причины: возврат `null` из `GuestInstrumentation.execStartActivity` (Settings может зависеть от результата/`startActivityForResult`), `guestStartActivity` backstack/`gGuestPopDepth`, или `GuestLaunch` не находит ActivityInfo (host PM fallback). Смотреть последние логи сессии пользователя.
2. **Чёрный кадр при сворачивании/разворачивании центра управления/шторки** (после последней сборки пользователь видит именно чёрный кадр, не обои).
   - Сейчас при shade expand/collapse WMS скрывает GuestApp; быстрый watcher ремонтирует его через ≤45 мс, но между скрытием и ремонтом может быть чёрный кадр (базовый слой host SurfaceView чёрный/обои, либо окно гостя уже скрыто). Также ремонт вызывает `performShowLocked`/drawState=3 внутри анимации шторы — возможно, стоит не форсировать policyVis/performShow во время transition, а держать отдельный слой/не давать WMS скрывать (`setPolicyVisibility` до/после, или отключить ремонт во время анимации и возвращать окно за один кадр через SurfaceControl.setHidden(false), либо не использовать TRANSLUCENT alpha на окне при shade).
   - Проверять скриншотами через `shadeexp`/`shadecol` + логи `GPU-watch`, `GuestWindow repair`, `DirectExpand/DirectCollapse`; сопоставлять время.
3. **В меню приложений (app drawer) текст чёрный на чёрном фоне** — сохраняется, несмотря на night=32/тёмную тему (пользователь подтвердил после последней сборки). Нужно открыть drawer (свайп вверх по Launcher) и проверить скриншот; вероятно, Launcher3 использует свой light-Theme/ресурсы, которые не переключились, либо текст красится из `textColorPrimary` на тёмном scrim. Варианты: применить тёмную тему к Launcher Activity/Decor (`setTheme` dark Launcher theme id), обновить `Resources`/`Configuration` ДО `Launcher3 Application.onCreate` (сейчас `applyHostSettings` в `startLauncherInProcess` может не успеть/не влиять на уже созданный LoadedApk Launcher3), либо пропатчить цвета в `AllAppsGridAdapter`/theme attr, либо на худой конец перекрасить TextView в drawer через view listener.
4. **WebView-страницы**: Jelly UI открывается, провайдер ставится, но создание WebView в AospTest падает `NullPointerException: String.length() on null` (нужен stack trace из логов; вероятно null `versionName`/`installerPackageName`/`applicationInfo` в PackageInfo от guest PMS/host fallback или в WebViewChromiumFactoryProvider). После фикса проверить реальную загрузку `https://example.com` при restricted_networking_mode=0 (сейчас 0).
5. **AospTest прочие фейлы**: `sound: ToneGenerator Init failed` (AudioService/ToneGenerator в probe), `notify: invalid pkg com.silver.aosptest in user 0` (NMS guest PMS не знает host-installed пакет; для системных приложений notify работает?), `vibrate: no vibrator` (guest VibratorManager/HAL).
6. **Vulkan без adb**: `debug.hwui.renderer=skiavk` не сохраняется после reboot. Если нужно постоянно — исследовать native-перехват `__system_property_get/__system_property_find/__system_property_read_callback`/libbase до загрузки libhwui (RTLD_GLOBAL/version script) или иной способ; Java-хуки уже стоят, но libhwui их не видит.
7. **Boot-ошибки (одноразовые, не фатальны)**: `UNCAUGHT in EthernetServiceThread: NetlinkMonitor must be running`, `UNCAUGHT in android.display: KeyCharacterMap -1` (наш виртуальный keyboard fix ставится на ~1 с позже), `UNCAUGHT in wmshell.main: released Surface`.
8. **Fingerprint storm `IBiometricsFingerprint`** — это **баг host crDroid GSI**, не наш: продолжается при полностью убитом SilverAPK (host system_server pid 3393, поток `FingerprintHand...` ~300% CPU, hwservicemanager ~48%). Не тратить время на гостевые потоки.
9. Jelly/Jelly page load, Gallery, SettingsIntelligence, экранные кнопки FULL/VOL руками — не проверены полностью; `FULL` в GuestActivity возвращает в control-окно с PiP.

## 6. Полезные факты по коду probe (SystemServerProbe.java)

- `guestSetInitialApplication(app)` меняет `ActivityThread.mInitialApplication`; `launchGuestActivity` создаёт Application через `LoadedApk.makeApplication`, кладёт в `gGuestApps` (кэш на процесс; после переустановки тест-APK нужен свежий probe, иначе старый класслоадер).
- `makeFakeProviderHolder`: ProviderInfo с applicationInfo uid=1000, `provider=fakeContentProvider()` (dynamic proxy возвращает MatrixCursor/Bundle; settings defaults: device_provisioned=1, user_setup_complete=1, screen_off_timeout=2147483647, stay_on_while_plugged_in=7, wifi_on=1 при internet=1 и т.д.); `refContentProvider` в AMS proxy → true.
- `gpuWatchWindows` вызывается из `scheduleGuestCommand` (main, 150 мс) + fast watchers; `gGpuWatchLast` throttling 500 мс (сбрасывается в 0 для внеочередного ремонта). `repairLauncherWindowVisibility` / `repairGuestWindowVisibility` имеют подробные логи.
- `applyGuestSettings` вызывается каждые 3 с в slow poll вместе с `applyHostSettings`; после `applyHostSettings` всегда перечитывает `guest-settings.txt` и переопределяет gFakeSettings.
- `gGuestInternetEnabled` = internet=1 из guest-settings.
- Android 16 особенности: `Activity.finish()` идёт через `ActivityClient.getInstance()` → `IActivityTaskManager.getActivityClientController()` (обёрнут); `Activity.startActivityForResult` при ненулевом ActivityResult вызывает `ActivityThread.sendActivityResult` → ClientTransaction (поэтому возвращаем null); `SystemProperties` в probe перехвачен native stub (Java), libhwui читает нативно; guest PM — отдельный in-process PMS, host PMS доступен через `hostPackageManager()`.

## 7. Последние жалобы пользователя (на момент передачи)

- «при закрытии/открытии контрол центра опять чёрный кадр» (не обои, а чёрный кадр).
- «опять чёрный текст на чёрном фоне в меню приложений».
- «когда по пунктам в настройках переходишь — либо мелькают обои, либо настройки вылетают».
- До этого: жаловался на отсутствие анимаций переключения приложений; сейчас анимации окна добавлены (см. лог `anim-in`), но пользователь мог тестировать сборку до перезапуска или анимации недостаточно заметны — проверить визуально и/или усилить/добавить анимации Launcher↔app (сейчас app появляется fade/zoom 280 мс, закрытие 200 мс; Launcher3 свои анимации имеет).
- Пользователь просил «уменьшить задержку кадров по максимуму, увеличить нативный GPU-рендеринг через Vulkan, мост тоже для хоста» — Vulkan включён через adb-свойство (см. выше), host+probe грузят vulkan.adreno; задержку ввода снизили до 2 мс. После reboot нужно повторить `adb shell setprop debug.hwui.renderer skiavk` (или решить задачу персистентности).

## 8. Быстрые команды для старта

```bash
adb devices -l   # ожидать 2c0f09d9
adb -s 2c0f09d9 shell 'getprop debug.hwui.renderer; settings get global restricted_networking_mode; settings get global stay_on_while_plugged_in'
F=$(adb -s 2c0f09d9 shell 'ls -t /sdcard/Android/data/dev.silver.shell/files/Documents/logs/silver-*.log | head -1' | tr -d '\r')
adb -s 2c0f09d9 shell "grep -aE 'GuestLaunch (SUCCESS|FAIL)|SystemServer.main FAIL|resumed main looper|GuestWindow repair|GPU-watch \[' '$F' | tail -30"
cd /tmp/svdbg && ./g.sh shot check && ./cmd.sh shadeexp 2 2 100 && ./cmd.sh shadecol 1 2 100 && sleep 0.5 && ./g.sh shot shade_after
# сборка после правок:
/tmp/svdbg/build.sh          # probe + host APK, install, start
# или /tmp/svdbg/build.sh host  # только host APK
# тест-APK:
cd "/run/media/silver/New Volume/My Projects/SilverAPK/tools/aosp-test" && ./build.sh && adb -s 2c0f09d9 install -r AospTest.apk
```
