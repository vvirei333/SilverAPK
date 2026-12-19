import android.os.IBinder;
import java.lang.reflect.*;
import java.util.HashMap;
import java.util.Map;

public class SystemServerProbe {
    static final java.util.Map<String, ClassLoader> gApexLoaders = new java.util.HashMap<>();
    static Map<String, IBinder> gLocal;
    static IBinder gRealActivity;
    static Object gDms;
    static void setSyntheticProcessIdentity(String processName,
            android.content.pm.ApplicationInfo appInfo, Object loadedApk) {
        try {
            Class<?> threadClass = Class.forName("android.app.ActivityThread");
            Object thread = threadClass.getMethod("currentActivityThread").invoke(null);
            if (thread == null) return;
            java.lang.reflect.Field boundField = findFieldRecursive(thread, "mBoundApplication");
            if (boundField == null) return;
            boundField.setAccessible(true);
            Object bound = boundField.get(thread);
            if (bound == null) {
                Class<?> dataClass = Class.forName("android.app.ActivityThread$AppBindData");
                java.lang.reflect.Constructor<?> ctor = dataClass.getDeclaredConstructor();
                ctor.setAccessible(true);
                bound = ctor.newInstance();
                boundField.set(thread, bound);
            }
            setField(bound, "processName", processName);
            if (appInfo != null) setField(bound, "appInfo", appInfo);
            if (loadedApk != null) setField(bound, "info", loadedApk);
            System.out.println("SystemServerProbe: synthetic process identity=" + processName
                    + " appInfo=" + (appInfo == null ? "null" : appInfo.packageName));
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: synthetic process identity setup FAIL " + t);
        }
    }
    static void ensureFrameworkApplication() {
        try {
            Class<?> threadClass = Class.forName("android.app.ActivityThread");
            Object thread = threadClass.getMethod("currentActivityThread").invoke(null);
            if (thread == null) return;
            if (threadClass.getMethod("currentApplication").invoke(null) != null) return;
            android.content.Context systemContext = (android.content.Context)
                    threadClass.getMethod("getSystemContext").invoke(thread);
            if (systemContext == null) return;
            android.app.Application application = new android.app.Application();
            java.lang.reflect.Method attach = android.app.Application.class.getDeclaredMethod("attach", android.content.Context.class);
            attach.setAccessible(true);
            attach.invoke(application, systemContext);
            setSyntheticProcessIdentity("android", systemContext.getApplicationInfo(), null);
            java.lang.reflect.Field initial = threadClass.getDeclaredField("mInitialApplication");
            initial.setAccessible(true);
            initial.set(thread, application);
            // currentApplication() reads the static field on Android 16; setting only
            // mInitialApplication leaves DeviceConfig/Settings callbacks seeing null.
            try {
                java.lang.reflect.Field current = threadClass.getDeclaredField("sCurrentApplication");
                current.setAccessible(true);
                if (current.get(null) == null) current.set(null, application);
            } catch (NoSuchFieldException ignored) {}
            try {
                java.lang.reflect.Field all = threadClass.getDeclaredField("mAllApplications");
                all.setAccessible(true);
                Object value = all.get(thread);
                if (value instanceof java.util.List && !((java.util.List) value).contains(application))
                    ((java.util.List) value).add(application);
            } catch (Throwable ignored) {}
            System.out.println("SystemServerProbe: framework currentApplication attached to systemContext");
        } catch (Throwable t) { System.out.println("SystemServerProbe: framework Application install FAIL " + t); }
    }
    static void scheduleFrameworkApplicationFixer() {
        Thread fixer = new Thread(() -> {
            try {
                for (int i = 0; i < 36000; i++) {
                    android.os.Looper main = android.os.Looper.getMainLooper();
                    Class<?> threadClass = Class.forName("android.app.ActivityThread");
                    Object thread = threadClass.getMethod("currentActivityThread").invoke(null);
                    if (main != null && thread != null) {
                        try {
                            java.lang.reflect.Field handler = threadClass.getDeclaredField("sMainThreadHandler");
                            handler.setAccessible(true);
                            if (handler.get(null) == null)
                                handler.set(null, new android.os.Handler(main));
                        } catch (Throwable ignored) {}
                        android.content.Context systemContext = (android.content.Context)
                                threadClass.getMethod("getSystemContext").invoke(thread);
                        if (systemContext != null) {
                            ensureFrameworkApplication();
                            Object current = threadClass.getMethod("currentApplication").invoke(null);
                            if (current != null) {
                                Thread.sleep(100L);
                                continue;
                            }
                        }
                    }
                    // SystemServer startup and in-process guest Activity transitions can clear
                    // ActivityThread's static Application pointer. Reassert the framework app
                    // before asynchronous SystemUI/DeviceConfig callbacks observe a null.
                    Thread.sleep(25L);
                }
                System.out.println("SystemServerProbe: framework Application fixer timed out");
            } catch (Throwable t) { System.out.println("SystemServerProbe: schedule framework Application fixer FAIL " + t); }
        }, "FrameworkApplicationFixer");
        fixer.setDaemon(true);
        fixer.start();
    }
    static Object gFakeLd;
    static volatile boolean gGpuDirect = false;
    static volatile boolean gMirrorForced = false;
    static volatile Object gGpuContainer;      // host-provided android.view.SurfaceControl (container under the host window)
    static volatile Object gGpuRoot;           // local WMS display root SurfaceControl, reparented into the container
    static volatile String gGpuRect = "";
    static volatile String gGpuAppliedRect = "";
    static volatile boolean gGpuReceiverRegistered;
    static Object gGpuReceiverKeep;            // strong ref: AMS only holds the IBinder, GC here would unregister it
    static volatile IBinder gHostApplicationThreadBinder;
    static java.io.File gpuStateFile(String name) {
        String data = System.getenv("ANDROID_DATA");
        if (data == null || data.isEmpty()) data = "/data/user/0/dev.silver.shell/files";
        return new java.io.File(data, "root/sfs/" + name);
    }
    public static class GpuBridgeReceiver extends android.content.IIntentReceiver.Stub {
        @Override public void performReceive(android.content.Intent intent, int resultCode, String data, android.os.Bundle extras, boolean ordered, boolean sticky, int sendingUser) {
            try {
                try {
                    Object binder = android.content.Intent.class.getMethod("getIBinderExtra", String.class).invoke(intent, "appThread");
                    if (binder instanceof IBinder) {
                        gHostApplicationThreadBinder = (IBinder) binder;
                        System.out.println("SystemServerProbe: host ApplicationThread binder received for AMS-backed guest services");
                    }
                } catch (Throwable t) { System.out.println("SystemServerProbe: GPU-bridge appThread read FAIL " + t); }
                android.os.Parcelable sc = intent.getParcelableExtra("sc");
                if (!(sc instanceof android.view.SurfaceControl)) { System.out.println("SystemServerProbe: GPU-bridge reply without SurfaceControl " + intent); return; }
                if (intent.getBooleanExtra("gone", false)) { gGpuContainer = null; gGpuDirect = false; gpuStateFile("gpu-active").delete(); gMirrorForced = true; return; }
                gGpuContainer = sc;
                System.out.println("SystemServerProbe: GPU-bridge container received " + sc);
                if (gpuApplyReparent()) gpuApplyRect(true);
            } catch (Throwable t) { System.out.println("SystemServerProbe: GPU-bridge receive FAIL " + t); }
        }
    }
    static Object hostActivityManager() {
        try {
            Object hostSm = gHostServiceManager;
            Object b = hostSm == null ? null : hostSm.getClass().getMethod("getService", String.class).invoke(hostSm, "activity");
            if (b == null) return null;
            return Class.forName("android.app.IActivityManager$Stub").getMethod("asInterface", android.os.IBinder.class).invoke(null, b);
        } catch (Throwable t) { System.out.println("SystemServerProbe: GPU-bridge host AMS FAIL " + t); return null; }
    }
    static final java.util.Set<IBinder> gHostWebViewConnections =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<IBinder, Boolean>());
    static boolean isGuestWebViewRendererBind(String method, Object[] args) {
        if (!("bindServiceInstance".equals(method) || "bindIsolatedService".equals(method))
                || gGuestPkg == null || gGuestPkg.isEmpty() || args == null) return false;
        for (Object arg : args) {
            if (!(arg instanceof android.content.Intent)) continue;
            android.content.ComponentName component = ((android.content.Intent) arg).getComponent();
            if (component == null) return false;
            String pkg = component.getPackageName();
            String cls = component.getClassName();
            return ("com.android.webview".equals(pkg) || "com.google.android.webview".equals(pkg))
                    && cls.contains("SandboxedProcessService");
        }
        return false;
    }
    static Object bindGuestWebViewRendererOnHost(java.lang.reflect.Method method, Object[] args) throws Throwable {
        Object hostIam = hostActivityManager();
        if (hostIam == null) throw new IllegalStateException("host ActivityManager unavailable");
        Object[] hostArgs = args.clone();
        Class<?>[] types = method.getParameterTypes();
        IBinder connection = null;
        for (int i = 0; i < types.length; i++) {
            String type = types[i].getName();
            if ("android.app.IApplicationThread".equals(type)) {
                IBinder appThreadBinder = gHostApplicationThreadBinder;
                if (appThreadBinder == null) throw new IllegalStateException("host ApplicationThread binder not received yet");
                Class<?> stub = Class.forName("android.app.IApplicationThread$Stub");
                hostArgs[i] = stub.getMethod("asInterface", IBinder.class).invoke(null, appThreadBinder);
            }
            else if ("android.os.IBinder".equals(type)) hostArgs[i] = null; // guest Activity token is not known to host AMS
            else if ("android.app.IServiceConnection".equals(type) && hostArgs[i] instanceof android.os.IInterface)
                connection = ((android.os.IInterface) hostArgs[i]).asBinder();
            else if (types[i] == String.class && gGuestPkg.equals(hostArgs[i])) hostArgs[i] = "dev.silver.shell";
        }
        if (connection == null) throw new IllegalStateException("WebView bind has no IServiceConnection");
        try {
            Object result = method.invoke(hostIam, hostArgs);
            if (result instanceof Number && ((Number) result).intValue() > 0) {
                gHostWebViewConnections.add(connection);
                System.out.println("SystemServerProbe: WebView renderer bound through host AMS guest="
                        + gGuestPkg + " result=" + result + " service=" + hostArgs[2]);
            } else {
                System.out.println("SystemServerProbe: WebView renderer host bind returned " + result
                        + " guest=" + gGuestPkg + " service=" + hostArgs[2]);
            }
            return result;
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            System.out.println("SystemServerProbe: WebView renderer host bind FAIL " + cause);
            throw cause;
        }
    }
    static long gGpuRequestNs;
    // Ask the host app for its container layer: broadcast carries our receiver binder; the host replies on it.
    static void gpuSendRequest() {
        if (gGpuContainer != null) return;
        long now = System.nanoTime();
        if (now - gGpuRequestNs < 2000000000L) return;
        gGpuRequestNs = now;
        try {
            Object iam = hostActivityManager();
            if (iam == null) return;
            java.lang.reflect.Method m = null;
            for (java.lang.reflect.Method mm : iam.getClass().getMethods()) {
                if (mm.getName().equals("broadcastIntentWithFeature")) m = mm;
            }
            if (m == null) { System.out.println("SystemServerProbe: GPU-bridge broadcastIntentWithFeature not found"); return; }
            android.content.Intent intent = new android.content.Intent("dev.silver.shell.GPU_REQUEST").setPackage("dev.silver.shell");
            android.content.Intent.class.getMethod("putExtra", String.class, IBinder.class).invoke(intent, "cb", (IBinder) gGpuReceiverKeep);
            Class<?>[] pt = m.getParameterTypes();
            StringBuilder sig = new StringBuilder();
            Object[] args = new Object[pt.length];
            boolean seenIntent = false;
            int intAfter = 0;
            for (int i = 0; i < pt.length; i++) {
                Class<?> c = pt[i];
                sig.append(c.getSimpleName()).append(',');
                if (c == android.content.Intent.class) { args[i] = intent; seenIntent = true; }
                else if (c == android.content.IIntentReceiver.class) args[i] = null;
                else if (c == boolean.class) args[i] = Boolean.FALSE;
                else if (c == int.class) { if (!seenIntent) args[i] = Integer.valueOf(0); else args[i] = Integer.valueOf(intAfter++ == 0 ? 0 : (intAfter == 2 ? -1 : 0)); }
                else args[i] = null;
            }
            if (gGpuSigLogged == null) { gGpuSigLogged = sig.toString(); System.out.println("SystemServerProbe: GPU-bridge request sig=" + sig); }
            Object r = m.invoke(iam, args);
            System.out.println("SystemServerProbe: GPU-bridge request sent -> " + r);
        } catch (Throwable t) { System.out.println("SystemServerProbe: GPU-bridge request FAIL " + t); }
    }
    static String gGpuSigLogged;
    // Register a receiver on the HOST ActivityManager for the host app's GPU-bridge broadcasts.
    static void gpuBridgeRegister() { gpuBridgeRegister(false); }
    static void gpuBridgeRegister(boolean verbose) {
        if (gGpuReceiverRegistered && !verbose) return;
        gGpuReceiverRegistered = false;
        try {
            Object hostSm = gHostServiceManager;
            Object b = hostSm == null ? null : hostSm.getClass().getMethod("getService", String.class).invoke(hostSm, "activity");
            if (b == null) { System.out.println("SystemServerProbe: GPU-bridge host activity service missing"); return; }
            Object iam = hostActivityManager();
            if (iam == null) return;
            java.lang.reflect.Method m = null;
            StringBuilder names = new StringBuilder();
            for (java.lang.reflect.Method mm : iam.getClass().getMethods()) {
                if (!mm.getName().equals("registerReceiverWithFeature")) continue;
                names.append(mm.getName()).append('/').append(mm.getParameterCount()).append(' ');
                if (mm.getParameterCount() >= 8) m = mm;
            }
            if (m == null) { System.out.println("SystemServerProbe: GPU-bridge registerReceiverWithFeature not found iam=" + iam.getClass().getName() + " methods=" + names); return; }
            StringBuilder ptypes = new StringBuilder();
            for (Class<?> c : m.getParameterTypes()) ptypes.append(c.getName()).append(',');
            System.out.println("SystemServerProbe: GPU-bridge register params=" + ptypes + " binder=" + b);
            android.content.IntentFilter f = new android.content.IntentFilter("dev.silver.shell.GPU_BRIDGE");
            Class<?>[] pt = m.getParameterTypes();
            Object[] args = new Object[pt.length];
            int intIdx = 0;
            boolean pkgSet = false;
            for (int i = 0; i < pt.length; i++) {
                Class<?> c = pt[i];
                if (c == android.content.IIntentReceiver.class) args[i] = gGpuReceiverKeep = new GpuBridgeReceiver();
                else if (c == android.content.IntentFilter.class) args[i] = f;
                else if (c == String.class) { if (!pkgSet) { args[i] = "dev.silver.shell"; pkgSet = true; } }
                else if (c == int.class) args[i] = Integer.valueOf(intIdx++ == 0 ? 0 : 4);
                else args[i] = null;
            }
            Object sticky = m.invoke(iam, args);
            gGpuReceiverRegistered = true;
            System.out.println("SystemServerProbe: GPU-bridge receiver registered on host AMS sticky=" + sticky + " keep=" + gGpuReceiverKeep);
        } catch (Throwable t) { System.out.println("SystemServerProbe: GPU-bridge register FAIL " + t); }
    }
    // Find the local (guest) WMS display root SurfaceControl.
    static Object gpuFindDisplayRoot() {
        try {
            Object wms = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "window");
            Object root = getFieldRecursive(wms, "mRoot");
            Object children = root == null ? null : getFieldRecursive(root, "mChildren");
            if (!(children instanceof java.util.List)) return null;
            for (Object dc : (java.util.List) children) {
                Object sc = getFieldRecursive(dc, "mSurfaceControl");
                if (sc != null && String.valueOf(sc).contains("Display")) return sc;
            }
        } catch (Throwable t) { System.out.println("SystemServerProbe: GPU-bridge find root FAIL " + t); }
        return null;
    }
    // GPU-direct: app windows (Launcher3 / GuestApp:*) live in a token-less overlay leaf of the guest
    // WMS. Log when their visibility chain changes and force a surface show if WMS hid the window itself.
    static String gGpuWatchSig = "";
    static long gGpuWatchLast;
    static volatile boolean gGuestAnimStarted = false;
    static volatile boolean gGuestTransitionInProgress = false;
    static boolean guestAppWindowShown() {
        if (gGuestActivity == null) return false;
        try {
            Object wms = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "window");
            java.lang.reflect.Field mf = findFieldRecursive(wms, "mWindowMap");
            java.util.Map map = mf == null ? null : (java.util.Map) mf.get(wms);
            if (map == null) return false;
            String t = "GuestApp:" + gGuestPkg;
            for (Object ws : map.values()) {
                Object lp = getFieldRecursive(ws, "mAttrs");
                if (!(lp instanceof android.view.WindowManager.LayoutParams)) continue;
                if (!t.equals(String.valueOf(((android.view.WindowManager.LayoutParams) lp).getTitle()))) continue;
                java.lang.reflect.Field hasF = findFieldRecursive2(ws.getClass(), "mHasSurface");
                java.lang.reflect.Field hidF = findFieldRecursive2(ws.getClass(), "mHidden");
                boolean hs = hasF != null && hasF.getBoolean(ws);
                boolean hid = hidF != null && hidF.getBoolean(ws);
                return hs && !hid;
            }
        } catch (Throwable ig) {}
        return false;
    }
    static Object gpuWindowParent(Object wc) {
        try {
            java.lang.reflect.Method m = findMethodRecursive(wc.getClass(), "getParent");
            return m == null ? null : m.invoke(wc);
        } catch (Throwable t) { return null; }
    }
    static volatile boolean gGpuSfShow = false;
    static int gpuForceShowChain(Object ws, Object vrW) {
        try {
            Class<?> txCls = Class.forName("android.view.SurfaceControl$Transaction");
            Object tx = txCls.getConstructor().newInstance();
            java.lang.reflect.Method show = txCls.getMethod("show", Class.forName("android.view.SurfaceControl"));
            java.lang.reflect.Method apply = txCls.getMethod("apply");
            int n = 0, depth = 0;
            for (Object p = ws; p != null && depth < 16; p = gpuWindowParent(p), depth++) {
                Object sc = getFieldRecursive(p, "mSurfaceControl");
                if (sc == null) continue;
                try { show.invoke(tx, sc); n++; } catch (Throwable ig) {}
            }
            if (vrW != null) {
                Object sc = getFieldRecursive(vrW, "mSurfaceControl");
                if (sc != null) { try { show.invoke(tx, sc); n++; } catch (Throwable ig) {} }
            }
            if (n > 0) apply.invoke(tx);
            return n;
        } catch (Throwable t) { return 0; }
    }
    static void dumpViewTree(android.view.View v, int depth, int maxDepth, StringBuilder sb) {
        if (depth > maxDepth) return;
        for (int i = 0; i < depth; i++) sb.append(' ');
        sb.append(v.getClass().getSimpleName()).append(' ').append(v.getWidth()).append('x').append(v.getHeight())
          .append(" vis=").append(v.getVisibility()).append(" a=").append(v.getAlpha())
          .append(v.isAttachedToWindow() ? " att" : " det").append(v.isShown() ? " shown" : " hidq").append('\n');
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount() && i < 40; i++) dumpViewTree(g.getChildAt(i), depth + 1, maxDepth, sb);
        }
    }
    static String ctlState(Object ctl) {
        if (ctl == null) return "null";
        try { return String.valueOf(findMethodRecursive(ctl.getClass(), "getLifecycleState").invoke(ctl)); } catch (Throwable t) { return "?"; }
    }
    static String safeMapKeys(Object m) {
        try { if (!(m instanceof java.util.Map)) return String.valueOf(m); java.util.Map<?, ?> mm = (java.util.Map<?, ?>) m; return mm.size() + ":" + mm.keySet(); } catch (Throwable t) { return "?"; }
    }
    // The guest BiometricScheduler spins forever (UserSwitchClient finishes -> next one) and floods the
    // host hwservicemanager with IBiometricsFingerprint lookups. Biometrics are not functional in the
    // guest: stop their handler threads.
    static final java.util.Set<String> gBioStopped = new java.util.HashSet<>();
    static void stopBiometricLoops() {
        try {
            // ThreadGroup.enumerate is cheap; getAllStackTraces() walks/stops every thread and was
            // costing main-thread CPU (and GC) every few seconds for no reason.
            ThreadGroup root = Thread.currentThread().getThreadGroup();
            while (root.getParent() != null) root = root.getParent();
            Thread[] arr = new Thread[Math.max(64, root.activeCount() + 48)];
            int n = root.enumerate(arr, true);
            for (int i = 0; i < n; i++) {
                Thread t = arr[i];
                if (t == null) continue;
                String nm = t.getName();
                if (!(nm.startsWith("FingerprintHandler") || nm.startsWith("FaceHandler") || nm.startsWith("BiometricScheduler"))) continue;
                if (gBioStopped.contains(nm)) continue;
                Object q = t instanceof android.os.HandlerThread ? ((android.os.HandlerThread) t).quitSafely() : Boolean.FALSE;
                gBioStopped.add(nm);
                System.out.println("SystemServerProbe: biometric loop thread " + nm + " id=" + t.getId() + " quitSafely=" + q);
            }
        } catch (Throwable ig) {}
    }
    // Mirror host system settings into the guest (host writes root/sfs/host-settings.txt).
    static String gHostSettingsApplied = "";
    static long gHostSettingsStamp;
    static void applyHostSettings() {
        try {
            java.io.File f = gpuStateFile("host-settings.txt");
            if (!f.isFile() || f.lastModified() == gHostSettingsStamp) return;
            gHostSettingsStamp = f.lastModified();
            String txt = new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
            if (txt.equals(gHostSettingsApplied)) return;
            float fontScale = 0f; int night = -1; String locale = null;
            StringBuilder sb = new StringBuilder();
            for (String line : txt.split("\n")) {
                int s1 = line.indexOf(';'), e = line.indexOf('=');
                if (s1 < 0 || e < s1) continue;
                String tb = line.substring(0, s1), k = line.substring(s1 + 1, e), v = line.substring(e + 1).trim();
                if (isProvisionKey(k)) continue;
                if (k.equals("screen_off_timeout") || k.equals("stay_on_while_plugged_in")) continue;
                if (k.equals("ui_night_mode")) v = "2";
                if (!tb.equals("config")) {
                    if (!v.equals(gFakeSettings.get(k))) {
                        gFakeSettings.put(k, v);
                        sb.append(tb).append('.').append(k).append('=').append(v).append(' ');
                    }
                } else if (k.equals("fontScale")) fontScale = Float.parseFloat(v);
                else if (k.equals("night")) night = 1; // guest dark theme: Launcher3 drawer labels light-on-dark
            }
            gHostSettingsApplied = txt;
            System.out.println("SystemServerProbe: HostSettings applied " + sb + "fontScale=" + fontScale + " night=" + night);
            applyGuestConfiguration(fontScale, night);
        } catch (Throwable t) { System.out.println("SystemServerProbe: HostSettings FAIL " + t); }
    }
    // Host control-window settings for the guest (internet/bluetooth/other overrides).
    static String gGuestSettingsApplied = "";
    static volatile boolean gGuestInternetEnabled = false;
    static void applyGuestSettings() {
        try {
            java.io.File f = gpuStateFile("guest-settings.txt");
            if (!f.isFile()) return;
            String txt = new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
            if (txt.equals(gGuestSettingsApplied)) return;
            StringBuilder sb = new StringBuilder();
            boolean internetOn = false;
            for (String line : txt.split("\n")) {
                int e = line.indexOf('=');
                if (e <= 0) continue;
                String k = line.substring(0, e).trim(), v = line.substring(e + 1).trim();
                if (k.isEmpty()) continue;
                if (k.equals("internet")) {
                    boolean on = v.equals("1");
                    internetOn = on;
                    gFakeSettings.put("wifi_on", on ? "1" : "0");
                    gFakeSettings.put("mobile_data", on ? "1" : "0");
                    gFakeSettings.put("airplane_mode_on", on ? "0" : "1");
                } else if (k.equals("bluetooth")) {
                    gFakeSettings.put("bluetooth_on", v.equals("1") ? "1" : "0");
                } else if (k.equals("ram_mb")) {
                    // applied by the host process when (re)starting the probe
                } else {
                    gFakeSettings.put(k, v);
                }
                sb.append(k).append('=').append(v).append(' ');
            }
            gGuestInternetEnabled = internetOn;
            if (!txt.equals(gGuestSettingsApplied)) {
                gGuestSettingsApplied = txt;
                System.out.println("SystemServerProbe: GuestSettings applied " + sb);
            }
        } catch (Throwable t) { System.out.println("SystemServerProbe: GuestSettings FAIL " + t); }
    }
    static float gGuestFontScale = 1f;
    static int gGuestNight = -1;
    static void applyGuestConfiguration(float fontScale, int night) {
        try {
            if (fontScale <= 0f) fontScale = 1f;
            gGuestFontScale = fontScale; gGuestNight = night;
            Object at = Class.forName("android.app.ActivityThread").getMethod("currentActivityThread").invoke(null);
            Object sysCtx = at == null ? null : at.getClass().getMethod("getSystemContext").invoke(at);
            java.util.List<Object> ctxs = new java.util.ArrayList<>();
            if (sysCtx instanceof android.content.Context) ctxs.add(sysCtx);
            for (String pn : new String[]{"com.android.launcher3", "com.android.systemui", "android"}) {
                try { Object a2 = ((android.content.Context) sysCtx).createPackageContext(pn, 0); if (a2 != null) ctxs.add(a2); } catch (Throwable ig) {}
            }
            Object[] apps = {gLauncherApp, gSuiApp, gGuestApp};
            for (Object app : apps) if (app instanceof android.content.Context) ctxs.add(app);
            for (Object d : new Object[]{gLauncherDecor, gGuestDecor}) if (d instanceof android.view.View) {
                android.content.Context c = ((android.view.View) d).getContext();
                android.content.Context c2 = c;
                for (int i = 0; i < 4 && c2 != null; i++) { ctxs.add(c2); c2 = c2 instanceof android.content.ContextWrapper ? ((android.content.ContextWrapper) c2).getBaseContext() : null; }
            }
            try {
                android.content.res.Configuration sysCfg = new android.content.res.Configuration(android.content.res.Resources.getSystem().getConfiguration());
                sysCfg.fontScale = fontScale;
                if (night >= 0) sysCfg.uiMode = (sysCfg.uiMode & ~android.content.res.Configuration.UI_MODE_NIGHT_MASK) | (night == 1 ? android.content.res.Configuration.UI_MODE_NIGHT_YES : android.content.res.Configuration.UI_MODE_NIGHT_NO);
                java.lang.reflect.Method applyRes = findMethodRecursive(at.getClass(), "applyConfigurationToResources", android.content.res.Configuration.class);
                if (applyRes != null) { applyRes.invoke(at, sysCfg); System.out.println("SystemServerProbe: GuestConfiguration global uiMode=0x" + Integer.toHexString(sysCfg.uiMode)); }
            } catch (Throwable tg) { System.out.println("SystemServerProbe: GuestConfiguration global FAIL " + tg); }
            int n = 0;
            for (Object o : ctxs) {
                if (!(o instanceof android.content.Context)) continue;
                try {
                    android.content.Context c = (android.content.Context) o;
                    android.content.res.Resources r = c.getResources();
                    android.content.res.Configuration cfg = new android.content.res.Configuration(r.getConfiguration());
                    cfg.fontScale = fontScale;
                    if (night >= 0) cfg.uiMode = (cfg.uiMode & ~android.content.res.Configuration.UI_MODE_NIGHT_MASK) | (night == 1 ? android.content.res.Configuration.UI_MODE_NIGHT_YES : android.content.res.Configuration.UI_MODE_NIGHT_NO);
                    r.updateConfiguration(cfg, r.getDisplayMetrics());
                    n++;
                } catch (Throwable ig) {}
            }
            System.out.println("SystemServerProbe: GuestConfiguration applied fontScale=" + fontScale + " night=" + night + " contexts=" + n);
        } catch (Throwable t) { System.out.println("SystemServerProbe: GuestConfiguration FAIL " + t); }
    }
    static Object findViewRootByTitle(String title) {
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            java.lang.reflect.Field sf = wmg.getDeclaredField("sDefaultWindowManager"); sf.setAccessible(true);
            Object inst = sf.get(null);
            java.lang.reflect.Field rf = wmg.getDeclaredField("mRoots"); rf.setAccessible(true);
            for (Object vr : (java.util.List) rf.get(inst)) {
                Object af2 = getFieldRecursive(vr, "mWindowAttributes");
                if (af2 instanceof android.view.WindowManager.LayoutParams
                        && title.equals(String.valueOf(((android.view.WindowManager.LayoutParams) af2).getTitle()))) return vr;
            }
        } catch (Throwable t) {}
        return null;
    }
    static volatile boolean gShadeWasOpen = false;
    static volatile boolean gShadeFastWatch = false;
    static void startShadeFastWatch() {
        if (gShadeFastWatch) return;
        gShadeFastWatch = true;
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            int idle = 0;
            @Override public void run() {
                try {
                    float f = shadeExpandedFraction();
                    if (f > 0.001f || idle < 8) {
                        if (f > 0.001f) { idle = 0; gShadeWasOpen = true; }
                        gGpuWatchLast = 0;
                        gpuWatchWindows();
                        if (f <= 0.001f) idle++;
                        h.postDelayed(this, 45L);
                    } else {
                        gShadeWasOpen = false;
                        gShadeFastWatch = false;
                    }
                } catch (Throwable ig) { gShadeFastWatch = false; }
            }
        }, 45L);
    }
    static void scheduleShadeCloseWatch() {
        startShadeFastWatch();
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            int n = 0;
            @Override public void run() {
                try {
                    float f = shadeExpandedFraction();
                    if (f <= 0.001f) {
                        gGpuWatchLast = 0;
                        gpuWatchWindows();
                        if (++n < 3) h.postDelayed(this, 70L);
                    } else if (n < 30) {
                        h.postDelayed(this, 55L);
                    }
                } catch (Throwable ig) {}
            }
        }, 70L);
    }
    static float shadeExpandedFraction() {
        try {
            Object panel = getShadePanel();
            if (panel != null) {
                try {
                    Object v = panel.getClass().getMethod("getExpandedFraction").invoke(panel);
                    if (v instanceof Float) return ((Float) v).floatValue();
                } catch (Throwable ig) {}
            }
            if (gShadeController != null) {
                Object v = shadeFindField(gShadeController, "mExpandedFraction");
                if (v instanceof Float) return ((Float) v).floatValue();
                Object ev = shadeFindField(gShadeController, "mExpandedVisible");
                if (ev instanceof Boolean && ((Boolean) ev).booleanValue()) return 1f;
            }
        } catch (Throwable ig) {}
        return 0f;
    }
    static void gpuWatchWindows() {
        try {
            long now = android.os.SystemClock.uptimeMillis();
            if (now - gGpuWatchLast < 500L) return;
            gGpuWatchLast = now;
            Object wms = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "window");
            java.lang.reflect.Field mf = findFieldRecursive(wms, "mWindowMap");
            java.util.Map map = mf == null ? null : (java.util.Map) mf.get(wms);
            if (map == null) return;
            StringBuilder sb = new StringBuilder();
            final boolean shadeOver = false; // keep the wanted window visible behind the shade; fast watcher repairs every 45 ms during shade transitions
            for (Object ws : map.values()) {
                Object lpObj = getFieldRecursive(ws, "mAttrs");
                if (!(lpObj instanceof android.view.WindowManager.LayoutParams)) continue;
                String title = String.valueOf(((android.view.WindowManager.LayoutParams) lpObj).getTitle());
                if (!title.equals("Launcher3") && !title.startsWith("GuestApp:")) continue;
                sb.append('[').append(title);
                boolean guestShown = guestAppWindowShown();
                boolean want;
                if (title.equals("Launcher3")) want = !gGuestTransitionInProgress && (gGuestActivity == null || !guestShown);
                else want = gGuestActivity != null && title.equals("GuestApp:" + gGuestPkg);
                if (want && guestShown && !shadeOver && title.startsWith("GuestApp:") && !gGuestAnimStarted) {
                    gGuestAnimStarted = true;
                    try {
                        if (gGuestDecor instanceof android.view.View) {
                            android.view.View dv = (android.view.View) gGuestDecor;
                            dv.setPivotX(620f); dv.setPivotY(1386f);
                            dv.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(280L)
                                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.8f))
                                    .withEndAction(() -> { try { System.out.println("SystemServerProbe: GuestLaunch anim-in done " + title); } catch (Throwable ig) {} })
                                    .start();
                            System.out.println("SystemServerProbe: GuestLaunch anim-in start " + title);
                        }
                    } catch (Throwable ig) {}
                }
                boolean forced = false;
                java.lang.reflect.Method isv = findMethodRecursive(ws.getClass(), "isVisible");
                sb.append(" vis=").append(isv == null ? "?" : isv.invoke(ws));
                for (String fnn : new String[]{"mHidden", "mPolicyVisibility", "mAppOpVisibility", "mAnimatingExit", "mViewVisibility", "mHasSurface", "mHiddenEnforced"}) {
                    java.lang.reflect.Field ff = findFieldRecursive2(ws.getClass(), fnn);
                    if (ff == null) continue;
                    try { ff.setAccessible(true); sb.append(' ').append(fnn).append('=').append(ff.get(ws)); } catch (Throwable ig) {}
                }
                java.lang.reflect.Method pol = findMethodRecursive(wms.getClass(), "mPolicy") == null ? null : null;
                int depth = 0;
                for (Object p = gpuWindowParent(ws); p != null && depth < 12; p = gpuWindowParent(p), depth++) {
                    String nm = String.valueOf(p);
                    int cut = nm.indexOf(' ');
                    nm = cut > 0 ? nm.substring(0, cut) : nm;
                    java.lang.reflect.Method pv = findMethodRecursive(p.getClass(), "isVisible");
                    java.lang.reflect.Method pr = findMethodRecursive(p.getClass(), "isVisibleRequested");
                    sb.append(" < ").append(nm).append(':').append(pv == null ? "?" : pv.invoke(p))
                      .append('/').append(pr == null ? "?" : pr.invoke(p));
                    // Ancestor container (leaf / token) was hidden by WMS/shell while the window
                    // is the one we want on screen: force its visibility request back on.
                    if (want && !shadeOver && pr != null && Boolean.FALSE.equals(pr.invoke(p)) && !nm.startsWith("WindowToken")
                            && !nm.startsWith("Display")) {
                        java.lang.reflect.Method sr = findMethodRecursive(p.getClass(), "setVisibleRequested", boolean.class);
                        if (sr != null) { sr.setAccessible(true); sr.invoke(p, Boolean.TRUE); sb.append(" FORCE-SHOW(").append(nm).append(')'); forced = true; }
                    }
                }
                // Client side: if WMS hid the window earlier, ViewRootImpl may still believe it is
                // invisible/stopped and never draws again. Force it back to visible.
                Object vrW = findViewRootByTitle(title);
                if (want && !shadeOver && vrW != null) {
                    Object appVis = getFieldRecursive(vrW, "mAppVisible");
                    Object stp = getFieldRecursive(vrW, "mStopped");
                    Object dvv = getFieldRecursive(vrW, "mView");
                    int wvis = dvv instanceof android.view.View ? ((android.view.View) dvv).getWindowVisibility() : 0;
                    sb.append(" vriAppVis=").append(appVis).append(" stopped=").append(stp).append(" winVis=").append(wvis);
                    boolean bad = !Boolean.TRUE.equals(appVis) || Boolean.TRUE.equals(stp) || wvis != android.view.View.VISIBLE;
                    if (bad) {
                        try { java.lang.reflect.Method m1 = vrW.getClass().getMethod("windowVisibilityChanged", boolean.class); m1.setAccessible(true); m1.invoke(vrW, Boolean.TRUE); } catch (Throwable ig) {}
                        try { java.lang.reflect.Method m2 = vrW.getClass().getMethod("setWindowStopped", boolean.class); m2.setAccessible(true); m2.invoke(vrW, Boolean.FALSE); } catch (Throwable ig) {}
                        if (dvv instanceof android.view.View) ((android.view.View) dvv).requestLayout();
                        sb.append(" VRI-FIX");
                        forced = true;
                    }
                }
                sb.append(']');
                // SF still reports the chain hidden while WMS/VRI believe it is visible: clear the
                // HIDDEN flag on every layer from the window up to the display root ourselves.
                if (want && !shadeOver && !Boolean.FALSE.equals(isv == null ? null : isv.invoke(ws))) {
                    int n = gpuForceShowChain(ws, vrW);
                    if (n > 0) { sb.append(" SF-SHOW(").append(n).append(')'); gGpuSfShow = true; }
                }
                // The window itself was hidden by WMS: re-show it (same as the launch-time repair).
                java.lang.reflect.Field hidF = findFieldRecursive2(ws.getClass(), "mHidden");
                java.lang.reflect.Field polF = findFieldRecursive2(ws.getClass(), "mPolicyVisibility");
                boolean polBad = polF != null && polF.getInt(ws) != 3;
                if (shadeOver) {
                    // Under an expanded/animating shade every app/launcher window legitimately loses
                    // policy visibility (mPolicyVisibility=2). Forcing it back fought WMS transitions
                    // and made the screen flash to the host wallpaper when the shade closed.
                    if (want) sb.append(" SHADE-OPEN");
                } else if (want && hidF != null && hidF.getBoolean(ws)) {
                    if (title.equals("Launcher3")) repairLauncherWindowVisibility(); else repairGuestWindowVisibility(title);
                    sb.append(" REPAIRED");
                    forced = true;
                } else if (want && polBad) {
                    try { polF.setAccessible(true); polF.setInt(ws, 3); } catch (Throwable ig) {}
                    if (title.equals("Launcher3")) repairLauncherWindowVisibility(); else repairGuestWindowVisibility(title);
                    sb.append(" POLICY-REPAIRED");
                    forced = true;
                }
                if (forced) {
                    java.lang.reflect.Method sch = wms.getClass().getMethod("scheduleAnimationLocked");
                    sch.setAccessible(true); sch.invoke(wms);
                }
            }
            String sig = sb.toString();
            if (!sig.equals(gGpuWatchSig)) {
                gGpuWatchSig = sig;
                System.out.println("SystemServerProbe: GPU-watch " + sig);
            }
        } catch (Throwable t) { System.out.println("SystemServerProbe: GPU-watch FAIL " + t); }
    }
    // Dump the visibility fields of the leaf that hosts Launcher3 / GuestApp windows; arg "show" tries to unhide it.
    static void gpuLeafDiag(String arg) {
        try {
            Object wms = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "window");
            java.lang.reflect.Field mf = findFieldRecursive(wms, "mWindowMap");
            java.util.Map map = mf == null ? null : (java.util.Map) mf.get(wms);
            Object leaf = null;
            if (map != null) for (Object ws : map.values()) {
                Object lpObj = getFieldRecursive(ws, "mAttrs");
                if (!(lpObj instanceof android.view.WindowManager.LayoutParams)) continue;
                String title = String.valueOf(((android.view.WindowManager.LayoutParams) lpObj).getTitle());
                if (!title.equals("Launcher3") && !title.startsWith("GuestApp:")) continue;
                Object p = gpuWindowParent(gpuWindowParent(ws));
                if (p != null && (leaf == null || p == leaf)) leaf = p;
            }
            System.out.println("SystemServerProbe: GPU-leaf leaf=" + leaf);
            StringBuilder ms = new StringBuilder();
            for (Class<?> c = leaf == null ? null : leaf.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    String fn = f.getName();
                    if (!(fn.contains("idden") || fn.contains("isible") || fn.contains("Flags") || fn.contains("mPending") || fn.contains("Transition"))) continue;
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    try {
                        f.setAccessible(true);
                        Object v = f.get(leaf);
                        if (v instanceof Boolean || v instanceof Integer || fn.contains("Visible")) System.out.println("SystemServerProbe: GPU-leaf field " + fn + "=" + (v instanceof Object[] ? java.util.Arrays.toString((Object[]) v) : v));
                    } catch (Throwable t) {}
                }
                for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                    if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == boolean.class
                            && (m.getName().contains("idden") || m.getName().contains("isible"))) ms.append(c.getSimpleName()).append('.').append(m.getName()).append(' ');
                }
            }
            System.out.println("SystemServerProbe: GPU-leaf setters " + ms);
            if ("show".equals(arg) && leaf != null) {
                for (String mn : new String[]{"setVisible", "setHidden", "setHiddenIgnoringParent", "setHiddenAtCurrentActivity"}) {
                    try {
                        java.lang.reflect.Method m = findMethodRecursive(leaf.getClass(), mn, boolean.class);
                        if (m == null) continue;
                        m.setAccessible(true);
                        m.invoke(leaf, mn.equals("setHidden") || mn.equals("setHiddenIgnoringParent") ? Boolean.FALSE : Boolean.TRUE);
                        System.out.println("SystemServerProbe: GPU-leaf invoked " + mn);
                    } catch (Throwable t) { System.out.println("SystemServerProbe: GPU-leaf " + mn + " FAIL " + t); }
                }
                java.lang.reflect.Method sch = wms.getClass().getMethod("scheduleAnimationLocked"); sch.setAccessible(true); sch.invoke(wms);
            }
        } catch (Throwable t) { System.out.println("SystemServerProbe: GPU-leaf FAIL " + t); }
    }
    static boolean gpuApplyReparent() {
        try {
            Object cont = gGpuContainer;
            Object root = gpuFindDisplayRoot();
            if (cont == null || root == null) return false;
            Class<?> txCls = Class.forName("android.view.SurfaceControl$Transaction");
            Object tx = txCls.getConstructor().newInstance();
            txCls.getMethod("reparent", Class.forName("android.view.SurfaceControl"), Class.forName("android.view.SurfaceControl")).invoke(tx, root, cont);
            txCls.getMethod("setLayerStack", Class.forName("android.view.SurfaceControl"), int.class).invoke(tx, root, Integer.valueOf(0));
            txCls.getMethod("show", Class.forName("android.view.SurfaceControl")).invoke(tx, root);
            txCls.getMethod("apply").invoke(tx);
            gGpuRoot = root;
            gGpuDirect = true;
            java.nio.file.Files.write(gpuStateFile("gpu-active").toPath(), "ok\n".getBytes());
            System.out.println("SystemServerProbe: GPU-bridge reparent OK root=" + root + " -> " + cont);
            // GPU-direct is on: the guest is on screen regardless of the launcher's repair path.
            markGuestReady();
            return true;
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: GPU-bridge reparent FAIL " + t);
            return false;
        }
    }
    // Host writes "l t w h" (window rect of the guest surface) into root/sfs/gpu-rect; scale/position the guest tree to fit.
    static long gGpuRectStamp = -1, gGpuRectLen = -1;
    static void gpuApplyRect(boolean force) {
        try {
            Object root = gGpuRoot;
            if (root == null || !gGpuDirect) return;
            java.io.File rf = gpuStateFile("gpu-rect");
            long lm = rf.lastModified(), ln = rf.length();
            if (lm == 0L) return;
            if (!force && lm == gGpuRectStamp && ln == gGpuRectLen) return;
            gGpuRectStamp = lm; gGpuRectLen = ln;
            String r = new String(java.nio.file.Files.readAllBytes(rf.toPath())).trim();
            if (!force && r.equals(gGpuAppliedRect)) return;
            String[] p = r.split("[ \n]+");
            if (p.length < 4) return;
            float l = Float.parseFloat(p[0]), t = Float.parseFloat(p[1]), w = Float.parseFloat(p[2]), h = Float.parseFloat(p[3]);
            if (w <= 0f || h <= 0f) return;
            float s = Math.min(w / MIRROR_W, h / MIRROR_H);
            l += (w - MIRROR_W * s) * 0.5f;
            t += (h - MIRROR_H * s) * 0.5f;
            Class<?> txCls = Class.forName("android.view.SurfaceControl$Transaction");
            Object tx = txCls.getConstructor().newInstance();
            txCls.getMethod("setPosition", Class.forName("android.view.SurfaceControl"), float.class, float.class).invoke(tx, root, l, t);
            txCls.getMethod("setMatrix", Class.forName("android.view.SurfaceControl"), float.class, float.class, float.class, float.class).invoke(tx, root, s, 0f, 0f, s);
            txCls.getMethod("apply").invoke(tx);
            gGpuAppliedRect = r;
            System.out.println("SystemServerProbe: GPU-bridge rect " + r + " -> scale=" + s + " pos=" + l + "," + t);
        } catch (Throwable t) { System.out.println("SystemServerProbe: GPU-bridge rect FAIL " + t); }
    }
    static Object gFakeInfo;
    static Object gGoodInfo;
    static Object gFakeDev;
    static Object gFakeDdi;
    static void resetServiceSingleton(String clsName, String fieldName) {
        try {
            Class<?> c = Class.forName(clsName);
            java.lang.reflect.Field f = c.getDeclaredField(fieldName);
            f.setAccessible(true);
            Object singleton = f.get(null);
            if (singleton != null) {
                Class<?> sc = Class.forName("android.util.Singleton");
                java.lang.reflect.Field inst = sc.getDeclaredField("mInstance");
                inst.setAccessible(true);
                inst.set(singleton, null);
                System.out.println("SystemServerProbe: reset " + clsName + "." + fieldName);
            }
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: reset " + clsName + "." + fieldName + " FAIL " + t);
        }
    }
    static void clearStaticField(String clsName, String fieldName) {
        try {
            Class<?> c = Class.forName(clsName);
            java.lang.reflect.Field f = c.getDeclaredField(fieldName);
            f.setAccessible(true);
            Object old = f.get(null);
            f.set(null, null);
            System.out.println("SystemServerProbe: cleared " + clsName + "." + fieldName + " old=" + old);
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: clear " + clsName + "." + fieldName + " FAIL " + t);
        }
    }
    static void refreshSystemPackageManager(IBinder packageBinder) {
        try {
            Class<?> ipmCls = Class.forName("android.content.pm.IPackageManager");
            Class<?> stubCls = Class.forName("android.content.pm.IPackageManager$Stub");
            Object ipm = stubCls.getMethod("asInterface", IBinder.class).invoke(null, packageBinder);
            System.out.println("SystemServerProbe: local IPackageManager=" + ipm);
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getMethod("currentActivityThread").invoke(null);
            System.out.println("SystemServerProbe: ActivityThread=" + at);
            if (at != null) {
                Object ctx = atCls.getMethod("getSystemContext").invoke(at);
                System.out.println("SystemServerProbe: systemContext=" + ctx);
                if (ctx != null) {
                    try {
                        java.io.File dbDir = new java.io.File(System.getenv("ANDROID_DATA") + "/system_databases");
                        dbDir.mkdirs();
                        java.lang.reflect.Field dbDirF = ctx.getClass().getDeclaredField("mDatabasesDir");
                        dbDirF.setAccessible(true);
                        dbDirF.set(ctx, dbDir);
                        System.out.println("SystemServerProbe: redirected systemContext databases dir to " + dbDir);
                    } catch (Throwable tdb) { System.out.println("SystemServerProbe: redirect databases dir FAIL " + tdb); }
                    java.lang.reflect.Field pmField = ctx.getClass().getDeclaredField("mPackageManager");
                    pmField.setAccessible(true);
                    Object apm = pmField.get(ctx);
                    System.out.println("SystemServerProbe: cached ApplicationPackageManager=" + apm);
                    if (apm != null) {
                        java.lang.reflect.Field mpmField = apm.getClass().getDeclaredField("mPM");
                        mpmField.setAccessible(true);
                        Object old = mpmField.get(apm);
                        mpmField.set(apm, ipm);
                        System.out.println("SystemServerProbe: replaced ApplicationPackageManager.mPM old=" + old + " new=" + ipm);
                    }
                }
            }
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: refreshSystemPackageManager FAIL " + c);
        }
    }
    static void replaceZygoteProcess() {
        try {
            Object fake = Class.forName("FakeZygoteProcess").getDeclaredConstructor().newInstance();
            Class<?> pCls = Class.forName("android.os.Process");
            java.lang.reflect.Field zf = pCls.getDeclaredField("ZYGOTE_PROCESS");
            zf.setAccessible(true);
            zf.set(null, fake);
            System.out.println("SystemServerProbe: replaced Process.ZYGOTE_PROCESS with " + fake.getClass().getName());
            java.lang.reflect.Field chk = pCls.getDeclaredField("ZYGOTE_PROCESS");
            chk.setAccessible(true);
            System.out.println("SystemServerProbe: ZYGOTE_PROCESS now=" + chk.get(null));
            System.out.flush();
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: replaceZygoteProcess FAIL " + t);
            try {
                Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
                java.lang.reflect.Field uf = unsafeCls.getDeclaredField("theUnsafe");
                uf.setAccessible(true);
                Object unsafe = uf.get(null);
                Class<?> pCls = Class.forName("android.os.Process");
                java.lang.reflect.Field zf = pCls.getDeclaredField("ZYGOTE_PROCESS");
                Object fake = Class.forName("FakeZygoteProcess").getDeclaredConstructor().newInstance();
                java.lang.reflect.Method baseM = unsafeCls.getMethod("staticFieldBase", java.lang.reflect.Field.class);
                java.lang.reflect.Method offM = unsafeCls.getMethod("staticFieldOffset", java.lang.reflect.Field.class);
                java.lang.reflect.Method putM = unsafeCls.getMethod("putObjectVolatile", Object.class, long.class, Object.class);
                Object base = baseM.invoke(unsafe, zf);
                long off = (Long) offM.invoke(unsafe, zf);
                putM.invoke(unsafe, base, off, fake);
                System.out.println("SystemServerProbe: replaced ZYGOTE_PROCESS via Unsafe with " + fake.getClass().getName());
            } catch (Throwable t2) {
                System.out.println("SystemServerProbe: replaceZygoteProcess Unsafe FAIL " + t2);
            }
        }
    }
    static final java.util.concurrent.ConcurrentHashMap<Class<?>, java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Field>> gFieldCache = new java.util.concurrent.ConcurrentHashMap<>();
    static final java.util.concurrent.ConcurrentHashMap<Class<?>, java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Method>> gMethodCache = new java.util.concurrent.ConcurrentHashMap<>();
    static java.lang.reflect.Field cachedField(Class<?> cls, String name) {
        if (cls == null) return null;
        java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Field> m = gFieldCache.get(cls);
        if (m != null) { java.lang.reflect.Field f = m.get(name); if (f != null) return f; }
        java.lang.reflect.Field f = null;
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try { f = c.getDeclaredField(name); f.setAccessible(true); break; } catch (Throwable ignore) {}
        }
        if (f != null) {
            java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Field> mm = gFieldCache.get(cls);
            if (mm == null) { mm = new java.util.concurrent.ConcurrentHashMap<>(); java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Field> ex = gFieldCache.putIfAbsent(cls, mm); if (ex != null) mm = ex; }
            mm.putIfAbsent(name, f);
        }
        return f;
    }
    static java.lang.reflect.Field findFieldRecursive(Object obj, String name) {
        return obj == null ? null : cachedField(obj.getClass(), name);
    }
    static Object findOuterPms(Object obj) {
        for (Class<?> c = obj.getClass(); c != null; c = c.getSuperclass()) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                if (f.getType().getName().equals("com.android.server.pm.PackageManagerService")) {
                    try { f.setAccessible(true); return f.get(obj); } catch (Throwable ignore) {}
                }
            }
        }
        return null;
    }
    static void patchCeDataInodes(IBinder packageBinder) {
        try {
            Object pms = packageBinder;
            System.out.println("SystemServerProbe: ceDataInode packageBinder=" + pms.getClass().getName());
            java.lang.reflect.Field settingsF = findFieldRecursive(pms, "mSettings");
            if (settingsF == null) {
                Object outer = findOuterPms(pms);
                if (outer != null) {
                    System.out.println("SystemServerProbe: ceDataInode using outer=" + outer.getClass().getName());
                    pms = outer;
                    settingsF = findFieldRecursive(pms, "mSettings");
                }
            }
            if (settingsF == null) { System.out.println("SystemServerProbe: ceDataInode patch FAIL no mSettings"); return; }
            Object settings = settingsF.get(pms);
            java.lang.reflect.Field packagesF = settings.getClass().getDeclaredField("mPackages");
            packagesF.setAccessible(true);
            Map<?, ?> packages = (Map<?, ?>) packagesF.get(settings);
            int states = 0, patched = 0, missing = 0;
            for (Object ps : packages.values()) {
                try {
                    java.lang.reflect.Field usF = ps.getClass().getDeclaredField("mUserStates");
                    usF.setAccessible(true);
                    android.util.SparseArray<?> arr = (android.util.SparseArray<?>) usF.get(ps);
                    if (arr == null) continue;
                    for (int i = 0; i < arr.size(); i++) {
                        Object st = arr.valueAt(i);
                        states++;
                        try {
                            java.lang.reflect.Field ceF = st.getClass().getDeclaredField("mCeDataInode");
                            ceF.setAccessible(true);
                            if (ceF.getLong(st) <= 0L) ceF.setLong(st, 1L);
                            patched++;
                        } catch (Throwable ignore) { missing++; }
                    }
                } catch (Throwable ignore) {}
            }
            System.out.println("SystemServerProbe: ceDataInode patch packages=" + packages.size() + " states=" + states + " patched=" + patched + " missing=" + missing);
            final Map<?, ?> fpackages = packages;
            try {
                Object sps = fpackages.get("com.android.systemui");
                if (sps != null) {
                    java.lang.reflect.Field usF = sps.getClass().getDeclaredField("mUserStates");
                    usF.setAccessible(true);
                    android.util.SparseArray<?> arr = (android.util.SparseArray<?>) usF.get(sps);
                    for (int i = 0; i < arr.size(); i++) {
                        Object st = arr.valueAt(i);
                        System.out.println("SystemServerProbe: ceDataInode verify systemui key=" + arr.keyAt(i) + " state=" + st.getClass().getName() + " ce=" + findFieldRecursive(st, "mCeDataInode").getLong(st));
                    }
                } else {
                    System.out.println("SystemServerProbe: ceDataInode verify systemui NOT FOUND in mPackages");
                }
            } catch (Throwable tv) { System.out.println("SystemServerProbe: ceDataInode verify FAIL " + tv); }
            Thread ceMon = new Thread(() -> {
                for (int li = 0; li < 2000; li++) {
                    try {
                        Thread.sleep(100L);
                        Object ps = fpackages.get("com.android.systemui");
                        if (ps == null) continue;
                        java.lang.reflect.Field usF = ps.getClass().getDeclaredField("mUserStates");
                        usF.setAccessible(true);
                        android.util.SparseArray<?> arr = (android.util.SparseArray<?>) usF.get(ps);
                        Object st = arr.get(0);
                        if (st == null) { System.out.println("SystemServerProbe: CE_MON systemui user0 state null"); continue; }
                        java.lang.reflect.Field ceF = findFieldRecursive(st, "mCeDataInode");
                        long ce = ceF.getLong(st);
                        if (ce <= 0) {
                            System.out.println("SystemServerProbe: CE_MON systemui ce=0 again -> re-patch");
                            ceF.setLong(st, 1L);
                        }
                    } catch (Throwable ignore) {}
                }
            }, "CeInodeMonitor");
            ceMon.setDaemon(true);
            ceMon.start();
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: ceDataInode patch FAIL " + c);
        }
    }
    static void checkAlarmList(java.util.List list, String label, java.util.Iterator it) {
        while (it.hasNext()) {
            Object al = it.next();
            if (al == null || !al.getClass().getName().equals("com.android.server.alarm.Alarm")) continue;
            Object op = null;
            try { op = findFieldRecursive(al, "operation").get(al); } catch (Throwable ignore) {}
            if (op == null) {
                StringBuilder sb = new StringBuilder("SystemServerProbe: ALARM_WITH_NULL_OP removing from " + label + " ");
                for (java.lang.reflect.Field fld : al.getClass().getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(fld.getModifiers())) continue;
                    try { fld.setAccessible(true); sb.append(fld.getName()).append('=').append(fld.get(al)).append(' '); } catch (Throwable ignore) {}
                }
                System.out.println(sb.toString());
                System.out.flush();
                it.remove();
            }
        }
    }
    static volatile boolean gAlarmCallbackInstalled;
    static void installAlarmCallback(Object ams) {
        if (gAlarmCallbackInstalled) return;
        try {
            java.lang.reflect.Field hf = findFieldRecursive(ams, "mHandler");
            if (hf == null) return;
            final Object handlerObj = hf.get(ams);
            if (handlerObj == null) return;
            java.lang.reflect.Field cf = null;
            for (Class<?> c = android.os.Handler.class; c != null && cf == null; c = c.getSuperclass()) {
                try { cf = c.getDeclaredField("mCallback"); } catch (Throwable ig) {}
            }
            if (cf == null) { System.out.println("SystemServerProbe: alarmCallback mCallback field missing"); return; }
            cf.setAccessible(true);
            final java.lang.reflect.Method hm = findMethodRecursive(handlerObj.getClass(), "handleMessage", android.os.Message.class);
            if (hm == null) { System.out.println("SystemServerProbe: alarmCallback handleMessage missing"); return; }
            Class<?> cbIface = Class.forName("android.os.Handler$Callback");
            Object proxy = java.lang.reflect.Proxy.newProxyInstance(cbIface.getClassLoader(), new Class<?>[]{cbIface}, new java.lang.reflect.InvocationHandler() {
                @Override public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
                    String mn = method.getName();
                    if (mn.equals("handleMessage") && args != null && args.length == 1) {
                        try {
                            hm.invoke(handlerObj, args[0]);
                        } catch (Throwable t) {
                            Throwable c = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
                            System.out.println("SystemServerProbe: AlarmHandler swallowed " + c);
                            System.out.flush();
                        }
                        return Boolean.TRUE;
                    }
                    if (mn.equals("toString")) return "SilverAlarmHandlerGuard";
                    if (mn.equals("hashCode")) return System.identityHashCode(proxy);
                    if (mn.equals("equals")) return proxy == args[0];
                    return null;
                }
            });
            cf.set(handlerObj, proxy);
            gAlarmCallbackInstalled = true;
            System.out.println("SystemServerProbe: alarmCallback installed on " + handlerObj.getClass().getName());
            System.out.flush();
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: alarmCallback install FAIL " + t);
        }
    }
    static void startAlarmMonitor() {
        Thread t = new Thread(() -> {
            int dbg = 0;
            while (true) {
                try {
                    Thread.sleep(100L);
                    IBinder ab = gLocal == null ? null : gLocal.get("alarm");
                    if (ab == null) continue;
                    Object ams = ab;
                    if (findFieldRecursive(ams, "mAlarmStore") == null || findFieldRecursive(ams, "mLock") == null) {
                        for (Class<?> c = ab.getClass(); c != null && findFieldRecursive(ams, "mAlarmStore") == null; c = c.getSuperclass()) {
                            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                                if (f.getType().getName().equals("com.android.server.alarm.AlarmManagerService")) {
                                    f.setAccessible(true);
                                    Object outer = f.get(ab);
                                    if (outer != null) ams = outer;
                                    break;
                                }
                            }
                        }
                    }
                    java.lang.reflect.Field lf = findFieldRecursive(ams, "mLock");
                    Object lockObj = lf != null ? lf.get(ams) : null;
                    if (dbg < 3) {
                        dbg++;
                        System.out.println("SystemServerProbe: alarmMonitor binder=" + ab.getClass().getName() + " ams=" + ams.getClass().getName());
                    }
                    if (!gAlarmCallbackInstalled) installAlarmCallback(ams);
                    synchronized (lockObj != null ? lockObj : ams) {
                        for (java.lang.reflect.Field f : ams.getClass().getDeclaredFields()) {
                            if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                            f.setAccessible(true);
                            Object v = f.get(ams);
                            if (v == null) continue;
                            if (v instanceof java.util.List) {
                                checkAlarmList((java.util.List) v, "AM." + f.getName(), ((java.util.List) v).iterator());
                            } else if (v instanceof android.util.SparseArray) {
                                android.util.SparseArray sa = (android.util.SparseArray) v;
                                for (int i = 0; i < sa.size(); i++) {
                                    Object sv = sa.valueAt(i);
                                    if (sv instanceof java.util.List) checkAlarmList((java.util.List) sv, "AM." + f.getName() + "[" + sa.keyAt(i) + "]", ((java.util.List) sv).iterator());
                                }
                            } else if (f.getName().equals("mAlarmStore")) {
                                for (java.lang.reflect.Field sf : v.getClass().getDeclaredFields()) {
                                    if (java.lang.reflect.Modifier.isStatic(sf.getModifiers())) continue;
                                    sf.setAccessible(true);
                                    Object sv = sf.get(v);
                                    if (sv instanceof java.util.List) checkAlarmList((java.util.List) sv, "store." + sf.getName(), ((java.util.List) sv).iterator());
                                }
                            }
                        }
                    }
                } catch (Throwable e) {
                    if (dbg < 5) { dbg++; System.out.println("SystemServerProbe: alarmMonitor err " + e); }
                }
            }
        }, "AlarmMonitor");
        t.setDaemon(true);
        t.start();
    }
    static java.lang.reflect.Method findMethodRecursive(Class<?> c, String name, Class<?>... params) {
        if (c == null) return null;
        StringBuilder kb = new StringBuilder(name).append('/').append(params.length);
        for (Class<?> p : params) kb.append(':').append(p.getName());
        String key = kb.toString();
        java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Method> m0 = gMethodCache.get(c);
        if (m0 != null) { java.lang.reflect.Method m = m0.get(key); if (m != null) return m; }
        java.lang.reflect.Method found = null;
        for (Class<?> cc = c; cc != null; cc = cc.getSuperclass()) {
            try { found = cc.getDeclaredMethod(name, params); found.setAccessible(true); break; } catch (Throwable ignore) {}
        }
        if (found != null) {
            java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Method> mm = gMethodCache.get(c);
            if (mm == null) { mm = new java.util.concurrent.ConcurrentHashMap<>(); java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Method> ex = gMethodCache.putIfAbsent(c, mm); if (ex != null) mm = ex; }
            mm.putIfAbsent(key, found);
        }
        return found;
    }
    static volatile Object gSuiApp;
    static volatile Object gStateController;
    static volatile Object gShadeController;
    static volatile Object gCentralSurfaces;
    static volatile boolean gSuiScheduled;
    static void printThrowableChain(String tag, Throwable t) {
        Throwable c = t;
        int lvl = 0;
        while (c != null && lvl < 6) {
            System.out.println("SystemServerProbe: " + tag + "[" + lvl + "] " + c);
            StackTraceElement[] st = c.getStackTrace();
            for (int i = 0; i < st.length && i < 70; i++) System.out.println("SystemServerProbe:   " + tag + " at " + st[i]);
            c = c.getCause();
            lvl++;
        }
        System.out.flush();
    }
    static void scheduleSystemUiInProcess() {
        if (gSuiScheduled) return;
        gSuiScheduled = true;
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        startSystemUiInProcess();
                        System.out.println("SystemServerProbe: SystemUI startup complete");
                        System.out.flush();
                        scheduleWindowDiag();
                        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                            @Override public void run() { try { startLauncherInProcess(); } catch (Throwable t) { System.out.println("SystemServerProbe: Launcher3 schedule FAIL " + t); } }
                        }, 2500L);
                    } catch (Throwable t) {
                        printThrowableChain("SUI", t);
                    } finally {
                        VirtualUid.setUid(1000);
                    }
                }
            }, 1500L);
            System.out.println("SystemServerProbe: scheduled SystemUI in-process startup on main");
            System.out.flush();
        } catch (Throwable t) { printThrowableChain("SUI-sched", t); }
    }
    static void logPackageUidDiagnostics() {
        try {
            Object pm = Class.forName("android.app.AppGlobals").getMethod("getPackageManager").invoke(null);
            System.out.println("SystemServerProbe: PKGD IAppGlobals pm=" + pm + " cls=" + (pm == null ? null : pm.getClass().getName()));
            if (pm != null) {
                for (java.lang.reflect.Method mm : pm.getClass().getMethods()) {
                    if (mm.getName().equals("getPackageUid") || mm.getName().equals("getPackagesForUid") || mm.getName().equals("getPackageUidAsUser")) {
                        try {
                            Object r;
                            String args;
                            if (mm.getName().equals("getPackagesForUid")) { args = "1000"; r = mm.invoke(pm, 1000); System.out.println("SystemServerProbe: PKGD binder getPackagesForUid(1000)=" + java.util.Arrays.toString((Object[]) r)); args = "10367"; r = mm.invoke(pm, 10367); System.out.println("SystemServerProbe: PKGD binder getPackagesForUid(10367)=" + java.util.Arrays.toString((Object[]) r)); args = "10289"; r = mm.invoke(pm, 10289); System.out.println("SystemServerProbe: PKGD binder getPackagesForUid(10289)=" + java.util.Arrays.toString((Object[]) r)); }
                            else if (mm.getParameterCount() == 3 && mm.getParameterTypes()[0] == String.class) { args = "systemui flags=0 user=0"; r = mm.invoke(pm, "com.android.systemui", 0L, 0); System.out.println("SystemServerProbe: PKGD binder " + mm.getName() + "(systemui,0,0)=" + r); }
                            else if (mm.getParameterCount() == 2 && mm.getParameterTypes()[0] == String.class) { args = "systemui user=0"; r = mm.invoke(pm, "com.android.systemui", 0); System.out.println("SystemServerProbe: PKGD binder " + mm.getName() + "(systemui,0)=" + r); }
                        } catch (Throwable tt) { System.out.println("SystemServerProbe: PKGD binder " + mm.getName() + "(" + mm.getParameterCount() + ") ERR " + (tt.getCause() != null ? tt.getCause() : tt)); }
                    }
                }
            }
            try {
                IBinder pb = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "package");
                System.out.println("SystemServerProbe: PKGD raw package binder=" + pb + " cls=" + (pb == null ? null : pb.getClass().getName()));
                if (pb != null) {
                    Class<?> iFace = Class.forName("android.content.pm.IPackageManager");
                    Class<?> stub = Class.forName("android.content.pm.IPackageManager$Stub");
                    Object ipm = stub.getMethod("asInterface", IBinder.class).invoke(null, pb);
                    try { Object r = iFace.getMethod("getPackagesForUid", int.class).invoke(ipm, 1000); System.out.println("SystemServerProbe: PKGD raw IPM.getPackagesForUid(1000)=" + java.util.Arrays.toString((Object[]) r)); } catch (Throwable tt) { System.out.println("SystemServerProbe: PKGD raw IPM.getPackagesForUid ERR " + (tt.getCause()!=null?tt.getCause():tt)); }
                    try { Object r = iFace.getMethod("getPackageUid", String.class, long.class, int.class).invoke(ipm, "com.android.systemui", 0L, 0); System.out.println("SystemServerProbe: PKGD raw IPM.getPackageUid(systemui,0,0)=" + r); } catch (Throwable tt) { System.out.println("SystemServerProbe: PKGD raw IPM.getPackageUid ERR " + (tt.getCause()!=null?tt.getCause():tt)); }
                }
            } catch (Throwable tt) { System.out.println("SystemServerProbe: PKGD raw package ERR " + tt); }
            try {
                Class<?> ls = Class.forName("com.android.server.LocalServices");
                Class<?> pmiCls = Class.forName("android.content.pm.PackageManagerInternal");
                Object pmi = ls.getMethod("getService", Class.class).invoke(null, pmiCls);
                System.out.println("SystemServerProbe: PKGD local PackageManagerInternal=" + pmi + " cls=" + (pmi == null ? null : pmi.getClass().getName()));
                if (pmi != null) {
                    try { Object r = pmiCls.getMethod("getPackagesForUid", int.class).invoke(pmi, 1000); System.out.println("SystemServerProbe: PKGD local PMI.getPackagesForUid(1000)=" + java.util.Arrays.toString((Object[]) r)); } catch (Throwable tt) { System.out.println("SystemServerProbe: PKGD local PMI.getPackagesForUid ERR " + (tt.getCause()!=null?tt.getCause():tt)); }
                    try { Object r = pmiCls.getMethod("getPackageUid", String.class, long.class, int.class).invoke(pmi, "com.android.systemui", 0L, 0); System.out.println("SystemServerProbe: PKGD local PMI.getPackageUid(systemui,0,0)=" + r); } catch (Throwable tt) { System.out.println("SystemServerProbe: PKGD local PMI.getPackageUid ERR " + (tt.getCause()!=null?tt.getCause():tt)); }
                }
            } catch (Throwable tt) { System.out.println("SystemServerProbe: PKGD local PMI ERR " + tt); }
        } catch (Throwable t) { System.out.println("SystemServerProbe: PKGD diagnostics FAIL " + t); }
        System.out.flush();
    }
    static void startSystemUiInProcess() throws Exception {
        System.out.println("SystemServerProbe: SystemUI start begin");
        System.out.flush();
        logPackageUidDiagnostics();
        clearStaticField("android.hardware.display.DisplayManagerGlobal", "sInstance");
        try {
            Object dmsDbg = gDms;
            if (dmsDbg != null && gFakeLd != null) {
                java.lang.reflect.Field mfDbg = dmsDbg.getClass().getDeclaredField("mLogicalDisplayMapper");
                mfDbg.setAccessible(true);
                Object mapperDbg = mfDbg.get(dmsDbg);
                java.lang.reflect.Field sfDbg = mapperDbg.getClass().getDeclaredField("mLogicalDisplays");
                sfDbg.setAccessible(true);
                android.util.SparseArray arrDbg = (android.util.SparseArray) sfDbg.get(mapperDbg);
                java.lang.reflect.Field syncF = dmsDbg.getClass().getDeclaredField("mSyncRoot");
                syncF.setAccessible(true);
                Object sync = syncF.get(dmsDbg);
                try {
                    Class<?> dipCls2 = Class.forName("com.android.server.display.DisplayInfoProxy");
                    Class<?> diCls2 = Class.forName("android.view.DisplayInfo");
                    Object fresh = diCls2.getConstructor().newInstance();
                    diCls2.getMethod("copyFrom", diCls2).invoke(fresh, gGoodInfo != null ? gGoodInfo : gFakeInfo);
                    java.lang.reflect.Constructor<?> dc2 = dipCls2.getDeclaredConstructor(diCls2);
                    dc2.setAccessible(true);
                    Object dip2 = dc2.newInstance(fresh);
                    java.lang.reflect.Field mInfoF = gFakeLd.getClass().getDeclaredField("mInfo");
                    mInfoF.setAccessible(true);
                    mInfoF.set(gFakeLd, dip2);
                    java.lang.reflect.Field baseF = gFakeLd.getClass().getDeclaredField("mBaseDisplayInfo");
                    baseF.setAccessible(true);
                    baseF.set(gFakeLd, fresh);
                    java.lang.reflect.Field ovF = gFakeLd.getClass().getDeclaredField("mOverrideDisplayInfo");
                    ovF.setAccessible(true);
                    ovF.set(gFakeLd, fresh);
                    java.lang.reflect.Field enF = gFakeLd.getClass().getDeclaredField("mIsEnabled");
                    enF.setAccessible(true);
                    enF.setBoolean(gFakeLd, true);
                    if (gFakeDev != null) {
                        java.lang.reflect.Field devF = gFakeLd.getClass().getDeclaredField("mPrimaryDisplayDevice");
                        devF.setAccessible(true); devF.set(gFakeLd, gFakeDev);
                    }
                    if (gFakeDdi != null) {
                        java.lang.reflect.Field ddiF = gFakeLd.getClass().getDeclaredField("mPrimaryDisplayDeviceInfo");
                        ddiF.setAccessible(true); ddiF.set(gFakeLd, gFakeDdi);
                    }
                    System.out.println("SystemServerProbe: fresh display info=" + fresh);
                } catch (Throwable tr) { System.out.println("SystemServerProbe: restore fake info FAIL " + tr); }
                synchronized (sync) { arrDbg.put(0, gFakeLd); }
                java.lang.reflect.Method gdi = dmsDbg.getClass().getMethod("getDisplayInfoInternal", int.class, int.class);
                Object infoDbg = gdi.invoke(dmsDbg, 0, 1000);
                System.out.println("SystemServerProbe: re-injected fake LogicalDisplay id0, size=" + arrDbg.size() + " info=" + infoDbg);
            } else System.out.println("SystemServerProbe: re-inject gDms=" + gDms + " gFakeLd=" + gFakeLd);
        } catch (Throwable tdbg) { System.out.println("SystemServerProbe: re-inject display FAIL " + tdbg); }
        Class<?> atCls = Class.forName("android.app.ActivityThread");
        Object at = atCls.getMethod("currentActivityThread").invoke(null);
        indexGuestPackages((android.content.Context)atCls.getMethod("getSystemContext").invoke(at));
        System.out.println("SystemServerProbe: SystemUI at=" + at);
        Object pm = Class.forName("android.app.AppGlobals").getMethod("getPackageManager").invoke(null);
        System.out.println("SystemServerProbe: SystemUI pm=" + pm + " cls=" + pm.getClass().getName());
        Class<?> ipmCls = Class.forName("android.content.pm.IPackageManager");
        Object ai;
        try {
            ai = ipmCls.getMethod("getApplicationInfo", String.class, long.class, int.class).invoke(pm, "com.android.systemui", 0L, 0);
        } catch (Throwable e) {
            printThrowableChain("SUI-getai", e);
            java.lang.reflect.Method m = null;
            for (java.lang.reflect.Method mm : pm.getClass().getMethods()) {
                if (mm.getName().equals("getApplicationInfo")) {
                    System.out.println("SystemServerProbe: SUI pm method " + mm);
                }
            }
            throw new RuntimeException("getApplicationInfo failed", e);
        }
        System.out.println("SystemServerProbe: SystemUI ai=" + ai);
        if (ai == null) throw new RuntimeException("SystemUI ApplicationInfo null");
        ai = guestApk((android.content.pm.ApplicationInfo) ai);
        System.out.println("SystemServerProbe: SystemUI sourceDir=" + getField(ai, "sourceDir") + " dataDir=" + getField(ai, "dataDir") + " className=" + getField(ai, "className") + " uid=" + getFieldInt(ai, "uid") + " proc=" + getField(ai, "processName"));
        java.io.File suiData = new java.io.File(System.getenv("ANDROID_DATA") + "/systemui_data");
        suiData.mkdirs();
        setField(ai, "dataDir", suiData.getAbsolutePath());
        try { setField(ai, "credentialProtectedDataDir", suiData.getAbsolutePath()); } catch (Throwable ig) {}
        try { setField(ai, "deviceProtectedDataDir", suiData.getAbsolutePath()); } catch (Throwable ig) {}
        int suiUid = getFieldInt(ai, "uid");
        VirtualUid.setUid(1000);
        System.out.println("SystemServerProbe: SystemUI running with virtual calling uid 1000 (package uid " + suiUid + " mapped in wrappers)");
        System.out.flush();
        Class<?> compatCls = Class.forName("android.content.res.CompatibilityInfo");
        Object compat = compatCls.getField("DEFAULT_COMPATIBILITY_INFO").get(null);
        Object loadedApk = atCls.getMethod("getPackageInfoNoCheck", Class.forName("android.content.pm.ApplicationInfo"), compatCls).invoke(at, ai, compat);
        System.out.println("SystemServerProbe: SystemUI loadedApk=" + loadedApk);
        // Ensure ActivityThread has an Instrumentation with mThread set.
        java.lang.reflect.Field instF = atCls.getDeclaredField("mInstrumentation");
        instF.setAccessible(true);
        Object inst = instF.get(at);
        if (inst == null) {
            inst = Class.forName("android.app.Instrumentation").getDeclaredConstructor().newInstance();
            instF.set(at, inst);
            System.out.println("SystemServerProbe: SystemUI created Instrumentation");
        }
        try {
            java.lang.reflect.Field mthreadF = inst.getClass().getDeclaredField("mThread");
            mthreadF.setAccessible(true);
            if (mthreadF.get(inst) == null) mthreadF.set(inst, at);
        } catch (Throwable ig) {}
        ClassLoader cl = null;
        try {
            String patchDex = System.getenv("ANDROID_DATA") + "/doublecheck_patch.dex";
            java.io.File patchOpt = new java.io.File(System.getenv("ANDROID_DATA") + "/dalvik-cache-patch");
            patchOpt.mkdirs();
            String apkPath = (String) getField(ai, "sourceDir");
            if (new java.io.File(patchDex).isFile()) {
                ClassLoader patchCl = new dalvik.system.DexClassLoader(patchDex, patchOpt.getAbsolutePath(), null, ClassLoader.getSystemClassLoader());
                String suiPatchDex = System.getenv("ANDROID_DATA") + "/sui_patch.dex";
                if (!new java.io.File(suiPatchDex).isFile()) suiPatchDex = apkPath;
                ClassLoader suiCl = new SuiClassLoader(suiPatchDex + ":" + apkPath + ":" + System.getenv("ANDROID_DATA") + "/guest-framework/org.lineageos.platform.jar", patchCl);
                java.lang.reflect.Field clF = findFieldRecursive(loadedApk, "mClassLoader");
                if (clF != null) clF.set(loadedApk, suiCl);
                try {
                    Object factory = suiCl.loadClass("com.android.systemui.PhoneSystemUIAppComponentFactory").getDeclaredConstructor().newInstance();
                    java.lang.reflect.Field facF = findFieldRecursive(loadedApk, "mAppComponentFactory");
                    if (facF != null) facF.set(loadedApk, factory);
                } catch (Throwable tf) { printThrowableChain("SUI-factory", tf); }
                cl = suiCl;
                System.out.println("SystemServerProbe: SystemUI patchCl=" + patchCl + " suiCl=" + suiCl);
            }
        } catch (Throwable tp) { printThrowableChain("SUI-cl", tp); }
        if (cl == null) cl = (ClassLoader) loadedApk.getClass().getMethod("getClassLoader").invoke(loadedApk);
        System.out.println("SystemServerProbe: SystemUI classLoader=" + cl);
        java.lang.reflect.Method makeApp = loadedApk.getClass().getDeclaredMethod("makeApplication", boolean.class, Class.forName("android.app.Instrumentation"));
        makeApp.setAccessible(true);
        Object app = makeApp.invoke(loadedApk, false, null);
        System.out.println("SystemServerProbe: SystemUI app=" + app + " cls=" + (app == null ? null : app.getClass().getName()));
        if (app == null) throw new RuntimeException("SystemUI app null");
        gSuiApp = app;
        try {
            android.content.Context base = ((android.app.Application) app).getBaseContext();
            android.content.Context dp = base.createDeviceProtectedStorageContext();
            java.lang.reflect.Field mbaseF = findFieldRecursive(app, "mBase");
            if (mbaseF == null) throw new RuntimeException("mBase field not found");
            mbaseF.set(app, dp);
            if (dp.getApplicationContext() != app) {
                java.lang.reflect.Field ocF = findFieldRecursive(dp, "mOuterContext");
                if (ocF != null) ocF.set(dp, app);
            }
            System.out.println("SystemServerProbe: SystemUI base=" + base + " dp=" + dp + " dpAppCtxIsApp=" + (dp.getApplicationContext() == app) + " appCtxIsApp=" + (((android.content.Context) app).getApplicationContext() == app));
            System.out.flush();
        } catch (Throwable t) { printThrowableChain("SUI-dp", t); }
        ((android.app.Application) app).onCreate();
        System.out.println("SystemServerProbe: SystemUI Application.onCreate returned");
        System.out.flush();
        startSystemUiStartables(app);
        System.out.println("SystemServerProbe: SystemUI startSystemUserServicesIfNeeded-equivalent returned");
        System.out.flush();
    }
    static volatile Object gLauncherApp;
    static volatile Object gLauncherActivity;
    static volatile Object gLauncherDecor;
    static volatile Object gLauncherLoadedApk;
    static volatile Object gLauncherToken;
    static volatile Object gLauncherSuiCl;
    static void diagUserUnlocked(Object activity) {
        try {
            java.lang.reflect.Method gs = findMethodRecursive(activity.getClass(), "getSystemService", String.class);
            Object um = gs != null ? gs.invoke(activity, "user") : null;
            System.out.println("SystemServerProbe: diag user service from activity ctx=" + um + " cls=" + (um == null ? null : um.getClass().getName()));
            if (um != null) {
                java.lang.reflect.Field msF = findFieldRecursive(um, "mService");
                Object ms = msF != null ? msF.get(um) : null;
                System.out.println("SystemServerProbe: diag UserManager.mService=" + ms + " cls=" + (ms == null ? null : ms.getClass().getName()));
                for (String mn : new String[]{"isUserUnlockingOrUnlocked", "isUserUnlocked", "isUserRunning"}) {
                    try {
                        java.lang.reflect.Method mm = um.getClass().getMethod(mn, int.class);
                        Object r = mm.invoke(um, Integer.valueOf(0));
                        System.out.println("SystemServerProbe: diag UserManager." + mn + "(0)=" + r);
                    } catch (Throwable t) { System.out.println("SystemServerProbe: diag UserManager." + mn + " FAIL " + t); }
                }
                if (ms != null) {
                    try {
                        java.lang.reflect.Method mm = Class.forName("android.os.IUserManager").getMethod("isUserUnlockingOrUnlocked", int.class);
                        System.out.println("SystemServerProbe: diag direct IUserManager.isUserUnlockingOrUnlocked(0)=" + mm.invoke(ms, Integer.valueOf(0)));
                    } catch (Throwable t) { System.out.println("SystemServerProbe: diag direct IUserManager FAIL " + (t.getCause() != null ? t.getCause() : t)); }
                }
            }
            Object appb = null;
            try {
                Class<?> smc = Class.forName("android.os.ServiceManager");
                appb = smc.getMethod("getService", String.class).invoke(null, "appwidget");
            } catch (Throwable t) { System.out.println("SystemServerProbe: diag get appwidget FAIL " + t); }
            System.out.println("SystemServerProbe: diag appwidget service=" + appb + " cls=" + (appb == null ? null : appb.getClass().getName()));
            if (appb != null) {
                java.lang.reflect.Field muF = findFieldRecursive(appb, "mUserManager");
                Object mu = muF != null ? muF.get(appb) : null;
                System.out.println("SystemServerProbe: diag AppWidget mUserManager=" + mu + " cls=" + (mu == null ? null : mu.getClass().getName()));
                if (mu != null) {
                    try {
                        java.lang.reflect.Method mm = mu.getClass().getMethod("isUserUnlockingOrUnlocked", int.class);
                        System.out.println("SystemServerProbe: diag AppWidget.mUserManager.isUserUnlockingOrUnlocked(0)=" + mm.invoke(mu, Integer.valueOf(0)));
                    } catch (Throwable t) { System.out.println("SystemServerProbe: diag AppWidget check FAIL " + t); }
                    java.lang.reflect.Field msF = findFieldRecursive(mu, "mService");
                    System.out.println("SystemServerProbe: diag AppWidget mUserManager.mService=" + (msF != null ? msF.get(mu) : null));
                }
                java.lang.reflect.Field ctxF = findFieldRecursive(appb, "mContext");
                System.out.println("SystemServerProbe: diag AppWidget mContext=" + (ctxF != null ? ctxF.get(appb) : null));
            }
            // Local user service state
            Object usvc = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "user");
            System.out.println("SystemServerProbe: diag local user service=" + usvc + " cls=" + (usvc == null ? null : usvc.getClass().getName()));
            if (usvc != null) {
                Object ws = findFieldRecursive(usvc, "mUserStates") != null ? findFieldRecursive(usvc, "mUserStates").get(usvc) : null;
                java.lang.reflect.Field stF = ws != null ? findFieldRecursive(ws, "states") : null;
                System.out.println("SystemServerProbe: diag WatchedUserStates.states=" + (stF != null ? stF.get(ws) : null));
            }
        } catch (Throwable t) { t.printStackTrace(System.out); }
        System.out.flush();
    }
    static String safeInvokeBool(Object o, String name) {
        try {
            java.lang.reflect.Method m = o.getClass().getMethod(name);
            m.setAccessible(true);
            return String.valueOf(m.invoke(o));
        } catch (Throwable t) { return "ERR:" + (t.getCause() != null ? t.getCause() : t); }
    }
    static String safeTokenVisible(Object ws) {
        try {
            java.lang.reflect.Field tf = findFieldRecursive(ws, "mToken");
            Object tok = tf == null ? null : tf.get(ws);
            if (tok == null) return "tok:null";
            return "tokCls=" + tok.getClass().getName() + " isVisible=" + safeInvokeBool(tok, "isVisible")
                + " isVisibleRequested=" + safeInvokeBool(tok, "isVisibleRequested");
        } catch (Throwable t) { return "ERR:" + t; }
    }
    static void repairLauncherWindowVisibility() {
        try {
            Class<?> smc = Class.forName("android.os.ServiceManager");
            Object wms = smc.getMethod("getService", String.class).invoke(null, "window");
            java.lang.reflect.Field mf = findFieldRecursive(wms, "mWindowMap");
            if (mf == null) { System.out.println("SystemServerProbe: Launcher3 repair no windowMap"); return; }
            java.util.Map map = (java.util.Map) mf.get(wms);
            if (map == null) return;
            for (Object ws : map.values()) {
                java.lang.reflect.Field af = findFieldRecursive(ws, "mAttrs");
                android.view.WindowManager.LayoutParams lp = af == null ? null : (android.view.WindowManager.LayoutParams) af.get(ws);
                if (lp == null || !"Launcher3".equals(String.valueOf(lp.getTitle()))) continue;
                java.lang.reflect.Field animF = findFieldRecursive(ws, "mWinAnimator");
                Object anim = animF == null ? null : animF.get(ws);
                java.lang.reflect.Field dsF = anim == null ? null : findFieldRecursive(anim, "mDrawState");
                java.lang.reflect.Field hidF = findFieldRecursive(ws, "mHidden");
                java.lang.reflect.Field polF = findFieldRecursive(ws, "mPolicyVisibility");
                System.out.println("SystemServerProbe: Launcher3 repair before hidden=" + (hidF != null ? hidF.get(ws) : "?")
                    + " drawState=" + (dsF != null ? dsF.get(anim) : "?")
                    + " policyVis=" + (polF != null ? polF.get(ws) : "?"));
                if (hidF != null && hidF.getBoolean(ws)) {
                    // isReadyForDisplay() requires isVisibleByPolicy(): mPolicyVisibility == 3.
                    // Our synthetic overlay never went through policy visibility, leaving 2.
                    if (polF != null && polF.getInt(ws) != 3) {
                        int oldPol = polF.getInt(ws);
                        polF.setInt(ws, 3);
                        System.out.println("SystemServerProbe: Launcher3 repair policyVisibility " + oldPol + " -> 3");
                    }
                    if (dsF != null) dsF.setInt(anim, 3); // READY_TO_SHOW -> performShowLocked path
                    System.out.println("SystemServerProbe: Launcher3 repair isReadyForDisplay=" + safeInvokeBool(ws, "isReadyForDisplay")
                        + " tokenVisible=" + safeTokenVisible(ws));
                    java.lang.reflect.Method ps = ws.getClass().getMethod("performShowLocked");
                    ps.setAccessible(true);
                    Object r = ps.invoke(ws);
                    System.out.println("SystemServerProbe: Launcher3 repair performShowLocked -> " + r
                        + " hidden=" + hidF.get(ws) + " drawStateAfter=" + (dsF != null ? dsF.get(anim) : "?")
                        + " policyVis=" + (polF != null ? polF.get(ws) : "?"));
                    try {
                        java.lang.reflect.Method sched = wms.getClass().getMethod("scheduleAnimationLocked");
                        sched.setAccessible(true);
                        sched.invoke(wms);
                    } catch (Throwable ig) {}
                    // WMS window focus normally comes through ViewRootImpl.windowFocusChanged(true);
                    // without it decor.hasWindowFocus() stays false and Launcher3 ignores clicks.
                    try {
                        Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
                        java.lang.reflect.Field sf = wmg.getDeclaredField("sDefaultWindowManager"); sf.setAccessible(true);
                        Object inst = sf.get(null);
                        java.lang.reflect.Field rf = wmg.getDeclaredField("mRoots"); rf.setAccessible(true);
                        java.util.List roots = (java.util.List) rf.get(inst);
                        for (Object vr : roots) {
                            java.lang.reflect.Field af2 = findFieldRecursive(vr, "mWindowAttributes");
                            if (af2 == null) continue;
                            android.view.WindowManager.LayoutParams wlp = (android.view.WindowManager.LayoutParams) af2.get(vr);
                            if (!"Launcher3".equals(String.valueOf(wlp.getTitle()))) continue;
                            java.lang.reflect.Method wfc = vr.getClass().getMethod("windowFocusChanged", boolean.class);
                            wfc.setAccessible(true);
                            wfc.invoke(vr, Boolean.TRUE);
                            java.lang.reflect.Field vf = findFieldRecursive(vr, "mView");
                            android.view.View vv = vf == null ? null : (android.view.View) vf.get(vr);
                            System.out.println("SystemServerProbe: Launcher3 repair windowFocusChanged(true) -> viewFocus=" + (vv != null && vv.hasWindowFocus()));
                            break;
                        }
                    } catch (Throwable tf) { System.out.println("SystemServerProbe: Launcher3 repair windowFocus FAIL " + tf); }
                    markGuestReady();
                }
                System.out.flush();
                return;
            }
            System.out.println("SystemServerProbe: Launcher3 repair window state not found");
        } catch (Throwable t) { System.out.println("SystemServerProbe: Launcher3 repair FAIL " + t); t.printStackTrace(System.out); }
    }
    static String ctxDiag(String tag, android.content.Context c) {
        if (c == null) return tag + "=null";
        String pkg = "?", data = "?";
        try { pkg = c.getPackageName(); } catch (Throwable t) { pkg = "ERR:" + t; }
        try { data = c.getDataDir().getAbsolutePath(); } catch (Throwable t) { data = "ERR:" + t.getMessage(); }
        boolean hasPkgInfo = false;
        try { java.lang.reflect.Field f = findFieldRecursive(c, "mPackageInfo"); hasPkgInfo = f != null && f.get(c) != null; } catch (Throwable ig) {}
        return tag + "{pkg=" + pkg + " data=" + data + " pkgInfo=" + hasPkgInfo + " cls=" + c.getClass().getSimpleName() + "}";
    }
    static void fixContextPackageInfo(android.content.Context c, android.content.Context donor) {
        try {
            if (c == null || donor == null) return;
            java.lang.reflect.Field df = findFieldRecursive(donor, "mPackageInfo");
            Object dpi = df == null ? null : df.get(donor);
            java.lang.reflect.Field cf = findFieldRecursive(c, "mPackageInfo");
            if (cf != null && cf.get(c) == null && dpi != null) {
                cf.setAccessible(true);
                cf.set(c, dpi);
                System.out.println("SystemServerProbe: context fix copied mPackageInfo into " + c.getClass().getSimpleName());
            }
            for (String fn : new String[]{"mBasePackageName", "mOpPackageName"}) {
                java.lang.reflect.Field f = findFieldRecursive(c, fn);
                if (f != null && f.getType() == String.class) {
                    f.setAccessible(true);
                    String cur = (String) f.get(c);
                    if (cur == null || cur.isEmpty() || "android".equals(cur)) { f.set(c, "com.android.launcher3"); System.out.println("SystemServerProbe: context fix " + fn + " " + cur + " -> com.android.launcher3"); }
                }
            }
        } catch (Throwable t) { System.out.println("SystemServerProbe: fixContextPackageInfo FAIL " + t); }
    }

    static final java.util.Map<String, Object[]> gGuestApps = new java.util.HashMap<>();
    static final Map<String, android.content.pm.PackageInfo> guestPackages = new HashMap<>();
    static final Map<android.content.ComponentName, java.util.List<android.content.IntentFilter>> gGuestIntentFilters = new HashMap<>();
    static String manifestClassName(String packageName, String name) {
        if (name == null || name.isEmpty()) return null;
        if (name.charAt(0) == '.') return packageName + name;
        if (name.indexOf('.') < 0) return packageName + "." + name;
        return name;
    }
    static String manifestAttr(org.xmlpull.v1.XmlPullParser parser, String name) {
        return parser.getAttributeValue("http://schemas.android.com/apk/res/android", name);
    }
    static void addManifestPattern(android.content.IntentFilter filter, String value, int type,
            boolean schemeSpecificPart) {
        if (value == null) return;
        try {
            if (schemeSpecificPart) filter.addDataSchemeSpecificPart(value, type);
            else filter.addDataPath(value, type);
        } catch (Throwable ignored) {}
    }
    static android.content.IntentFilter readGuestIntentFilter(org.xmlpull.v1.XmlPullParser parser) throws Exception {
        android.content.IntentFilter filter = new android.content.IntentFilter();
        String priority = manifestAttr(parser, "priority");
        if (priority != null) try { filter.setPriority(Integer.parseInt(priority)); } catch (NumberFormatException ignored) {}
        int outerDepth = parser.getDepth();
        int event;
        while ((event = parser.next()) != org.xmlpull.v1.XmlPullParser.END_DOCUMENT
                && (event != org.xmlpull.v1.XmlPullParser.END_TAG || parser.getDepth() > outerDepth)) {
            if (event != org.xmlpull.v1.XmlPullParser.START_TAG) continue;
            String tag = parser.getName();
            if ("action".equals(tag)) {
                String name = manifestAttr(parser, "name");
                if (name != null) filter.addAction(name);
            } else if ("category".equals(tag)) {
                String name = manifestAttr(parser, "name");
                if (name != null) filter.addCategory(name);
            } else if ("data".equals(tag)) {
                String scheme = manifestAttr(parser, "scheme");
                if (scheme != null) filter.addDataScheme(scheme);
                String ssp = manifestAttr(parser, "schemeSpecificPart");
                int sspType = manifestAttr(parser, "schemeSpecificPartPattern") != null
                        ? android.os.PatternMatcher.PATTERN_SIMPLE_GLOB
                        : manifestAttr(parser, "schemeSpecificPartPrefix") != null
                                ? android.os.PatternMatcher.PATTERN_PREFIX : android.os.PatternMatcher.PATTERN_LITERAL;
                if (ssp == null) ssp = manifestAttr(parser, "schemeSpecificPartPrefix");
                if (ssp == null) ssp = manifestAttr(parser, "schemeSpecificPartPattern");
                addManifestPattern(filter, ssp, sspType, true);
                String host = manifestAttr(parser, "host");
                if (host != null) {
                    String port = manifestAttr(parser, "port");
                    filter.addDataAuthority(host, port);
                }
                String path = manifestAttr(parser, "path");
                String prefix = manifestAttr(parser, "pathPrefix");
                String suffix = manifestAttr(parser, "pathSuffix");
                String pattern = manifestAttr(parser, "pathPattern");
                String advanced = manifestAttr(parser, "pathAdvancedPattern");
                addManifestPattern(filter, path, android.os.PatternMatcher.PATTERN_LITERAL, false);
                addManifestPattern(filter, prefix, android.os.PatternMatcher.PATTERN_PREFIX, false);
                addManifestPattern(filter, suffix, android.os.PatternMatcher.PATTERN_SUFFIX, false);
                addManifestPattern(filter, pattern, android.os.PatternMatcher.PATTERN_SIMPLE_GLOB, false);
                addManifestPattern(filter, advanced, android.os.PatternMatcher.PATTERN_ADVANCED_GLOB, false);
                String mime = manifestAttr(parser, "mimeType");
                if (mime != null) try { filter.addDataType(mime); } catch (android.content.IntentFilter.MalformedMimeTypeException ignored) {}
            }
        }
        return filter;
    }
    static void indexGuestIntentFilters(android.content.pm.PackageManager pm, String apkPath, String packageName) {
        try {
            pm.parseAndroidManifest(new java.io.File(apkPath), parser -> {
                try {
                    int event = parser.getEventType();
                    android.content.ComponentName current = null;
                    String currentTag = null;
                    while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                        if (event == org.xmlpull.v1.XmlPullParser.START_TAG) {
                            String tag = parser.getName();
                            if ("activity".equals(tag) || "activity-alias".equals(tag)
                                    || "service".equals(tag) || "receiver".equals(tag)
                                    || "provider".equals(tag)) {
                                String name = parser.getAttributeValue("http://schemas.android.com/apk/res/android", "name");
                                String className = manifestClassName(packageName, name);
                                current = className == null ? null : new android.content.ComponentName(packageName, className);
                                currentTag = tag;
                            } else if ("intent-filter".equals(tag) && current != null) {
                                android.content.IntentFilter filter = readGuestIntentFilter(parser);
                                java.util.List<android.content.IntentFilter> filters = gGuestIntentFilters.get(current);
                                if (filters == null) { filters = new java.util.ArrayList<>(); gGuestIntentFilters.put(current, filters); }
                                filters.add(filter);
                            }
                        } else if (event == org.xmlpull.v1.XmlPullParser.END_TAG) {
                            String tag = parser.getName();
                            if (tag != null && tag.equals(currentTag)) { current = null; currentTag = null; }
                        }
                        event = parser.next();
                    }
                } catch (Throwable t) { throw new RuntimeException("manifest intent-filter parse failed for " + apkPath, t); }
                return null;
            });
            int filterCount = 0;
            for (Map.Entry<android.content.ComponentName, java.util.List<android.content.IntentFilter>> e : gGuestIntentFilters.entrySet())
                if (packageName.equals(e.getKey().getPackageName())) filterCount += e.getValue().size();
            System.out.println("GuestManifest intent-filters indexed pkg=" + packageName + " filters=" + filterCount);
        } catch (Throwable t) {
            Throwable c = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            System.out.println("GuestManifest intent-filter parse FAIL pkg=" + packageName + " :: " + c);
        }
    }
    static void indexGuestPackages(android.content.Context ctx) {
        String dir = System.getenv("GUEST_APKS");
        if (dir == null || !guestPackages.isEmpty()) return;
        String[][] entries = {
            {"SystemUI", "com.android.systemui"}, {"Launcher3QuickStep", "com.android.launcher3"},
            {"Settings", "com.android.settings"}, {"Jelly", "org.lineageos.jelly"},
            {"LatinIME", "com.android.inputmethod.latin"}, {"PackageInstaller", "com.android.packageinstaller"},
            {"DocumentsUI", "com.android.documentsui"}, {"SettingsProvider", "com.android.providers.settings"},
            {"NetworkStack", "com.android.networkstack"}, {"InputDevices", "com.android.inputdevices"},
            {"SettingsIntelligence", "com.android.settings.intelligence"}, {"Dialer", "com.android.dialer"},
            {"Contacts", "com.android.contacts"}, {"ContactsProvider", "com.android.providers.contacts"},
            {"TeleService", "com.android.phone"},
            {"Telecom", "com.android.server.telecom"}, {"DownloadProvider", "com.android.providers.downloads"},
            {"DownloadProviderUi", "com.android.providers.downloads.ui"},
            {"ExternalStorageProvider", "com.android.externalstorage"},
            {"MediaProviderLegacy", "com.android.providers.media"}, {"webview", "com.android.webview"}
        };
        for (String[] entry : entries) {
            String path = new java.io.File(dir, entry[0] + ".apk").getAbsolutePath();
            int flags = android.content.pm.PackageManager.GET_ACTIVITIES
                    | android.content.pm.PackageManager.GET_RECEIVERS
                    | android.content.pm.PackageManager.GET_SERVICES
                    | android.content.pm.PackageManager.GET_PROVIDERS
                    | android.content.pm.PackageManager.GET_META_DATA
                    | android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS;
            android.content.pm.PackageInfo pi = ctx.getPackageManager().getPackageArchiveInfo(path, flags);
            if (pi == null || pi.applicationInfo == null)
                throw new IllegalStateException("Invalid guest manifest " + entry[0]);
            if (!entry[1].equals(pi.packageName))
                throw new IllegalStateException("Unexpected guest package " + entry[0] + ": " + pi.packageName + " expected " + entry[1]);
            pi.applicationInfo.sourceDir = pi.applicationInfo.publicSourceDir = path;
            if (guestPackages.put(pi.packageName, pi) != null)
                throw new IllegalStateException("Duplicate guest package " + pi.packageName);
            indexGuestIntentFilters(ctx.getPackageManager(), path, pi.packageName);
            System.out.println("GuestManifest " + pi.packageName + " activities="
                    + (pi.activities == null ? 0 : pi.activities.length)
                    + " services=" + (pi.services == null ? 0 : pi.services.length)
                    + " receivers=" + (pi.receivers == null ? 0 : pi.receivers.length)
                    + " providers=" + (pi.providers == null ? 0 : pi.providers.length)
                    + " version=" + pi.getLongVersionCode());
        }
    }

    static android.content.pm.ApplicationInfo guestApk(android.content.pm.ApplicationInfo original) {
        android.content.pm.PackageInfo pi = guestPackages.get(original.packageName);
        if (pi == null) return original;
        // Retain PMS-assigned identity, library paths and overlay configuration.
        android.content.pm.ApplicationInfo copy = new android.content.pm.ApplicationInfo(original);
        copy.sourceDir = copy.publicSourceDir = pi.applicationInfo.sourceDir;
        copy.className = pi.applicationInfo.className;
        copy.theme = pi.applicationInfo.theme;
        copy.metaData = pi.applicationInfo.metaData == null ? null : new android.os.Bundle(pi.applicationInfo.metaData);
        copy.splitSourceDirs = copy.splitPublicSourceDirs = null;
        return copy;
    }

    static android.content.pm.ApplicationInfo guestApplicationInfo(String packageName,
            android.content.pm.ApplicationInfo fallback) {
        android.content.pm.PackageInfo guest = guestPackages.get(packageName);
        if (guest == null) return fallback;
        android.content.pm.ApplicationInfo identity = fallback;
        if (identity == null) {
            identity = new android.content.pm.ApplicationInfo(guest.applicationInfo);
            try { identity.uid = android.system.Os.stat(guest.applicationInfo.sourceDir).st_uid; }
            catch (Throwable ignored) { identity.uid = android.os.Process.myUid(); }
        }
        return guestApk(identity);
    }

    static android.content.pm.PackageInfo guestPackageInfo(String packageName,
            android.content.pm.PackageInfo fallback) {
        android.content.pm.PackageInfo archived = guestPackages.get(packageName);
        if (archived == null) return fallback;
        android.os.Parcel parcel = android.os.Parcel.obtain();
        android.content.pm.PackageInfo result;
        try {
            archived.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            result = android.content.pm.PackageInfo.CREATOR.createFromParcel(parcel);
        } finally { parcel.recycle(); }
        android.content.pm.ApplicationInfo identity = fallback == null ? null : fallback.applicationInfo;
        result.applicationInfo = guestApplicationInfo(packageName, identity);
        if (result.activities != null) for (android.content.pm.ActivityInfo item : result.activities)
            item.applicationInfo = result.applicationInfo;
        if (result.receivers != null) for (android.content.pm.ActivityInfo item : result.receivers)
            item.applicationInfo = result.applicationInfo;
        if (result.services != null) for (android.content.pm.ServiceInfo item : result.services)
            item.applicationInfo = result.applicationInfo;
        if (result.providers != null) for (android.content.pm.ProviderInfo item : result.providers)
            item.applicationInfo = result.applicationInfo;
        return result;
    }

    static final java.util.Set<String> gLoggedGuestPmQueries =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    static Object addGuestPackagesToSlice(Object base, boolean applications) {
        try {
            Class<?> sliceClass = Class.forName("android.content.pm.ParceledListSlice");
            java.util.LinkedHashMap<String, Object> merged = new java.util.LinkedHashMap<>();
            if (base != null) {
                Object value = sliceClass.getMethod("getList").invoke(base);
                if (value instanceof java.util.List) for (Object item : (java.util.List) value) {
                    String packageName = item instanceof android.content.pm.PackageInfo
                            ? ((android.content.pm.PackageInfo) item).packageName
                            : item instanceof android.content.pm.ApplicationInfo
                                    ? ((android.content.pm.ApplicationInfo) item).packageName : null;
                    if (packageName != null) merged.put(packageName, item);
                }
            }
            for (String packageName : guestPackages.keySet()) {
                Object host = null;
                if (applications) host = hostApplicationInfo(packageName);
                else host = invokeHostPm(Class.forName("android.content.pm.IPackageManager")
                                .getMethod("getPackageInfo", String.class, long.class, int.class),
                        new Object[]{packageName, Long.valueOf(0L), Integer.valueOf(0)});
                Object item;
                if (applications) {
                    item = guestApplicationInfo(packageName,
                            host instanceof android.content.pm.ApplicationInfo
                                    ? (android.content.pm.ApplicationInfo) host : null);
                } else {
                    item = guestPackageInfo(packageName,
                            host instanceof android.content.pm.PackageInfo
                                    ? (android.content.pm.PackageInfo) host : null);
                }
                if (item != null) merged.put(packageName, item);
            }
            Object result = sliceClass.getConstructor(java.util.List.class)
                    .newInstance(new java.util.ArrayList<>(merged.values()));
            String key = applications ? "getInstalledApplications" : "getInstalledPackages";
            if (gLoggedGuestPmQueries.add(key))
                System.out.println("GuestPackageRegistry " + key + " host="
                        + (base == null ? 0 : merged.size() - guestPackages.size())
                        + " guest=" + guestPackages.size() + " total=" + merged.size());
            return result;
        } catch (Throwable t) {
            System.out.println("GuestPackageRegistry merge FAIL applications=" + applications + " :: " + t);
            return base;
        }
    }

    static android.content.pm.ApplicationInfo hostApplicationInfo(String packageName) {
        try {
            Object hpm = hostPackageManager();
            if (hpm == null) return null;
            Object value = Class.forName("android.content.pm.IPackageManager")
                    .getMethod("getApplicationInfo", String.class, long.class, int.class)
                    .invoke(hpm, packageName, 0L, 0);
            return value instanceof android.content.pm.ApplicationInfo
                    ? (android.content.pm.ApplicationInfo) value : null;
        } catch (Throwable ignored) { return null; }
    }

    static android.content.pm.ActivityInfo guestActivityInfo(android.content.ComponentName cn) throws Exception {
        android.content.pm.PackageInfo pi = guestPackages.get(cn.getPackageName());
        if (pi == null) return null;
        if (pi.activities != null) for (android.content.pm.ActivityInfo declaration : pi.activities) {
            if (!cn.getClassName().equals(declaration.name)) continue;
            android.content.pm.ActivityInfo result = new android.content.pm.ActivityInfo(declaration);
            result.applicationInfo = guestApplicationInfo(pi.packageName, hostApplicationInfo(pi.packageName));
            System.out.println("GuestManifest resolved " + cn.flattenToShortString());
            return result;
        }
        throw new android.content.pm.PackageManager.NameNotFoundException(cn.flattenToShortString());
    }

    static android.content.pm.ActivityInfo guestReceiverInfo(android.content.ComponentName cn) throws Exception {
        android.content.pm.PackageInfo pi = guestPackages.get(cn.getPackageName());
        if (pi != null && pi.receivers != null) for (android.content.pm.ActivityInfo declaration : pi.receivers) {
            if (cn.getClassName().equals(declaration.name)) {
                android.content.pm.ActivityInfo result = new android.content.pm.ActivityInfo(declaration);
                result.applicationInfo = guestApplicationInfo(pi.packageName, hostApplicationInfo(pi.packageName));
                return result;
            }
        }
        throw new android.content.pm.PackageManager.NameNotFoundException(cn.flattenToShortString());
    }

    static android.content.pm.ServiceInfo guestServiceInfo(android.content.ComponentName cn) throws Exception {
        android.content.pm.PackageInfo pi = guestPackages.get(cn.getPackageName());
        if (pi != null && pi.services != null) for (android.content.pm.ServiceInfo declaration : pi.services) {
            if (cn.getClassName().equals(declaration.name)) {
                android.content.pm.ServiceInfo result = new android.content.pm.ServiceInfo(declaration);
                result.applicationInfo = guestApplicationInfo(pi.packageName, hostApplicationInfo(pi.packageName));
                return result;
            }
        }
        throw new android.content.pm.PackageManager.NameNotFoundException(cn.flattenToShortString());
    }

    static android.content.pm.ProviderInfo guestProviderInfo(android.content.ComponentName cn) throws Exception {
        android.content.pm.PackageInfo pi = guestPackages.get(cn.getPackageName());
        if (pi != null && pi.providers != null) for (android.content.pm.ProviderInfo declaration : pi.providers) {
            if (cn.getClassName().equals(declaration.name)) {
                android.content.pm.ProviderInfo result = new android.content.pm.ProviderInfo(declaration);
                result.applicationInfo = guestApplicationInfo(pi.packageName, hostApplicationInfo(pi.packageName));
                return result;
            }
        }
        throw new android.content.pm.PackageManager.NameNotFoundException(cn.flattenToShortString());
    }

    static android.content.pm.ResolveInfo guestResolveInfo(android.content.pm.ResolveInfo original,
            String componentKind) {
        if (original == null) return null;
        try {
            android.os.Parcel parcel = android.os.Parcel.obtain();
            android.content.pm.ResolveInfo result;
            try {
                original.writeToParcel(parcel, 0);
                parcel.setDataPosition(0);
                result = android.content.pm.ResolveInfo.CREATOR.createFromParcel(parcel);
            } finally { parcel.recycle(); }
            android.content.ComponentName cn;
            if ("service".equals(componentKind) && result.serviceInfo != null)
                cn = new android.content.ComponentName(result.serviceInfo.packageName, result.serviceInfo.name);
            else if ("provider".equals(componentKind) && result.providerInfo != null)
                cn = new android.content.ComponentName(result.providerInfo.packageName, result.providerInfo.name);
            else if (result.activityInfo != null)
                cn = new android.content.ComponentName(result.activityInfo.packageName, result.activityInfo.name);
            else return original;
            if (!guestPackages.containsKey(cn.getPackageName())) return original;
            if ("service".equals(componentKind)) result.serviceInfo = guestServiceInfo(cn);
            else if ("provider".equals(componentKind)) result.providerInfo = guestProviderInfo(cn);
            else if ("receiver".equals(componentKind)) result.activityInfo = guestReceiverInfo(cn);
            else result.activityInfo = guestActivityInfo(cn);
            return result;
        } catch (Throwable ignored) { return original; }
    }

    static int guestIntentFlags(Object[] args) {
        if (args != null) for (Object arg : args) if (arg instanceof Number)
            return ((Number) arg).intValue();
        return 0;
    }
    static android.content.Intent guestResolveIntent(Object[] args) {
        if (args != null) for (Object arg : args) {
            if (arg instanceof android.content.Intent) return (android.content.Intent) arg;
            if (arg instanceof android.content.Intent[] && ((android.content.Intent[]) arg).length > 0)
                return ((android.content.Intent[]) arg)[0];
        }
        return null;
    }
    static android.content.pm.ResolveInfo makeGuestResolveInfo(android.content.ComponentName component,
            String componentKind, android.content.IntentFilter filter, int match) throws Exception {
        android.content.pm.ResolveInfo result = new android.content.pm.ResolveInfo();
        if ("service".equals(componentKind)) result.serviceInfo = guestServiceInfo(component);
        else if ("provider".equals(componentKind)) result.providerInfo = guestProviderInfo(component);
        else result.activityInfo = "receiver".equals(componentKind)
                    ? guestReceiverInfo(component) : guestActivityInfo(component);
        result.filter = filter;
        result.match = match;
        result.priority = filter == null ? 0 : filter.getPriority();
        result.isDefault = filter != null && filter.hasCategory(android.content.Intent.CATEGORY_DEFAULT);
        return result;
    }
    static java.util.List<android.content.pm.ResolveInfo> queryGuestComponents(android.content.Intent intent,
            String componentKind, int flags) {
        java.util.ArrayList<android.content.pm.ResolveInfo> result = new java.util.ArrayList<>();
        if (intent == null) return result;
        android.content.ComponentName explicit = intent.getComponent();
        String onlyPackage = intent.getPackage();
        if (explicit != null) onlyPackage = explicit.getPackageName();
        boolean defaultOnly = (flags & android.content.pm.PackageManager.MATCH_DEFAULT_ONLY) != 0;
        String type = null;
        try {
            android.content.Context ctx = gLauncherActivity instanceof android.content.Context
                    ? (android.content.Context) gLauncherActivity : null;
            type = intent.resolveTypeIfNeeded(ctx == null ? null : ctx.getContentResolver());
        } catch (Throwable ignored) {}
        for (android.content.pm.PackageInfo packageInfo : guestPackages.values()) {
            if (onlyPackage != null && !onlyPackage.equals(packageInfo.packageName)) continue;
            Object[] components;
            if ("service".equals(componentKind)) components = packageInfo.services;
            else if ("provider".equals(componentKind)) components = packageInfo.providers;
            else if ("receiver".equals(componentKind)) components = packageInfo.receivers;
            else components = packageInfo.activities;
            if (components == null) continue;
            for (Object value : components) {
                String className;
                boolean enabled;
                boolean exported;
                if (value instanceof android.content.pm.ServiceInfo) {
                    android.content.pm.ServiceInfo info = (android.content.pm.ServiceInfo) value;
                    className = info.name; enabled = info.enabled && info.applicationInfo.enabled; exported = info.exported;
                } else if (value instanceof android.content.pm.ProviderInfo) {
                    android.content.pm.ProviderInfo info = (android.content.pm.ProviderInfo) value;
                    className = info.name; enabled = info.enabled && info.applicationInfo.enabled; exported = info.exported;
                } else if (value instanceof android.content.pm.ActivityInfo) {
                    android.content.pm.ActivityInfo info = (android.content.pm.ActivityInfo) value;
                    className = info.name; enabled = info.enabled && info.applicationInfo.enabled; exported = info.exported;
                } else continue;
                if (!enabled) continue;
                android.content.ComponentName component = new android.content.ComponentName(packageInfo.packageName, className);
                if (explicit != null && !explicit.equals(component)) continue;
                boolean sameGuestPackage = packageInfo.packageName.equals(onlyPackage)
                        || packageInfo.packageName.equals(gGuestPkg);
                if (!exported && !sameGuestPackage) continue;
                java.util.List<android.content.IntentFilter> filters = gGuestIntentFilters.get(component);
                if (explicit != null) {
                    try { result.add(makeGuestResolveInfo(component, componentKind, null,
                            android.content.IntentFilter.MATCH_CATEGORY_EMPTY)); } catch (Throwable ignored) {}
                    continue;
                }
                if (filters == null) continue;
                for (android.content.IntentFilter filter : filters) {
                    if (defaultOnly && !filter.hasCategory(android.content.Intent.CATEGORY_DEFAULT)) continue;
                    int match = filter.match(intent.getAction(), type, intent.getScheme(), intent.getData(),
                            intent.getCategories(), "GuestPackageRegistry");
                    if (match < 0) continue;
                    try { result.add(makeGuestResolveInfo(component, componentKind, filter, match)); }
                    catch (Throwable t) { System.out.println("GuestPackageRegistry resolve component FAIL " + component + " :: " + t); }
                }
            }
        }
        java.util.Collections.sort(result, (left, right) -> {
            int priority = Integer.compare(right.priority, left.priority);
            if (priority != 0) return priority;
            int match = Integer.compare(right.match, left.match);
            if (match != 0) return match;
            return Boolean.compare(right.isDefault, left.isDefault);
        });
        return result;
    }
    static Object overlayGuestResolveSlice(Object base, String componentKind, Object[] args) {
        try {
            Class<?> sliceClass = Class.forName("android.content.pm.ParceledListSlice");
            java.util.ArrayList<Object> merged = new java.util.ArrayList<>();
            java.util.HashSet<String> seen = new java.util.HashSet<>();
            Object value = base == null ? null : sliceClass.getMethod("getList").invoke(base);
            if (value instanceof java.util.List) for (Object item : (java.util.List) value) {
                Object copy = item instanceof android.content.pm.ResolveInfo
                        ? guestResolveInfo((android.content.pm.ResolveInfo) item, componentKind) : item;
                merged.add(copy);
                if (copy instanceof android.content.pm.ResolveInfo) {
                    android.content.pm.ResolveInfo ri = (android.content.pm.ResolveInfo) copy;
                    android.content.ComponentName cn = resolveInfoComponent(ri, componentKind);
                    if (cn != null) seen.add(cn.flattenToString());
                }
            }
            android.content.Intent intent = guestResolveIntent(args);
            if (intent != null) for (android.content.pm.ResolveInfo ri : queryGuestComponents(intent, componentKind, guestIntentFlags(args))) {
                android.content.ComponentName cn = resolveInfoComponent(ri, componentKind);
                if (cn != null && seen.add(cn.flattenToString())) merged.add(ri);
            }
            return sliceClass.getConstructor(java.util.List.class).newInstance(merged);
        } catch (Throwable t) {
            System.out.println("GuestPackageRegistry resolve overlay FAIL kind=" + componentKind + " :: " + t);
            return base;
        }
    }

    static android.content.ComponentName resolveInfoComponent(android.content.pm.ResolveInfo info, String kind) {
        if (info == null) return null;
        if ("service".equals(kind) && info.serviceInfo != null)
            return new android.content.ComponentName(info.serviceInfo.packageName, info.serviceInfo.name);
        if ("provider".equals(kind) && info.providerInfo != null)
            return new android.content.ComponentName(info.providerInfo.packageName, info.providerInfo.name);
        if (info.activityInfo != null) return new android.content.ComponentName(info.activityInfo.packageName, info.activityInfo.name);
        return null;
    }
    static android.content.pm.ResolveInfo overlayGuestResolve(android.content.pm.ResolveInfo base,
            String componentKind, Object[] args) {
        android.content.pm.ResolveInfo guest = guestResolveIntent(args) == null ? null
                : queryGuestComponents(guestResolveIntent(args), componentKind, guestIntentFlags(args)).stream().findFirst().orElse(null);
        if (base == null) return guest;
        android.content.ComponentName baseComponent = resolveInfoComponent(base, componentKind);
        if (baseComponent != null && guestPackages.containsKey(baseComponent.getPackageName()))
            return guestResolveInfo(base, componentKind);
        return guest == null ? base : guest;
    }
    static volatile Object gGuestActivity;
    static volatile Object gGuestDecor;
    static volatile String gGuestPkg = "";
    static volatile Object gGuestApp = null;
    static volatile Object gGuestPrevInitialApp = null;
    static volatile android.app.Instrumentation gHostInstrumentation;
    static volatile boolean gGuestFinishRequested = false;
    static volatile boolean gGuestFinishAffinity = false;
    static volatile int gGuestFinishResultCode = android.app.Activity.RESULT_CANCELED;
    static volatile android.content.Intent gGuestFinishResultData = null;
    static volatile boolean gGuestLaunchBusy = false;
    static void requestGuestFinish(String source, String method, Object[] args) {
        android.app.Activity current = gGuestActivity instanceof android.app.Activity
                ? (android.app.Activity) gGuestActivity : null;
        if (current == null || gGuestFinishRequested) return;
        android.content.Intent result = null;
        int resultCode = android.app.Activity.RESULT_CANCELED;
        if (args != null) for (Object arg : args) {
            if (arg instanceof android.content.Intent) result = (android.content.Intent) arg;
            else if (arg instanceof Integer) resultCode = ((Integer) arg).intValue();
        }
        gGuestFinishRequested = true;
        gGuestFinishAffinity = method.equals("finishActivityAffinity");
        gGuestFinishResultCode = resultCode;
        gGuestFinishResultData = result;
        System.out.println("SystemServerProbe: " + source + "." + method + " requested by "
                + current.getClass().getName() + " result=" + resultCode + " data=" + result);
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            if (gGuestActivity != current || !gGuestFinishRequested) return;
            android.content.Intent prev = gGuestBackStack.pollLast();
            if (prev != null) {
                android.content.ComponentName pc = prev.getComponent();
                System.out.println("SystemServerProbe: finish -> resume guest " + pc);
                gGuestPopDepth++;
                launchGuestActivity(pc == null ? null : pc.flattenToString(), prev);
            } else closeGuestActivity(false);
        });
    }

    static Object getFieldRecursive(Object obj, String name) {
        if (obj == null) return null;
        java.lang.reflect.Field f = cachedField(obj.getClass(), name);
        if (f == null) return null;
        try { return f.get(obj); } catch (Throwable ignore) { return null; }
    }
    static String safeViewText(android.view.View v) {
        try {
            if (v instanceof android.widget.TextView) return String.valueOf(((android.widget.TextView) v).getText());
            Object cd = v.getContentDescription();
            if (cd != null) return "desc:" + cd;
        } catch (Throwable ig) {}
        return "";
    }
    static String tagComponentString(Object tag) {
        if (tag == null) return null;
        String cls = tag.getClass().getName();
        if (cls.endsWith("FolderInfo")) return null;
        try {
            Object comp = getFieldRecursive(tag, "componentName");
            if (comp instanceof android.content.ComponentName) return ((android.content.ComponentName) comp).flattenToShortString();
            Object cn = getFieldRecursive(tag, "targetComponent");
            if (cn instanceof android.content.ComponentName) return ((android.content.ComponentName) cn).flattenToShortString();
            Object intent = getFieldRecursive(tag, "intent");
            if (intent instanceof android.content.Intent) {
                android.content.Intent in = (android.content.Intent) intent;
                if (in.getComponent() != null) return in.getComponent().flattenToShortString();
                if (in.getPackage() != null) return "PKG:" + in.getPackage();
            }
            Object pkg = getFieldRecursive(tag, "packageName");
            if (pkg instanceof String && !((String) pkg).isEmpty()) return "PKG:" + pkg;
        } catch (Throwable t) { }
        return null;
    }
    static void debugTagFields(Object tag) {
        try {
            if (tag == null) return;
            Class<?> c = tag.getClass();
            StringBuilder sb = new StringBuilder();
            while (c != null && c != Object.class) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    try {
                        f.setAccessible(true);
                        Object v = f.get(tag);
                        if (v instanceof android.content.ComponentName || v instanceof android.content.Intent || v instanceof String || v instanceof android.os.UserHandle) {
                            sb.append(f.getName()).append('=').append(v).append(' ');
                        }
                    } catch (Throwable ig) {}
                }
                c = c.getSuperclass();
            }
            System.out.println("SystemServerProbe: GuestLaunch tagFields " + tag.getClass().getName() + " :: " + sb);
        } catch (Throwable t) { }
    }
    static android.view.View findTaggedAppView(android.view.View root, int x, int y, int depth) {
        if (root == null || depth > 40 || root.getVisibility() != android.view.View.VISIBLE) return null;
        if (root instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) root;
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                android.view.View c = vg.getChildAt(i);
                if (c == null || c.getVisibility() != android.view.View.VISIBLE) continue;
                int[] loc = new int[2];
                c.getLocationOnScreen(loc);
                int w = c.getWidth(), h = c.getHeight();
                if (w <= 0 || h <= 0) continue;
                if (x >= loc[0] && x < loc[0] + w && y >= loc[1] && y < loc[1] + h) {
                    android.view.View r = findTaggedAppView(c, x, y, depth + 1);
                    if (r != null) return r;
                }
            }
        }
        Object tag = root.getTag();
        if (tag != null) {
            String tn = tag.getClass().getName();
            if (tn.startsWith("com.android.launcher3.model.data.") || tn.startsWith("com.android.launcher3.shortcuts.") || tn.startsWith("com.android.launcher3.widget.")) {
                if (!tn.endsWith("FolderInfo")) return root;
            }
        }
        return null;
    }
    static void tryGuestLaunchOnTap(int x, int y) {
        if (gGuestLaunchBusy) return;
        if (gGuestActivity != null) return;
        try {
            android.view.View root = (gLauncherDecor instanceof android.view.View) ? (android.view.View) gLauncherDecor : null;
            if (root == null) return;
            android.view.View hit = findTaggedAppView(root, x, y, 0);
            if (hit == null) return;
            Object tag = hit.getTag();
            String comp = tagComponentString(tag);
            System.out.println("SystemServerProbe: GuestLaunch tap x=" + x + " y=" + y + " view=" + hit.getClass().getSimpleName() + " tag=" + (tag == null ? "null" : tag.getClass().getName()) + " comp=" + comp + " text=" + safeViewText(hit));
            if (comp == null) { debugTagFields(tag); return; }
            launchGuestActivity(comp, null);
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: GuestLaunch tap FAIL " + t);
            t.printStackTrace(System.out);
        }
    }
    static void guestSetInitialApplication(Object app) {
        try {
            Object at = Class.forName("android.app.ActivityThread").getMethod("currentActivityThread").invoke(null);
            java.lang.reflect.Field f = at.getClass().getDeclaredField("mInitialApplication");
            f.setAccessible(true);
            f.set(at, app);
        } catch (Throwable t) { System.out.println("SystemServerProbe: GuestLaunch setInitialApplication FAIL " + t); }
    }
    static final java.util.Set<String> gTaskRootPatched = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    // Synthetic guest activities have no task in WMS, so Activity.isTaskRoot() is false and system
    // apps (Settings: "Activity has been started, finishing") restart/exit. Route isTopOfTask to true.
    static void forceTaskRoot(Object activity) {
        try {
            Class<?> ac = android.app.Activity.class;
            java.lang.reflect.Field fc = null;
            for (java.lang.reflect.Field f : ac.getDeclaredFields()) {
                if (f.getName().equals("mWindowControllerCallback")) { fc = f; break; }
            }
            if (fc == null) { System.out.println("SystemServerProbe: taskRoot controller field not found"); return; }
            fc.setAccessible(true);
            Object orig = fc.get(activity);
            if (orig == null) { System.out.println("SystemServerProbe: taskRoot controller null"); return; }
            if (orig instanceof java.lang.reflect.Proxy) {
                java.lang.reflect.InvocationHandler h0 = java.lang.reflect.Proxy.getInvocationHandler(orig);
                if (h0 instanceof TaskRootHandler) return;
            }
            Class<?> iface = null;
            for (Class<?> i : orig.getClass().getInterfaces()) if (i.getName().endsWith("WindowControllerCallback")) iface = i;
            if (iface == null) { System.out.println("SystemServerProbe: taskRoot iface not found in " + orig.getClass()); return; }
            Object prox = java.lang.reflect.Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, new TaskRootHandler(orig));
            fc.set(activity, prox);
            System.out.println("SystemServerProbe: taskRoot patched activity=" + activity.getClass().getName() + " isTaskRoot=" + ((android.app.Activity) activity).isTaskRoot());
        } catch (Throwable t) { System.out.println("SystemServerProbe: taskRoot patch FAIL " + t); }
    }
    static class TaskRootHandler implements java.lang.reflect.InvocationHandler {
        final Object orig;
        TaskRootHandler(Object o) { orig = o; }
        @Override public Object invoke(Object proxy, java.lang.reflect.Method m, Object[] args) throws Throwable {
            if (m.getName().equals("isTopOfTask") || m.getName().equals("isTaskRoot")) return Boolean.TRUE;
            try {
                java.lang.reflect.Method mm = orig.getClass().getMethod(m.getName(), m.getParameterTypes());
                mm.setAccessible(true);
                return mm.invoke(orig, args);
            } catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
            catch (Throwable t) { throw new java.lang.reflect.UndeclaredThrowableException(t); }
        }
    }
    // --- startActivity() from inside guest apps (Files -> FilesActivity, Settings sub-activities, Dialer tabs...).
    // There is no real task/ActivityRecord, so Instrumentation.execStartActivity is intercepted: the target
    // component is launched as the next in-process guest activity; BACK walks the recorded history.
    public static class GuestInstrumentation extends android.app.Instrumentation {
        @Override public ActivityResult execStartActivity(android.content.Context who, android.os.IBinder contextThread, android.os.IBinder token, android.app.Activity target, android.content.Intent intent, int requestCode, android.os.Bundle options) {
            if (guestStartActivity(who, intent)) return null;
            return super.execStartActivity(who, contextThread, token, target, intent, requestCode, options);
        }
        @Override public ActivityResult execStartActivity(android.content.Context who, android.os.IBinder contextThread, android.os.IBinder token, android.app.Activity target, android.content.Intent intent, int requestCode, android.os.Bundle options, boolean ignoreTargetSecurity, int userId) {
            if (guestStartActivity(who, intent)) return null;
            return super.execStartActivity(who, contextThread, token, target, intent, requestCode, options, ignoreTargetSecurity, userId);
        }
        @Override public ActivityResult execStartActivity(android.content.Context who, android.os.IBinder contextThread, android.os.IBinder token, String target, android.content.Intent intent, int requestCode, android.os.Bundle options) {
            if (guestStartActivity(who, intent)) return null;
            return super.execStartActivity(who, contextThread, token, target, intent, requestCode, options);
        }
        @Override public ActivityResult execStartActivity(android.content.Context who, android.os.IBinder contextThread, android.os.IBinder token, String target, android.content.Intent intent, int requestCode, android.os.Bundle options, android.os.UserHandle user) {
            if (guestStartActivity(who, intent)) return null;
            return super.execStartActivity(who, contextThread, token, target, intent, requestCode, options, user);
        }
    }
    static final java.util.ArrayDeque<android.content.Intent> gGuestBackStack = new java.util.ArrayDeque<>();
    static final java.util.concurrent.ConcurrentHashMap<String, Integer> gGuestPackageUids = new java.util.concurrent.ConcurrentHashMap<>();
    static android.content.Intent gGuestCurrentIntent;
    static volatile int gGuestPopDepth = 0;
    static boolean guestStartActivity(android.content.Context who, android.content.Intent intent) {
        try {
            if (intent == null) return false;
            android.content.Intent in = new android.content.Intent(intent);
            String action = in.getAction();
            if ("android.settings.WIFI_SETTINGS".equals(action)
                    || "android.settings.panel.action.WIFI".equals(action)) {
                android.content.Context host = gLauncherActivity instanceof android.content.Context
                        ? (android.content.Context) gLauncherActivity : null;
                if (host == null || gHostInstrumentation == null) return false;
                in.setComponent(null);
                in.setPackage(null);
                in.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                Object at = Class.forName("android.app.ActivityThread").getMethod("currentActivityThread").invoke(null);
                java.lang.reflect.Field inf = Class.forName("android.app.ActivityThread").getDeclaredField("mInstrumentation");
                inf.setAccessible(true);
                Object active = inf.get(at);
                try {
                    inf.set(at, gHostInstrumentation);
                    host.startActivity(in);
                    System.out.println("SystemServerProbe: delegated guest Wi-Fi settings to host Android action=" + action);
                    return true;
                } finally { if (active != null) inf.set(at, active); }
            }
            android.content.pm.ResolveInfo ri = who.getPackageManager().resolveActivity(in, 0);
            if (ri == null || ri.activityInfo == null) {
                if (in.getComponent() == null) return false;
            } else if (in.getComponent() == null) {
                in.setClassName(ri.activityInfo.packageName, ri.activityInfo.name);
            }
            android.content.ComponentName cn = in.getComponent();
            if (cn == null) return false;
            System.out.println("SystemServerProbe: GuestStart " + cn.flattenToShortString() + " from=" + (who instanceof android.app.Activity ? who.getClass().getName() : who) + " inApp=" + (gGuestActivity != null));
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                launchGuestActivity(cn.flattenToString(), in);
            }, 80L);
            return true;
        } catch (Throwable t) { System.out.println("SystemServerProbe: GuestStart FAIL " + t); return false; }
    }
    static void repairGuestWindowVisibility(final String title) {
        try {
            Object wms = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "window");
            java.lang.reflect.Field mf = findFieldRecursive(wms, "mWindowMap");
            java.util.Map map = mf == null ? null : (java.util.Map) mf.get(wms);
            if (map == null) { System.out.println("SystemServerProbe: GuestWindow repair no map"); return; }
            for (Object ws : map.values()) {
                Object lpObj = getFieldRecursive(ws, "mAttrs");
                android.view.WindowManager.LayoutParams lp = (android.view.WindowManager.LayoutParams) lpObj;
                if (lp == null || !title.equals(String.valueOf(lp.getTitle()))) continue;
                Object anim = getFieldRecursive(ws, "mWinAnimator");
                Object dsFObj = null;
                java.lang.reflect.Field dsF = anim == null ? null : findFieldRecursive2(anim.getClass(), "mDrawState");
                java.lang.reflect.Field hidF = findFieldRecursive2(ws.getClass(), "mHidden");
                java.lang.reflect.Field polF = findFieldRecursive2(ws.getClass(), "mPolicyVisibility");
                boolean hidden = hidF != null && hidF.getBoolean(ws);
                System.out.println("SystemServerProbe: GuestWindow repair title=" + title + " hidden=" + hidden + " drawState=" + (dsF != null && anim != null ? dsF.get(anim) : "?") + " policyVis=" + (polF != null ? polF.get(ws) : "?"));
                if (hidden) {
                    if (polF != null && polF.getInt(ws) != 3) {
                        polF.setAccessible(true);
                        polF.setInt(ws, 3);
                    }
                    if (dsF != null && anim != null) { dsF.setAccessible(true); dsF.setInt(anim, 3); }
                    java.lang.reflect.Method ps = ws.getClass().getMethod("performShowLocked");
                    ps.setAccessible(true);
                    Object r = ps.invoke(ws);
                    try {
                        java.lang.reflect.Method sched = wms.getClass().getMethod("scheduleAnimationLocked");
                        sched.setAccessible(true);
                        sched.invoke(wms);
                    } catch (Throwable ig) {}
                    System.out.println("SystemServerProbe: GuestWindow repair performShowLocked -> " + r);
                }
                break;
            }
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            java.lang.reflect.Field sf = wmg.getDeclaredField("sDefaultWindowManager"); sf.setAccessible(true);
            Object inst = sf.get(null);
            java.lang.reflect.Field rf = wmg.getDeclaredField("mRoots"); rf.setAccessible(true);
            java.util.List roots = (java.util.List) rf.get(inst);
            for (Object vr : roots) {
                Object af2 = getFieldRecursive(vr, "mWindowAttributes");
                android.view.WindowManager.LayoutParams wlp = (android.view.WindowManager.LayoutParams) af2;
                if (wlp == null || !title.equals(String.valueOf(wlp.getTitle()))) continue;
                java.lang.reflect.Method wfc = vr.getClass().getMethod("windowFocusChanged", boolean.class);
                wfc.setAccessible(true);
                wfc.invoke(vr, Boolean.TRUE);
                Object vv = getFieldRecursive(vr, "mView");
                if (vv instanceof android.view.View) {
                    ((android.view.View) vv).requestFocus();
                    ((android.view.View) vv).dispatchWindowFocusChanged(true);
                }
                System.out.println("SystemServerProbe: GuestWindow repair focus title=" + title);
                break;
            }
        } catch (Throwable t) { System.out.println("SystemServerProbe: GuestWindow repair FAIL " + t); }
    }
    static java.lang.reflect.Field findFieldRecursive2(Class<?> c, String name) {
        return cachedField(c, name);
    }
    static Object hostPackageManager() {
        try {
            Object hostSm = gHostServiceManager;
            if (hostSm == null) return null;
            Object b = hostSm.getClass().getMethod("getService", String.class).invoke(hostSm, "package");
            if (!(b instanceof IBinder)) return null;
            Class<?> stub = Class.forName("android.content.pm.IPackageManager$Stub");
            return stub.getMethod("asInterface", IBinder.class).invoke(null, b);
        } catch (Throwable t) { return null; }
    }
    static int hostPackageUid(String packageName) {
        if (packageName == null || packageName.isEmpty()) return -1;
        Integer known = gGuestPackageUids.get(packageName);
        if (known != null) return known.intValue();
        try {
            Object hpm = hostPackageManager();
            if (hpm == null) return -1;
            Object value = Class.forName("android.content.pm.IPackageManager")
                    .getMethod("getPackageUid", String.class, long.class, int.class)
                    .invoke(hpm, packageName, 0L, 0);
            return value instanceof Number ? ((Number) value).intValue() : -1;
        } catch (Throwable t) { return -1; }
    }
    static volatile long gLauncherStartedMs = 0, gLauncherResumedMs = 0;
    static final boolean gDeferredTestBypass = false;
    static volatile String gDeferredGuestSpec = null;
    static volatile android.content.Intent gDeferredGuestIntent = null;
    static volatile boolean gDeferredRetryScheduled = false;
    static volatile long gDeferredSinceMs = 0;
    static boolean launcherReadyForGuestLaunch() {
        long now = android.os.SystemClock.uptimeMillis();
        if (gLauncherResumedMs == 0) {
            if (gDeferredSinceMs != 0 && now - gDeferredSinceMs > 20000L) return true;
            if (gLauncherStartedMs == 0 || now - gLauncherStartedMs < 20000L) return false;
            return true;
        }
        if (now - gLauncherResumedMs < 1200L) return false;
        if (now - gLauncherResumedMs > 10000L) return true;
        try {
            if (gLauncherActivity == null || gLauncherSuiCl == null) return false;
            Class<?> appStateCls = Class.forName("com.android.launcher3.LauncherAppState", true, (ClassLoader) gLauncherSuiCl);
            Object appState = appStateCls.getMethod("getInstance", android.content.Context.class).invoke(null, (android.content.Context) gLauncherActivity);
            Object model = appStateCls.getMethod("getModel").invoke(appState);
            Object loaded = model.getClass().getMethod("isModelLoaded").invoke(model);
            return loaded instanceof Boolean && ((Boolean) loaded).booleanValue();
        } catch (Throwable t) { return false; }
    }
    static void scheduleDeferredGuestLaunch() {
        if (gDeferredRetryScheduled) return;
        gDeferredRetryScheduled = true;
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                gDeferredRetryScheduled = false;
                String sp = gDeferredGuestSpec;
                android.content.Intent in = gDeferredGuestIntent;
                if (sp == null) return;
                if (gGuestLaunchBusy || !launcherReadyForGuestLaunch()) {
                    scheduleDeferredGuestLaunch();
                    return;
                }
                gDeferredGuestSpec = null;
                gDeferredGuestIntent = null;
                gDeferredSinceMs = 0;
                System.out.println("SystemServerProbe: GuestLaunch deferred -> now starting spec=" + sp);
                launchGuestActivity(sp, in);
            }
        }, 400L);
    }

    static synchronized Object[] ensureGuestApplication(String packageName,
            android.content.pm.ApplicationInfo suppliedInfo) throws Exception {
        android.content.pm.ApplicationInfo appInfo = suppliedInfo == null
                ? guestApplicationInfo(packageName, hostApplicationInfo(packageName))
                : guestApk(new android.content.pm.ApplicationInfo(suppliedInfo));
        if (appInfo == null) throw new IllegalStateException("No guest ApplicationInfo for " + packageName);
        if (appInfo.uid > 0 && appInfo.uid != 1000) gGuestPackageUids.put(packageName, Integer.valueOf(appInfo.uid));
        String dataRoot = System.getenv("ANDROID_DATA");
        if (dataRoot == null || dataRoot.isEmpty()) dataRoot = "/data/user/0/dev.silver.shell/files";
        java.io.File appData = new java.io.File(dataRoot, "guest_apps/" + packageName);
        for (String sub : new String[]{"", "/files", "/cache", "/databases", "/shared_prefs", "/code_cache", "/no_backup"}) {
            java.io.File d = new java.io.File(appData, sub);
            d.mkdirs(); d.setReadable(true, false); d.setWritable(true, false); d.setExecutable(true, false);
        }
        appInfo.dataDir = appData.getAbsolutePath();
        try { setField(appInfo, "credentialProtectedDataDir", appData.getAbsolutePath()); } catch (Throwable ignored) {}
        try { setField(appInfo, "deviceProtectedDataDir", appData.getAbsolutePath()); } catch (Throwable ignored) {}
        Object[] cached = gGuestApps.get(packageName);
        if (cached != null && cached.length >= 2 && cached[0] != null && cached[1] instanceof android.app.Application)
        {
            setSyntheticProcessIdentity(packageName, appInfo, cached[0]);
            return new Object[]{cached[0], cached[1], appInfo};
        }
        String apkPath = appInfo.sourceDir;
        if (apkPath == null || apkPath.isEmpty()) throw new IllegalStateException("No guest APK for " + packageName);
        Class<?> atCls = Class.forName("android.app.ActivityThread");
        Object at = atCls.getMethod("currentActivityThread").invoke(null);
        Class<?> compatCls = Class.forName("android.content.res.CompatibilityInfo");
        Object compat = compatCls.getField("DEFAULT_COMPATIBILITY_INFO").get(null);
        Object loadedApk = atCls.getMethod("getPackageInfoNoCheck", android.content.pm.ApplicationInfo.class, compatCls)
                .invoke(at, appInfo, compat);
        setSyntheticProcessIdentity(packageName, appInfo, loadedApk);
        ClassLoader appCl = new SuiClassLoader(apkPath, ClassLoader.getSystemClassLoader());
        java.lang.reflect.Field clF = findFieldRecursive(loadedApk, "mClassLoader");
        if (clF != null) { clF.setAccessible(true); clF.set(loadedApk, appCl); }
        java.lang.reflect.Method makeApp = loadedApk.getClass().getDeclaredMethod("makeApplication", boolean.class,
                Class.forName("android.app.Instrumentation"));
        makeApp.setAccessible(true);
        Object prevInit = null;
        try {
            java.lang.reflect.Field mia = atCls.getDeclaredField("mInitialApplication");
            mia.setAccessible(true); prevInit = mia.get(at); mia.set(at, null);
        } catch (Throwable ignored) {}
        android.app.Application app;
        try { app = (android.app.Application) makeApp.invoke(loadedApk, false, null); }
        finally {
            if (prevInit != null) try {
                java.lang.reflect.Field mia = atCls.getDeclaredField("mInitialApplication");
                mia.setAccessible(true); mia.set(at, prevInit);
            } catch (Throwable ignored) {}
        }
        if (app == null) throw new IllegalStateException("LoadedApk.makeApplication returned null for " + packageName);
        try {
            android.content.Context base = app.getBaseContext();
            android.content.Context dp = base.createDeviceProtectedStorageContext();
            boolean webViewApp = "org.lineageos.jelly".equals(packageName) || "com.silver.aosptest".equals(packageName)
                    || "com.android.browser".equals(packageName) || "org.mozilla.firefox".equals(packageName);
            if (!webViewApp) {
                java.lang.reflect.Field mb = findFieldRecursive(app, "mBase");
                if (mb != null) mb.set(app, dp);
                if (dp.getApplicationContext() != app) {
                    java.lang.reflect.Field loc = findFieldRecursive(dp, "mOuterContext");
                    if (loc != null) loc.set(dp, app);
                }
            }
        } catch (Throwable t) { System.out.println("SystemServerProbe: GuestApplication context setup FAIL pkg=" + packageName + " :: " + t); }
        gGuestApps.put(packageName, new Object[]{loadedApk, app});
        guestSetInitialApplication(app);
        try { applyGuestConfiguration(gGuestFontScale, gGuestNight); } catch (Throwable ignored) {}
        try { app.onCreate(); System.out.println("SystemServerProbe: GuestApplication onCreate OK pkg=" + packageName); }
        catch (Throwable t) {
            Throwable c = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: GuestApplication onCreate FAIL pkg=" + packageName + " :: " + c);
            c.printStackTrace(System.out);
        }
        return new Object[]{loadedApk, app, appInfo};
    }
    static volatile boolean gWebViewBypassTried = false;
    // WebViewFactory refuses to run when Process.myUid() looks privileged (guest apps run with
    // virtual uid 1000) and WebViewUpdateService refuses Binder.getCallingUid()==SYSTEM_UID.
    // Temporarily act as the app's own uid and install the provider directly.
    static void installWebViewBypass(int appUid) {
        if (gWebViewBypassTried) return;
        gWebViewBypassTried = true;
        int prevUid = 1000;
        try {
            Class<?> wvf = Class.forName("android.webkit.WebViewFactory");
            java.lang.reflect.Field spi = wvf.getDeclaredField("sProviderInstance"); spi.setAccessible(true);
            if (spi.get(null) != null) return;
            Class<?> wvd = Class.forName("android.webkit.WebViewDelegate");
            java.lang.reflect.Constructor<?> ctor = wvd.getDeclaredConstructor(); ctor.setAccessible(true);
            Object delegate = ctor.newInstance();
            try { prevUid = android.os.Binder.getCallingUid(); } catch (Throwable ig) {}
            int useUid = 1000; // system uid view: guest PMS package-visibility hides com.android.webview from app uids
            VirtualUid.setUid(useUid);
            try {
                java.lang.reflect.Method gpc = wvf.getDeclaredMethod("getProviderClass"); gpc.setAccessible(true);
                Class<?> providerClass = (Class<?>) gpc.invoke(null);
                java.lang.reflect.Method create = providerClass.getMethod("create", wvd);
                Object provider = create.invoke(null, delegate);
                spi.set(null, provider);
                System.out.println("SystemServerProbe: WebView provider installed bypassing privileged check uid=" + useUid + " -> " + provider);
            } finally {
                VirtualUid.setUid(prevUid);
            }
        } catch (Throwable t) {
            gWebViewBypassTried = false;
            Throwable c = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: WebView bypass FAIL " + c);
            c.printStackTrace(System.out);
        }
    }
    static void scheduleGuestAppearWatch(final String pkgAtStart) {
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            int n = 0;
            @Override public void run() {
                try {
                    if (gGuestActivity == null || !pkgAtStart.equals(gGuestPkg)) return;
                    if (guestAppWindowShown()) { gGpuWatchLast = 0; gpuWatchWindows(); return; }
                    if (n++ < 80) h.postDelayed(this, 20L);
                } catch (Throwable ig) {}
            }
        }, 20L);
    }
    static boolean launchGuestActivity(String spec, android.content.Intent incoming) {
        if (gGuestLaunchBusy) return false;
        flushPendingGuestRemoval();
        // Launching a guest app while Launcher3's launcher-loader is still starting up races its
        // Application/model init and can kill launcher-loader (empty desktop). Queue the launch.
        if (gGuestActivity == null && !gDeferredTestBypass && gDeferredSinceMs == 0 && !launcherReadyForGuestLaunch()
                && (gLauncherStartedMs != 0 || gLauncherResumedMs == 0)) {
            gDeferredGuestSpec = spec;
            gDeferredGuestIntent = incoming != null ? new android.content.Intent(incoming) : null;
            if (gDeferredSinceMs == 0) gDeferredSinceMs = android.os.SystemClock.uptimeMillis();
            System.out.println("SystemServerProbe: GuestLaunch deferred until Launcher3 model ready spec=" + spec);
            scheduleDeferredGuestLaunch();
            return true;
        }
        final boolean inPop = gGuestPopDepth > 0;
        if (inPop) gGuestPopDepth--;
        gGuestLaunchBusy = true;
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getMethod("currentActivityThread").invoke(null);
            Object pm = Class.forName("android.app.AppGlobals").getMethod("getPackageManager").invoke(null);
            Class<?> ipmCls = Class.forName("android.content.pm.IPackageManager");
            android.content.Intent intent = incoming != null ? new android.content.Intent(incoming) : new android.content.Intent();
            final android.content.Intent previousIntent = gGuestCurrentIntent != null ? new android.content.Intent(gGuestCurrentIntent) : null;

            android.content.ComponentName cn = intent.getComponent();
            if (cn == null && spec != null && !spec.startsWith("PKG:")) cn = android.content.ComponentName.unflattenFromString(spec);
            String pkg = cn != null ? cn.getPackageName() : (spec != null && spec.startsWith("PKG:") ? spec.substring(4) : intent.getPackage());
            if (cn == null && pkg != null) {
                try {
                    Object li = ipmCls.getMethod("getLaunchIntentForPackage", String.class, int.class).invoke(pm, pkg, 0);
                    if (li instanceof android.content.Intent) { intent = (android.content.Intent) li; cn = intent.getComponent(); }
                } catch (Throwable t) { System.out.println("SystemServerProbe: GuestLaunch getLaunchIntent FAIL pkg=" + pkg + " :: " + t); }
            }
            if (cn == null && intent.getAction() != null && gLauncherActivity instanceof android.content.Context) {
                try {
                    Object ri = ((android.content.Context) gLauncherActivity).getPackageManager().resolveActivity(intent, 0);
                    if (ri != null) {
                        Object aiRes = getFieldRecursive(ri, "activityInfo");
                        if (aiRes instanceof android.content.pm.ActivityInfo) {
                            android.content.pm.ActivityInfo aiR = (android.content.pm.ActivityInfo) aiRes;
                            cn = new android.content.ComponentName(aiR.packageName, aiR.name);
                        }
                    }
                } catch (Throwable t) { }
            }
            if (cn == null) {
                System.out.println("SystemServerProbe: GuestLaunch unresolved spec=" + spec + " intent=" + intent);
                return false;
            }
            pkg = cn.getPackageName();
            if ("com.android.launcher3".equals(pkg) || "dev.silver.shell".equals(pkg) || "com.android.systemui".equals(pkg)) {
                System.out.println("SystemServerProbe: GuestLaunch skip system pkg=" + pkg);
                return false;
            }
            intent.setComponent(cn);
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            System.out.println("SystemServerProbe: GuestLaunch start " + cn.flattenToShortString() + " action=" + intent.getAction());
            final boolean switchingGuestActivity = gGuestActivity != null;
            gGuestFinishRequested = false;
            gGuestFinishAffinity = false;
            Object actInfoObj = guestActivityInfo(cn);
            if (actInfoObj == null) try { actInfoObj = ipmCls.getMethod("getActivityInfo", android.content.ComponentName.class, long.class, int.class).invoke(pm, cn, 0L, 0); } catch (Throwable ta) { System.out.println("SystemServerProbe: GuestLaunch getActivityInfo FAIL " + ta); }
            if (actInfoObj == null && gLauncherActivity instanceof android.content.Context) {
                try { actInfoObj = ((android.content.Context) gLauncherActivity).getPackageManager().getActivityInfo(cn, 0); } catch (Throwable ta2) { System.out.println("SystemServerProbe: GuestLaunch host getActivityInfo FAIL " + ta2); }
            }
            if (actInfoObj == null) {
                try {
                    Object hpm = hostPackageManager();
                    if (hpm != null) actInfoObj = ipmCls.getMethod("getActivityInfo", android.content.ComponentName.class, long.class, int.class).invoke(hpm, cn, 0L, 0);
                } catch (Throwable ta3) { System.out.println("SystemServerProbe: GuestLaunch hostPM getActivityInfo FAIL " + ta3); }
            }
            if (!(actInfoObj instanceof android.content.pm.ActivityInfo)) { System.out.println("SystemServerProbe: GuestLaunch no ActivityInfo for " + cn); return false; }
            android.content.pm.ActivityInfo actInfo = (android.content.pm.ActivityInfo) actInfoObj;
            if (actInfo.applicationInfo == null) {
                try { actInfo.applicationInfo = (android.content.pm.ApplicationInfo) ipmCls.getMethod("getApplicationInfo", String.class, long.class, int.class).invoke(pm, pkg, 0L, 0); } catch (Throwable ta) { }
                if (actInfo.applicationInfo == null) {
                    try {
                        Object hpm = hostPackageManager();
                        if (hpm != null) actInfo.applicationInfo = (android.content.pm.ApplicationInfo) ipmCls.getMethod("getApplicationInfo", String.class, long.class, int.class).invoke(hpm, pkg, 0L, 0);
                    } catch (Throwable ta2) { System.out.println("SystemServerProbe: GuestLaunch hostPM getApplicationInfo FAIL " + ta2); }
                }
            }
            android.content.pm.ApplicationInfo appInfo = actInfo.applicationInfo;
            if (appInfo == null) { System.out.println("SystemServerProbe: GuestLaunch no ApplicationInfo pkg=" + pkg); return false; }
            appInfo = guestApk(appInfo);
            if (appInfo.uid > 0 && appInfo.uid != 1000) gGuestPackageUids.put(pkg, Integer.valueOf(appInfo.uid));
            String dataRoot = System.getenv("ANDROID_DATA");
            if (dataRoot == null || dataRoot.isEmpty()) dataRoot = "/data/user/0/dev.silver.shell/files";
            java.io.File appData = new java.io.File(dataRoot, "guest_apps/" + pkg);
            for (String sub : new String[]{"", "/files", "/cache", "/databases", "/shared_prefs", "/code_cache", "/no_backup"}) { java.io.File d = new java.io.File(appData, sub); d.mkdirs(); d.setReadable(true, false); d.setWritable(true, false); d.setExecutable(true, false); }
            appInfo.dataDir = appData.getAbsolutePath();
            try { setField(appInfo, "credentialProtectedDataDir", appData.getAbsolutePath()); } catch (Throwable ig) {}
            try { setField(appInfo, "deviceProtectedDataDir", appData.getAbsolutePath()); } catch (Throwable ig) {}
            String apkPath = (String) getField(appInfo, "sourceDir");
            if (apkPath == null || apkPath.isEmpty()) { System.out.println("SystemServerProbe: GuestLaunch no sourceDir pkg=" + pkg); return false; }
            if (switchingGuestActivity) gGuestTransitionInProgress = true;
            if (switchingGuestActivity && previousIntent != null && !inPop) {
                if (gGuestBackStack.size() > 24) gGuestBackStack.pollFirst();
                gGuestBackStack.addLast(previousIntent);
            }
            if (switchingGuestActivity) closeGuestActivity(false, false);
            // Load (or reuse) the guest Application through the shared runtime used by
            // components started outside an Activity as well.
            Object[] guestRuntime = ensureGuestApplication(pkg, appInfo);
            Object loadedApk = guestRuntime[0];
            android.app.Application app = (android.app.Application) guestRuntime[1];
            appInfo = (android.content.pm.ApplicationInfo) guestRuntime[2];
            System.out.println("SystemServerProbe: GuestLaunch Application ready pkg=" + pkg + " app=" + app);
            gGuestApp = app;
            try { guestSetInitialApplication(app); } catch (Throwable ig) {}
            try { applyGuestConfiguration(gGuestFontScale, gGuestNight); } catch (Throwable ig) {}
            if ("org.lineageos.jelly".equals(pkg) || "com.android.browser".equals(pkg) || "org.mozilla.firefox".equals(pkg) || "com.silver.aosptest".equals(pkg)) installWebViewBypass(appInfo.uid);
            // Make sure activity info carries our modified app info / data dir
            actInfo.applicationInfo = appInfo;
            java.lang.reflect.Field instF = atCls.getDeclaredField("mInstrumentation");
            instF.setAccessible(true);
            Object inst = instF.get(at);
            if (!(inst instanceof GuestInstrumentation) && inst instanceof android.app.Instrumentation)
                gHostInstrumentation = (android.app.Instrumentation) inst;
            if (!(inst instanceof GuestInstrumentation)) {
                inst = new GuestInstrumentation();
                instF.set(at, inst);
                System.out.println("SystemServerProbe: GuestInstrumentation installed");
            }
            Class<?> appCl2 = (Class<?>) null;
            java.lang.reflect.Field clF2 = findFieldRecursive(loadedApk, "mClassLoader");
            ClassLoader appClassLoader = clF2 != null ? (ClassLoader) clF2.get(loadedApk) : app.getClass().getClassLoader();
            String launchClassName = actInfo.name;
            Object targetAct = getFieldRecursive(actInfo, "targetActivity");
            if (targetAct instanceof String && !((String) targetAct).isEmpty()) {
                launchClassName = (String) targetAct;
                if (launchClassName.startsWith(".")) launchClassName = pkg + launchClassName;
                System.out.println("SystemServerProbe: GuestLaunch activity-alias " + actInfo.name + " -> target " + launchClassName);
            }
            Class<?> actCls = appClassLoader.loadClass(launchClassName);
            System.out.println("SystemServerProbe: GuestLaunch activity class=" + actCls + " info=" + actInfo);
            android.content.Context appCtx = app;
            android.os.IBinder token = new android.os.Binder();
            Object activity = null;
            try {
                java.lang.reflect.Method newAct = findMethodRecursive(inst.getClass(), "newActivity", Class.class, android.content.Context.class, android.os.IBinder.class, android.app.Application.class, android.content.Intent.class, android.content.pm.ActivityInfo.class, CharSequence.class, android.app.Activity.class, String.class, Object.class);
                if (newAct != null) activity = newAct.invoke(inst, actCls, appCtx, token, app, intent, actInfo, cn.getShortClassName(), null, null, null);
                else System.out.println("SystemServerProbe: GuestLaunch newActivity method not found");
            } catch (Throwable tn) {
                Throwable c = tn instanceof java.lang.reflect.InvocationTargetException && tn.getCause() != null ? tn.getCause() : tn;
                System.out.println("SystemServerProbe: GuestLaunch newActivity FAIL " + c);
                c.printStackTrace(System.out);
            }
            if (activity == null) { System.out.println("SystemServerProbe: GuestLaunch activity null"); return false; }
            System.out.println("SystemServerProbe: GuestLaunch activity=" + activity.getClass().getName());
            forceTaskRoot(activity);
            try {
                // Register a client record for our token so transaction items that guest ATM sends
                // back to it (ActivityResultItem after an app calls finish()) find the activity.
                Class<?> acrCls = Class.forName("android.app.ActivityThread$ActivityClientRecord");
                java.lang.reflect.Field uf0 = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe"); uf0.setAccessible(true);
                Object rec = uf0.get(null).getClass().getMethod("allocateInstance", Class.class).invoke(uf0.get(null), acrCls);
                for (Class<?> c = acrCls; c != null; c = c.getSuperclass()) for (java.lang.reflect.Field f0 : c.getDeclaredFields()) {
                    if (f0.getType() == android.os.IBinder.class) { f0.setAccessible(true); f0.set(rec, token); }
                }
                java.lang.reflect.Field actF = findFieldRecursive2(acrCls, "activity"); actF.setAccessible(true); actF.set(rec, activity);
                try { java.lang.reflect.Field aif = findFieldRecursive2(acrCls, "activityInfo"); if (aif != null) { aif.setAccessible(true); aif.set(rec, actInfo); } } catch (Throwable ig) {}
                try { java.lang.reflect.Field intf = findFieldRecursive2(acrCls, "intent"); if (intf != null) { intf.setAccessible(true); intf.set(rec, intent); } } catch (Throwable ig) {}
                try { java.lang.reflect.Field pkf = findFieldRecursive2(acrCls, "packageInfo"); if (pkf != null) { pkf.setAccessible(true); pkf.set(rec, loadedApk); } } catch (Throwable ig) {}
                java.lang.reflect.Field actsF = findFieldRecursive2(atCls, "mActivities"); actsF.setAccessible(true);
                ((java.util.Map) actsF.get(at)).put(token, rec);
                System.out.println("SystemServerProbe: GuestLaunch client record registered");
            } catch (Throwable tr) { System.out.println("SystemServerProbe: GuestLaunch client record FAIL " + tr); }
            try {
                Class<?> ag = Class.forName("android.app.AppGlobals");
                java.lang.reflect.Method gip = findMethodRecursive(ag, "getInitialPackage");
                Object ba = getFieldRecursive(at, "mBoundApplication");
                Object ip = gip == null ? "n/a" : gip.invoke(null);
                Object bp = ba == null ? null : getFieldRecursive(getFieldRecursive(ba, "appInfo"), "packageName");
                Object ia = getFieldRecursive(at, "mInitialApplication");
                System.out.println("SystemServerProbe: GuestLaunch pkgDiag boundApp=" + ba + " initialPackage=" + ip + " boundPkg=" + bp + " initialApp=" + ia);
                try {
                    Class<?> nmiCls = Class.forName("com.android.server.notification.NotificationManagerInternal");
                    Object nmi = Class.forName("com.android.server.LocalServices").getMethod("getService", Class.class).invoke(null, nmiCls);
                    Object nms = null;
                    if (nmi != null) for (java.lang.reflect.Field f0 : nmi.getClass().getDeclaredFields()) {
                        if (f0.getType().getName().endsWith("NotificationManagerService")) { f0.setAccessible(true); nms = f0.get(nmi); }
                    }
                    Object ph = nms == null ? null : getFieldRecursive(nms, "mPreferencesHelper");
                    {
                        Object smb = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "notification");
                        Object smTarget = smb;
                        try { for (String fn : new String[]{"mOwner", "this$0", "mService", "mInstance"}) { java.lang.reflect.Field f1 = findFieldRecursive2(smb.getClass(), fn); if (f1 != null) { f1.setAccessible(true); smTarget = f1.get(smb); break; } } } catch (Throwable ig) {}
                        java.lang.reflect.Method gm = findMethodRecursive(ph.getClass(), "getPackagePreferencesLocked", String.class, int.class);
                        Object r1 = gm == null ? null : gm.invoke(ph, pkg, Integer.valueOf(appInfo.uid));
                        System.out.println("SystemServerProbe: GuestLaunch NMS diag svcBinder=" + smb + " svcCls=" + smb.getClass().getName() + " target=" + (smTarget == smb ? "same" : smTarget) + " localNms=" + nms + " prefsForApp=" + r1
                            + " prefsKeys=" + safeMapKeys(getFieldRecursive(ph, "mPackagePreferences")));
                    }
                    java.lang.reflect.Method mcr = ph == null ? null : findMethodRecursive(ph.getClass(), "createNotificationChannelPackage", String.class, int.class);
                    if (mcr == null && ph != null) mcr = findMethodRecursive(ph.getClass(), "getOrCreatePackagePreferencesLocked", String.class, int.class);
                    if (mcr != null) { mcr.setAccessible(true); int realUid = 0;
                        try { for (String ln : java.nio.file.Files.readAllLines(java.nio.file.Paths.get("/proc/self/status"))) if (ln.startsWith("Uid:")) realUid = Integer.parseInt(ln.split("\\s+")[2]); } catch (Throwable ig) {}
                        for (int u0 : new int[]{appInfo.uid, android.os.Process.myUid(), 1000, realUid}) mcr.invoke(ph, pkg, Integer.valueOf(u0));
                        System.out.print("realUid=" + realUid + " myUid=" + android.os.Process.myUid() + " "); System.out.println("SystemServerProbe: GuestLaunch NMS package record pkg=" + pkg + " uid=" + appInfo.uid); }
                    else {
                        StringBuilder msl = new StringBuilder();
                        if (ph != null) for (java.lang.reflect.Method m0 : ph.getClass().getMethods()) if (m0.getName().toLowerCase().contains("package")) msl.append(m0.getName()).append(java.util.Arrays.toString(m0.getParameterTypes())).append(' ');
                        System.out.println("SystemServerProbe: GuestLaunch NMS helper=" + ph + " methods=" + msl);
                    }
                } catch (Throwable tn) { System.out.println("SystemServerProbe: GuestLaunch NMS internal FAIL " + tn); }
                try {
                    android.app.NotificationManager nmc = (android.app.NotificationManager) appCtx.getSystemService(android.app.NotificationManager.class);
                    java.lang.reflect.Method mnm = findMethodRecursive(nmc.getClass(), "createNotificationChannelsForPackage", String.class, int.class, java.util.List.class);
                    if (mnm != null) {
                        android.app.NotificationChannel ch = new android.app.NotificationChannel("silver_init", "System", android.app.NotificationManager.IMPORTANCE_LOW);
                        mnm.setAccessible(true);
                        mnm.invoke(nmc, pkg, Integer.valueOf(appInfo.uid), java.util.Collections.singletonList(ch));
                        Object list = nmc.getClass().getMethod("getNotificationChannels").invoke(nmc);
                        System.out.println("SystemServerProbe: GuestLaunch NMS channels via manager pkg=" + pkg + " -> " + list);
                    } else System.out.println("SystemServerProbe: GuestLaunch NMS createNotificationChannelsForPackage missing");
                } catch (Throwable tn) { System.out.println("SystemServerProbe: GuestLaunch NMS manager FAIL " + tn); }
            } catch (Throwable tg) { System.out.println("SystemServerProbe: GuestLaunch pkgDiag FAIL " + tg); }
            try { java.lang.reflect.Field mtF = android.app.Activity.class.getDeclaredField("mMainThread"); mtF.setAccessible(true); if (mtF.get(activity) == null) mtF.set(activity, at); } catch (Throwable tm) { System.out.println("SystemServerProbe: taskRoot mMainThread FAIL " + tm); }
            try {
                android.content.ContentResolver rPre = ((android.app.Activity) activity).getContentResolver();
                android.app.Application appA = ((android.app.Activity) activity).getApplication();
                android.content.ContentResolver rApp = appA == null ? null : appA.getContentResolver();
                System.out.println("SystemServerProbe: GuestLaunch preCreate act.dp=" + android.provider.Settings.Global.getInt(rPre, "device_provisioned", -1)
                    + " app.dp=" + (rApp == null ? "null" : android.provider.Settings.Global.getInt(rApp, "device_provisioned", -1))
                    + " resolver=" + rPre.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(rPre)) + " appResolverSame=" + (rApp == rPre)
                    + " finishing=" + ((android.app.Activity) activity).isFinishing() + " pkg=" + ((android.app.Activity) activity).getPackageName()
                    + " uid=" + android.os.Process.myUid() + " token=" + token);
            } catch (Throwable tp) { System.out.println("SystemServerProbe: GuestLaunch preCreate FAIL " + tp); tp.printStackTrace(System.out); }
            try {
                int theme = actInfo.theme;
                if (theme == 0) theme = appInfo.theme;
                if (theme != 0) activity.getClass().getMethod("setTheme", int.class).invoke(activity, Integer.valueOf(theme));
            } catch (Throwable tt) { }
            Object oldBpi = null, boundApp = null;
            try {
                boundApp = getFieldRecursive(at, "mBoundApplication");
                java.lang.reflect.Field bpf = boundApp == null ? null : findFieldRecursive2(boundApp.getClass(), "mPackageInfo");
                if (bpf != null) { bpf.setAccessible(true); oldBpi = bpf.get(boundApp); bpf.set(boundApp, loadedApk); }
                else if (boundApp == null) {
                    // ActivityThread.mBoundApplication is null in the probe process: AppGlobals.getInitialPackage()
                    // returns null and system apps crash on TaskDescription icons. Bind a minimal record
                    // (guest app info + LoadedApk) for the duration of onCreate only.
                    Class<?> abdCls = Class.forName("android.app.ActivityThread$AppBindData");
                    Object abd = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe"); 
                    java.lang.reflect.Field uf = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe"); uf.setAccessible(true);
                    Object uns = uf.get(null);
                    abd = uns.getClass().getMethod("allocateInstance", Class.class).invoke(uns, abdCls);
                    java.lang.reflect.Field aiF = findFieldRecursive2(abdCls, "appInfo"), piF = findFieldRecursive2(abdCls, "info"), pnF = findFieldRecursive2(abdCls, "processName");
                                        if (aiF != null && piF != null) {
                        aiF.setAccessible(true); piF.setAccessible(true); aiF.set(abd, appInfo); piF.set(abd, loadedApk);
                        if (pnF != null) { pnF.setAccessible(true); pnF.set(abd, pkg); }
                        oldBpi = new Object[]{null};
                        java.lang.reflect.Field baF = findFieldRecursive2(atCls, "mBoundApplication"); baF.setAccessible(true); baF.set(at, abd);
                        System.out.println("SystemServerProbe: GuestLaunch temp bound app pkg=" + pkg + " initialPackage=" + Class.forName("android.app.AppGlobals").getMethod("getInitialPackage").invoke(null));
                    }
                }
            } catch (Throwable tb) { System.out.println("SystemServerProbe: GuestLaunch mPackageInfo set FAIL " + tb); }
            try {
                java.lang.reflect.Method callCreate = findMethodRecursive(inst.getClass(), "callActivityOnCreate", android.app.Activity.class, android.os.Bundle.class);
                if (callCreate != null) callCreate.invoke(inst, activity, null);
                else { java.lang.reflect.Method oc = findMethodRecursive(activity.getClass(), "onCreate", android.os.Bundle.class); if (oc != null) { oc.setAccessible(true); oc.invoke(activity, (Object) null); } }
                System.out.println("SystemServerProbe: GuestLaunch onCreate returned");
            try {
                android.content.Intent int0 = ((android.app.Activity) activity).getIntent();
                Object emb = null, sub = null;
                try { java.lang.reflect.Method me = findMethodRecursive(appClassLoader.loadClass("com.android.settings.activityembedding.ActivityEmbeddingUtils"), "isEmbeddingActivityEnabled", android.app.Activity.class); if (me != null) emb = me.invoke(null, activity); } catch (Throwable ig) { emb = "ERR " + ig; }
                try {
                    Class<?> uec = appClassLoader.loadClass("com.android.settings.activityembedding.EmbeddedDeepLinkUtils");
                    android.os.UserManager um0 = ((android.app.Activity) activity).getSystemService(android.os.UserManager.class);
                    Object ui0 = um0 == null ? null : um0.getClass().getMethod("getUserInfo", int.class).invoke(um0, Integer.valueOf((Integer) activity.getClass().getMethod("getUserId").invoke(activity)));
                    java.lang.reflect.Method ms = findMethodRecursive(uec, "isSubProfile");
                    sub = ui0 == null ? "ui=null" : ms.invoke(null, ui0);
                } catch (Throwable ig) { sub = "ERR " + ig; }
                System.out.println("SystemServerProbe: GuestLaunch preCreate2 intent=" + int0 + " extras=" + (int0.getExtras() == null ? null : int0.getExtras().keySet())
                    + " deepLinkExtra=" + int0.getBooleanExtra(":settings:is_deeplink_home_started_from_search", false)
                    + " embedding=" + emb + " subProfile=" + sub + " clsSuper=" + activity.getClass().getSuperclass().getName()
                    + " inClassLoader=" + appClassLoader.getResource("com/android/settings/homepage/SettingsHomepageActivity.class")
                    + " actualClsLoader=" + activity.getClass().getClassLoader());
            } catch (Throwable tp) { System.out.println("SystemServerProbe: GuestLaunch preCreate2 FAIL " + tp); }
            try {
                if (boundApp != null) { java.lang.reflect.Field bpf2 = findFieldRecursive2(boundApp.getClass(), "mPackageInfo"); if (bpf2 != null) bpf2.set(boundApp, oldBpi); }
                else if (oldBpi != null) { java.lang.reflect.Field baF2 = findFieldRecursive2(atCls, "mBoundApplication"); baF2.setAccessible(true); baF2.set(at, null); }
            } catch (Throwable tb) { System.out.println("SystemServerProbe: GuestLaunch bound app restore FAIL " + tb); }
            try { System.out.println("SystemServerProbe: GuestLaunch postCreate finishing=" + ((android.app.Activity) activity).isFinishing() + " contentChildren=" + (((android.view.ViewGroup) ((android.app.Activity) activity).findViewById(android.R.id.content)).getChildCount())); } catch (Throwable ig) {}
            } catch (Throwable tc) {
                Throwable c = tc instanceof java.lang.reflect.InvocationTargetException && tc.getCause() != null ? tc.getCause() : tc;
                System.out.println("SystemServerProbe: GuestLaunch onCreate FAIL " + c);
                c.printStackTrace(System.out);
                return false;
            }
            try { System.out.println("SystemServerProbe: GuestLaunch preStart finishing=" + ((android.app.Activity) activity).isFinishing() + " contentChildren=" + (((android.view.ViewGroup) ((android.app.Activity) activity).findViewById(android.R.id.content)).getChildCount())); } catch (Throwable ig) {}
            try { java.lang.reflect.Method m = findMethodRecursive(inst.getClass(), "callActivityOnStart", android.app.Activity.class); if (m != null) m.invoke(inst, activity); else { m = findMethodRecursive(activity.getClass(), "onStart"); if (m != null) { m.setAccessible(true); m.invoke(activity); } } } catch (Throwable t) { System.out.println("SystemServerProbe: GuestLaunch onStart FAIL " + t); }
            try { java.lang.reflect.Method m = findMethodRecursive(inst.getClass(), "callActivityOnResume", android.app.Activity.class); if (m != null) m.invoke(inst, activity); else { m = findMethodRecursive(activity.getClass(), "onResume"); if (m != null) { m.setAccessible(true); m.invoke(activity); } } } catch (Throwable t) { System.out.println("SystemServerProbe: GuestLaunch onResume FAIL " + t); }
            android.view.Window win = ((android.app.Activity) activity).getWindow();
            android.view.View decor = win.getDecorView();
            gGuestActivity = activity;
            gGuestDecor = decor;
            gGuestPkg = pkg;
            gGuestCurrentIntent = new android.content.Intent(intent);
            gGuestPrevInitialApp = gLauncherApp;
            final String title = "GuestApp:" + pkg;
            try {
                android.view.WindowManager wm = win.getWindowManager();
                android.view.WindowManager.LayoutParams lp = win.getAttributes();
                lp.type = 2038;
                lp.token = null;
                lp.setTitle(title);
                lp.width = android.view.ViewGroup.LayoutParams.MATCH_PARENT;
                lp.height = android.view.ViewGroup.LayoutParams.MATCH_PARENT;
                lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
                lp.format = android.graphics.PixelFormat.TRANSLUCENT;
                lp.flags &= ~(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
                lp.flags |= android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
                lp.softInputMode = android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED
                        | android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
                decor.setVisibility(android.view.View.VISIBLE);
                wm.addView(decor, lp);
                try {
                    decor.setPivotX(620f);
                    decor.setPivotY(1386f);
                    decor.setAlpha(switchingGuestActivity ? 1f : 0f);
                    decor.setScaleX(switchingGuestActivity ? 1f : 0.86f);
                    decor.setScaleY(switchingGuestActivity ? 1f : 0.86f);
                    gGuestAnimStarted = switchingGuestActivity;
                } catch (Throwable ig) {}
                if (!switchingGuestActivity) try { repairLauncherWindowVisibility(); } catch (Throwable ig) {}
                gGuestTransitionInProgress = false;
                System.out.println("SystemServerProbe: GuestLaunch window added title=" + title);
                scheduleGuestAppearWatch(pkg);
            } catch (Throwable tw) {
                Throwable c = tw instanceof java.lang.reflect.InvocationTargetException && tw.getCause() != null ? tw.getCause() : tw;
                System.out.println("SystemServerProbe: GuestLaunch window addView FAIL " + c);
                c.printStackTrace(System.out);
            }
            try {
                android.view.View decorF = decor;
                final android.os.Handler mh = new android.os.Handler(android.os.Looper.getMainLooper());
                mh.postDelayed(new Runnable() { @Override public void run() { repairGuestWindowVisibility(title); } }, 400L);
                mh.postDelayed(new Runnable() { @Override public void run() { repairGuestWindowVisibility(title); } }, 1200L);
                decorF.requestFocus();
            } catch (Throwable tr) { }
            try {
                java.lang.reflect.Method m = findMethodRecursive(activity.getClass(), "onWindowFocusChanged", boolean.class);
                if (m != null) { m.setAccessible(true); m.invoke(activity, Boolean.TRUE); }
                decor.dispatchWindowFocusChanged(true);
            } catch (Throwable tf) { }
            System.out.println("SystemServerProbe: GuestLaunch SUCCESS pkg=" + pkg + " activity=" + activity.getClass().getSimpleName());
            try {
                android.app.Activity a0 = (android.app.Activity) activity;
                android.content.ContentResolver r0 = a0.getContentResolver();
                Object um0 = a0.getSystemService("user");
                Object ui0 = um0 == null ? null : um0.getClass().getMethod("getUserInfo", int.class).invoke(um0, Integer.valueOf((Integer) a0.getClass().getMethod("getUserId").invoke(a0)));
                String uinfo = "null";
                if (ui0 != null) { try { uinfo = "flags=" + ui0.getClass().getField("flags").get(ui0) + " id=" + ui0.getClass().getField("id").get(ui0); } catch (Throwable ig) { uinfo = String.valueOf(ui0); } }
                System.out.println("SystemServerProbe: GuestLaunch diag finishing=" + a0.isFinishing() + " taskRoot=" + a0.isTaskRoot()
                    + " device_provisioned=" + android.provider.Settings.Global.getInt(r0, "device_provisioned", -1)
                    + " user_setup_complete=" + android.provider.Settings.Secure.getInt(r0, "user_setup_complete", -1)
                    + " userInfo=" + uinfo
                    + " contentChildren=" + (((android.view.ViewGroup) a0.findViewById(android.R.id.content)).getChildCount())
                    + " setupComplete=" + android.provider.Settings.Secure.getInt(r0, "user_setup_complete", -1));
                try {
                    Object lc = activity.getClass().getMethod("getLifecycle").invoke(activity);
                    Object fm = activity.getClass().getMethod("getSupportFragmentManager").invoke(activity);
                    Object frags = fm.getClass().getMethod("getFragments").invoke(fm);
                    java.lang.reflect.Method gm = findMethodRecursive(fm.getClass(), "isStateSaved"); 
                    Object fr = getFieldRecursive(activity, "mFragments");
                    Object ctl = fr == null ? null : getFieldRecursive(fr, "mController");
                    System.out.println("SystemServerProbe: GuestLaunch diag2 lifecycle=" + (lc == null ? null : lc.getClass().getMethod("getCurrentState").invoke(lc))
                        + " fragments=" + frags + " fmStateSaved=" + (gm == null ? "?" : gm.invoke(fm))
                        + " ctlState=" + ctlState(ctl) 
                        + " resumed=" + getFieldRecursive(activity, "mResumed") + " stopped=" + getFieldRecursive(activity, "mStopped") + " started=" + getFieldRecursive(activity, "mStarted"));
                    final Object activityF = activity;
                    new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                        try {
                            Object lc2 = activityF.getClass().getMethod("getLifecycle").invoke(activityF);
                            Object fm2 = activityF.getClass().getMethod("getSupportFragmentManager").invoke(activityF);
                            System.out.println("SystemServerProbe: GuestLaunch diag2b(+1500ms) lifecycle=" + lc2.getClass().getMethod("getCurrentState").invoke(lc2)
                                + " fragments=" + fm2.getClass().getMethod("getFragments").invoke(fm2) + " contentChildren=" + (((android.view.ViewGroup) ((android.app.Activity) activityF).findViewById(android.R.id.content)).getChildCount()));
                        } catch (Throwable t2) { System.out.println("SystemServerProbe: GuestLaunch diag2b FAIL " + t2); }
                    }, 1500L);
                } catch (Throwable t2) { System.out.println("SystemServerProbe: GuestLaunch diag2 FAIL " + t2); }
            } catch (Throwable td) { System.out.println("SystemServerProbe: GuestLaunch diag FAIL " + td); }
            System.out.flush();
            return true;
        } catch (Throwable t) {
            Throwable c = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: GuestLaunch FAIL " + c);
            c.printStackTrace(System.out);
            return false;
        } finally {
            gGuestTransitionInProgress = false;
            gGuestLaunchBusy = false;
        }
    }
    static volatile Runnable gPendingGuestRemoval = null;
    static volatile android.view.View gPendingGuestView = null;
    static void flushPendingGuestRemoval() {
        Runnable r = gPendingGuestRemoval;
        gPendingGuestRemoval = null;
        if (r != null) { try { r.run(); } catch (Throwable ig) {} }
        gPendingGuestView = null;
    }
    static void closeGuestActivity(boolean doPauseResume) {
        closeGuestActivity(doPauseResume, true);
    }
    static void closeGuestActivity(boolean doPauseResume, boolean returnToLauncher) {
        Object act = gGuestActivity;
        Object decor = gGuestDecor;
        if (act == null) return;
        System.out.println("SystemServerProbe: GuestLaunch close " + gGuestPkg + " activity=" + (act == null ? "null" : act.getClass().getSimpleName()));
        selectEditor(null);
        gGuestActivity = null;
        gGuestDecor = null;
        gGuestAnimStarted = false;
        if (returnToLauncher) try { repairLauncherWindowVisibility(); } catch (Throwable ig) {}
        try {
            if (act instanceof android.app.Activity) {
                android.app.Activity a = (android.app.Activity) act;
                final android.view.View dv = decor instanceof android.view.View ? (android.view.View) decor : null;
                final android.view.WindowManager wm = a.getWindowManager();
                if (dv != null && dv.isAttachedToWindow()) {
                    try {
                        dv.animate().cancel();
                        dv.setPivotX(620f); dv.setPivotY(1386f);
                        final Runnable rem = () -> { try { wm.removeViewImmediate(dv); } catch (Throwable ig) {} };
                        gPendingGuestView = dv;
                        gPendingGuestRemoval = rem;
                        dv.animate().alpha(0f).scaleX(0.88f).scaleY(0.88f).setDuration(200L)
                                .setInterpolator(new android.view.animation.AccelerateInterpolator(1.4f))
                                .withEndAction(() -> {
                                    try { wm.removeViewImmediate(dv); } catch (Throwable ig) {}
                                    if (gPendingGuestView == dv) { gPendingGuestView = null; gPendingGuestRemoval = null; }
                                }).start();
                        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                            if (gPendingGuestView == dv) {
                                try { dv.animate().cancel(); wm.removeViewImmediate(dv); } catch (Throwable ig) {}
                                gPendingGuestView = null; gPendingGuestRemoval = null;
                            }
                        }, 650L);
                    } catch (Throwable ig) { try { wm.removeViewImmediate(dv); } catch (Throwable ig2) {} }
                } else if (dv != null) {
                    try { wm.removeViewImmediate(dv); } catch (Throwable ig) {}
                }
                try { Object at = Class.forName("android.app.ActivityThread").getMethod("currentActivityThread").invoke(null); java.lang.reflect.Field inf = Class.forName("android.app.ActivityThread").getDeclaredField("mInstrumentation"); inf.setAccessible(true); Object inst = inf.get(at); Class<?> instCls = Class.forName("android.app.Instrumentation"); for (String mn : new String[]{"callActivityOnPause", "callActivityOnStop", "callActivityOnDestroy"}) { try { java.lang.reflect.Method m = findMethodRecursive(instCls, mn, android.app.Activity.class); if (m != null) m.invoke(inst, a); } catch (Throwable ig) {} } } catch (Throwable ig) {}
            }
        } catch (Throwable t) { System.out.println("SystemServerProbe: GuestLaunch close FAIL " + t); }
        gGuestPkg = "";
        if (gLauncherApp != null) guestSetInitialApplication(gLauncherApp);
        // Return Launcher to NORMAL so it is visible under/after the guest window is removed.
        if (returnToLauncher) try { if (gLauncherActivity != null) launcherGoTo("NORMAL", false); } catch (Throwable ig) {}
        System.out.flush();
    }
    static Object gHostServiceManager;
    static volatile boolean gVirtualKeyboardFixed = false;
    static volatile boolean gVirtualKeyboardFixLogged = false;
    static volatile boolean gVirtualKeyboardAttemptLogged = false;
    static volatile boolean gVirtualKeyboardErrorLogged = false;
    static void installVirtualKeyboardFix() {
        try {
            Class<?> imgCls = Class.forName("android.hardware.input.InputManagerGlobal");
            Object img = imgCls.getMethod("getInstance").invoke(null);
            if (img == null) return;
            if (!gVirtualKeyboardAttemptLogged) {
                gVirtualKeyboardAttemptLogged = true;
                System.out.println("SystemServerProbe: virtual keyboard fixer started; inspecting guest cache and host input service");
            }
            java.lang.reflect.Field devicesField = findFieldRecursive(img, "mInputDevices");
            if (devicesField == null) return;
            devicesField.setAccessible(true);
            Object devicesObj = devicesField.get(img);
            if (devicesObj == null) {
                devicesObj = new android.util.SparseArray();
                devicesField.set(img, devicesObj);
            }
            if (!(devicesObj instanceof android.util.SparseArray)) return;
            android.util.SparseArray sa = (android.util.SparseArray) devicesObj;
            if (sa.indexOfKey(-1) >= 0 && sa.get(-1) != null) {
                try {
                    Object k0 = Class.forName("android.view.KeyCharacterMap").getMethod("load", int.class).invoke(null, Integer.valueOf(-1));
                    if (k0 != null) { gVirtualKeyboardFixed = true; return; }
                } catch (Throwable ig0) {}
            }
            android.view.InputDevice src = null;
            String srcDesc = "";
            if (gHostServiceManager != null) {
                try {
                    java.lang.reflect.Method hsmGet = gHostServiceManager.getClass().getMethod("getService", String.class);
                    hsmGet.setAccessible(true);
                    Object hostInputBinder = hsmGet.invoke(gHostServiceManager, "input");
                    if (hostInputBinder instanceof IBinder) {
                        Class<?> imStub = Class.forName("android.hardware.input.IInputManager$Stub");
                        Object hostIm = imStub.getMethod("asInterface", IBinder.class).invoke(null, hostInputBinder);
                        Object dev = null;
                        try { dev = hostIm.getClass().getMethod("getInputDevice", int.class).invoke(hostIm, Integer.valueOf(-1)); } catch (Throwable ig) {}
                        if (dev instanceof android.view.InputDevice) { src = (android.view.InputDevice) dev; srcDesc = "host(-1)"; }
                        try {
                            int[] ids = (int[]) hostIm.getClass().getMethod("getInputDeviceIds").invoke(hostIm);
                            if (ids != null) for (int id : ids) {
                                try {
                                    Object hostDev = hostIm.getClass().getMethod("getInputDevice", int.class).invoke(hostIm, Integer.valueOf(id));
                                    if (hostDev instanceof android.view.InputDevice) synchronized (sa) { if (sa.indexOfKey(id) < 0) sa.put(id, hostDev); }
                                } catch (Throwable ignoredDevice) {}
                            }
                        } catch (Throwable ignoredIds) {}
                        if (src == null) {
                            try {
                                int[] ids = (int[]) hostIm.getClass().getMethod("getInputDeviceIds").invoke(hostIm);
                                if (ids != null) for (int id : ids) {
                                    try { Object d2 = hostIm.getClass().getMethod("getInputDevice", int.class).invoke(hostIm, Integer.valueOf(id)); if (d2 instanceof android.view.InputDevice) { src = (android.view.InputDevice) d2; srcDesc = "host(" + id + ")"; break; } } catch (Throwable ig) {}
                                }
                            } catch (Throwable ig2) {}
                        }
                    }
                } catch (Throwable th) {
                    if (!gVirtualKeyboardFixLogged) System.out.println("SystemServerProbe: virtual keyboard fix host query FAIL " + (th.getCause() != null ? th.getCause() : th));
                }
            }
            if (src == null) {
                for (int i = 0; i < sa.size(); i++) {
                    Object v = sa.valueAt(i);
                    if (v instanceof android.view.InputDevice) { src = (android.view.InputDevice) v; srcDesc = "probe(" + sa.keyAt(i) + ")"; break; }
                }
            }
            if (src == null) {
                return;
            }
            synchronized (sa) { sa.put(-1, src); }
            try {
                Object k = Class.forName("android.view.KeyCharacterMap").getMethod("load", int.class).invoke(null, Integer.valueOf(-1));
                if (k != null) {
                    gVirtualKeyboardFixed = true;
                    if (!gVirtualKeyboardFixLogged) {
                        gVirtualKeyboardFixLogged = true;
                        System.out.println("SystemServerProbe: virtual keyboard fix installed src=" + srcDesc + " devName=" + src.getName() + " devId=" + src.getId() + " kcm=" + k.getClass().getSimpleName() + " keyboardType=" + Class.forName("android.view.KeyCharacterMap").getMethod("getKeyboardType").invoke(k));
                        System.out.flush();
                    }
                }
            } catch (Throwable tt) {
                synchronized (sa) { sa.remove(-1); }
                if (!gVirtualKeyboardFixLogged) {
                    Throwable c = tt instanceof java.lang.reflect.InvocationTargetException && tt.getCause() != null ? tt.getCause() : tt;
                    System.out.println("SystemServerProbe: virtual keyboard fix test FAIL src=" + srcDesc + " :: " + c);
                }
            }
        } catch (Throwable t) {
            if (!gVirtualKeyboardErrorLogged) { gVirtualKeyboardErrorLogged = true; System.out.println("SystemServerProbe: virtual keyboard fix FAIL " + t); }
        }
    }
    static void scheduleVirtualKeyboardFixer() {
        Thread fixer = new Thread(() -> {
            try {
                for (int i = 0; i < 1800 && !gVirtualKeyboardFixed; i++) {
                    if (android.os.Looper.getMainLooper() != null) installVirtualKeyboardFix();
                    if (!gVirtualKeyboardFixed) Thread.sleep(50L);
                }
                if (!gVirtualKeyboardFixed) System.out.println("SystemServerProbe: virtual keyboard fixer timed out");
            } catch (Throwable t) { System.out.println("SystemServerProbe: virtual keyboard fixer failed " + t); }
        }, "VirtualKeyboardFixer");
        fixer.setDaemon(true);
        fixer.start();
    }

    static Object gFakeContentProvider = null;
    static final IBinder gFakeProviderBinder = new android.os.Binder();
    static final java.util.Set<String> gFakeProviderLogged = new java.util.HashSet<>();
    static final java.util.Map<String, Object> gGuestProviderHolders = new java.util.concurrent.ConcurrentHashMap<>();
    static final java.util.Map<String, Object> gGuestProviders = new java.util.concurrent.ConcurrentHashMap<>();
    static final java.util.Map<String, android.app.Service> gGuestServices = new java.util.concurrent.ConcurrentHashMap<>();
    static final java.util.Map<String, Integer> gGuestServiceStartIds = new java.util.concurrent.ConcurrentHashMap<>();
    static final java.util.Map<Object, String> gGuestServiceConnections = new java.util.concurrent.ConcurrentHashMap<>();
    static final java.util.Map<String, android.os.IBinder> gGuestServiceBinders = new java.util.concurrent.ConcurrentHashMap<>();
    static final java.util.Set<String> gGuestServiceBindCreated = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    static final java.util.Set<String> gGuestServiceRebinds = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    static volatile Object gGuestServiceTestConnection;
    static final java.util.Map<String, String> gFakeSettings = new java.util.concurrent.ConcurrentHashMap<>();
    static final java.util.concurrent.atomic.AtomicInteger gFakeProvLog = new java.util.concurrent.atomic.AtomicInteger();
    static String fakeSettingValue(String key) {
        if (key == null) return null;
        String v = gFakeSettings.get(key);
        if (v != null) return v;
        if (key.equals("device_provisioned") || key.equals("user_setup_complete") || key.endsWith("_setup_complete")
                || key.endsWith("_enabled") || key.equals("auto_time") || key.equals("auto_time_zone")
                || key.equals("accelerometer_rotation") || key.equals("sound_effects_enabled")
                || key.equals("haptic_feedback_enabled") || key.equals("notification_light_pulse")) return "1";
        if (key.equals("screen_off_timeout")) return "2147483647";
        if (key.equals("stay_on_while_plugged_in")) return "7";
        if (key.startsWith("animator_duration_scale") || key.startsWith("window_animation_scale") || key.startsWith("transition_animation_scale")) return "1.0";
        if (key.equals("font_scale")) return "1.0";
        if (key.equals("android_id")) return "silverapk0guest";
        if (key.equals("bluetooth_name") || key.equals("device_name")) return "SilverAPK GSI";
        if (key.equals("user_setup_personalization_state")) return "1";
        if (key.equals("adb_enabled") || key.equals("development_settings_enabled")) return "0";
        return null;
    }
    static Object fakeContentProvider() {
        if (gFakeContentProvider != null) return gFakeContentProvider;
        try {
            final Class<?> icp = Class.forName("android.content.IContentProvider");
            gFakeContentProvider = java.lang.reflect.Proxy.newProxyInstance(icp.getClassLoader(), new Class<?>[]{icp}, (p, m, a) -> {
                String mn = m.getName();
                Class<?> rt = m.getReturnType();
                try {
                    if (mn.equals("asBinder")) return gFakeProviderBinder;
                    if (mn.equals("query")) {
                        String[] proj = null;
                        String[] selArgs = null;
                        android.net.Uri uri = null;
                        if (a != null) {
                            boolean gotProj = false, gotArgs = false;
                            for (Object o : a) {
                                if (o instanceof android.net.Uri && uri == null) uri = (android.net.Uri) o;
                                else if (o instanceof String[] && !gotProj) { proj = (String[]) o; gotProj = true; }
                                else if (o instanceof String[] && !gotArgs) { selArgs = (String[]) o; gotArgs = true; }
                            }
                        }
                        boolean isSettings = uri != null && uri.getAuthority() != null && uri.getAuthority().contains("settings");
                        if (isSettings) {
                            String key = (selArgs != null && selArgs.length > 0) ? selArgs[0] : null;
                            if (gFakeProvLog.getAndIncrement() < 12) System.out.println("SystemServerProbe: fake query settings uri=" + uri + " proj=" + java.util.Arrays.toString(proj) + " key=" + key + " -> " + fakeSettingValue(key));
                            if (key != null && proj != null && proj.length > 0) {
                                android.database.MatrixCursor c = new android.database.MatrixCursor(proj);
                                Object[] row = new Object[proj.length];
                                for (int i = 0; i < proj.length; i++) row[i] = "value".equals(proj[i]) ? fakeSettingValue(key) : null;
                                try { c.addRow(row); } catch (Throwable ig) {}
                                return c;
                            }
                            String[] cols = (proj != null && proj.length > 0) ? proj : new String[]{"name", "value"};
                            android.database.MatrixCursor c = new android.database.MatrixCursor(cols);
                            String[] keys = new String[]{"device_provisioned", "user_setup_complete", "screen_off_timeout", "stay_on_while_plugged_in", "font_scale", "android_id"};
                            for (String k : keys) {
                                Object[] row = new Object[cols.length];
                                for (int i = 0; i < cols.length; i++) {
                                    if ("name".equals(cols[i])) row[i] = k;
                                    else if ("value".equals(cols[i])) row[i] = fakeSettingValue(k);
                                }
                                try { c.addRow(row); } catch (Throwable ig) {}
                            }
                            return c;
                        }
                        if (proj == null || proj.length == 0) proj = new String[]{"_id"};
                        return new android.database.MatrixCursor(proj);
                    }
                    if (mn.equals("call")) {
                        String method = null, key = null;
                        android.os.Bundle extras = null;
                        if (a != null) {
                            int strSeen = 0;
                            for (Object o : a) {
                                if (o instanceof android.os.Bundle) extras = (android.os.Bundle) o;
                                else if (o instanceof String) {
                                    String ss = (String) o;
                                    if (strSeen == 0) { /* authority */ }
                                    else if (strSeen == 1) method = ss;
                                    else if (strSeen == 2) key = ss;
                                    strSeen++;
                                }
                            }
                        }
                        android.os.Bundle out = new android.os.Bundle();
                        if (gFakeProvLog.getAndIncrement() < 12) System.out.println("SystemServerProbe: fake call method=" + method + " key=" + key + " extras=" + extras + " -> " + fakeSettingValue(key));
                        if (method != null && method.toUpperCase(java.util.Locale.US).startsWith("SET")) {
                            if (key != null && extras != null) {
                                String val = extras.getString("value");
                                if (val != null && !(isProvisionKey(key) && "0".equals(val))) gFakeSettings.put(key, val);
                            }
                            return out;
                        }
                        if (key != null) {
                            String val = fakeSettingValue(key);
                            if (val != null) out.putString("value", val);
                        }
                        return out;
                    }
                    if (mn.equals("applyBatch")) return new android.content.ContentProviderResult[0];
                    if (rt == int.class) return Integer.valueOf(0);
                    if (rt == long.class) return Long.valueOf(0L);
                    if (rt == boolean.class) return Boolean.FALSE;
                    if (rt == float.class) return Float.valueOf(0f);
                    if (rt == double.class) return Double.valueOf(0d);
                    if (rt == void.class) return null;
                    if (rt == android.os.Bundle.class) return new android.os.Bundle();
                    return null;
                } catch (Throwable t) { return null; }
            });
        } catch (Throwable t) { System.out.println("SystemServerProbe: fake provider create FAIL " + t); }
        return gFakeContentProvider;
    }
    static Object makeFakeProviderHolder(String authority) {
        try {
            Class<?> cphCls = Class.forName("android.app.ContentProviderHolder");
            android.content.pm.ProviderInfo pi = new android.content.pm.ProviderInfo();
            pi.authority = authority != null ? authority : "fake";
            pi.packageName = "android";
            pi.name = "android.content.FakeProvider";
            pi.exported = true;
            pi.enabled = true;
            pi.grantUriPermissions = true;
            android.content.pm.ApplicationInfo fai = new android.content.pm.ApplicationInfo();
            fai.packageName = "android";
            try { setField(fai, "uid", 1000); } catch (Throwable ig) {}
            fai.sourceDir = "/system/framework/framework-res.apk";
            fai.publicSourceDir = "/system/framework/framework-res.apk";
            fai.enabled = true;
            pi.applicationInfo = fai;
            java.lang.reflect.Constructor<?> ctor = cphCls.getConstructor(android.content.pm.ProviderInfo.class);
            Object holder = ctor.newInstance(pi);
            java.lang.reflect.Field pf = cphCls.getDeclaredField("provider");
            pf.setAccessible(true);
            pf.set(holder, fakeContentProvider());
            try {
                java.lang.reflect.Field nf = cphCls.getDeclaredField("noReleaseNeeded");
                nf.setAccessible(true);
                nf.setBoolean(holder, true);
            } catch (Throwable ig) {}
            return holder;
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: fake provider holder FAIL auth=" + authority + " :: " + t);
            return null;
        }
    }
    static android.content.pm.ProviderInfo findGuestProviderByAuthority(String authority) {
        if (authority == null) return null;
        for (android.content.pm.PackageInfo pi : guestPackages.values()) {
            if (pi.providers == null) continue;
            for (android.content.pm.ProviderInfo provider : pi.providers) {
                if (provider.authority == null) continue;
                for (String item : provider.authority.split(";"))
                    if (authority.equals(item.trim())) return provider;
            }
        }
        return null;
    }
    static Object makeGuestProviderHolder(String authority) {
        Object existing = gGuestProviderHolders.get(authority);
        if (existing != null) return existing;
        try {
            android.content.pm.ProviderInfo archived = findGuestProviderByAuthority(authority);
            if (archived == null) return null;
            android.content.ComponentName cn = new android.content.ComponentName(archived.packageName, archived.name);
            android.content.pm.ProviderInfo info = guestProviderInfo(cn);
            Object[] runtime = ensureGuestApplication(info.packageName, info.applicationInfo);
            android.app.Application app = (android.app.Application) runtime[1];
            ClassLoader loader = (ClassLoader) getFieldRecursive(runtime[0], "mClassLoader");
            if (loader == null) loader = app.getClass().getClassLoader();
            Class<?> providerClass = loader.loadClass(info.name);
            android.content.ContentProvider provider = (android.content.ContentProvider) providerClass.getDeclaredConstructor().newInstance();
            provider.attachInfo(app.getBaseContext(), info);
            java.lang.reflect.Method getIcp = findMethodRecursive(provider.getClass(), "getIContentProvider");
            if (getIcp == null) getIcp = findMethodRecursive(android.content.ContentProvider.class, "getIContentProvider");
            if (getIcp == null) throw new NoSuchMethodException("ContentProvider.getIContentProvider");
            getIcp.setAccessible(true);
            Object contentProvider = getIcp.invoke(provider);
            if (contentProvider == null) throw new IllegalStateException("Provider transport is null for " + cn);
            Class<?> holderClass = Class.forName("android.app.ContentProviderHolder");
            Object holder = holderClass.getConstructor(android.content.pm.ProviderInfo.class).newInstance(info);
            java.lang.reflect.Field providerField = findFieldRecursive(holder, "provider");
            providerField.setAccessible(true); providerField.set(holder, contentProvider);
            java.lang.reflect.Field noRelease = findFieldRecursive(holder, "noReleaseNeeded");
            if (noRelease != null) { noRelease.setAccessible(true); noRelease.setBoolean(holder, true); }
            Object raced = gGuestProviderHolders.putIfAbsent(authority, holder);
            if (raced != null) return raced;
            gGuestProviders.put(authority, provider);
            System.out.println("SystemServerProbe: guest provider instantiated authority=" + authority + " component=" + cn);
            return holder;
        } catch (Throwable t) {
            Throwable c = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: guest provider instantiate FAIL authority=" + authority + " :: " + c);
            c.printStackTrace(System.out);
            return null;
        }
    }
    static String guestServiceKey(android.content.ComponentName component) {
        return component == null ? null : component.flattenToString();
    }
    static boolean calledFromGuestApk() {
        if (guestPackages.isEmpty() || gGuestApps.isEmpty()) return false;
        StackTraceElement[] frames = Thread.currentThread().getStackTrace();
        for (StackTraceElement frame : frames) {
            String className = frame.getClassName();
            for (Map.Entry<String, Object[]> entry : gGuestApps.entrySet()) {
                String packageName = entry.getKey();
                if (!className.startsWith(packageName + ".")) continue;
                Object[] runtime = entry.getValue();
                ClassLoader loader = runtime == null || runtime.length == 0 ? null
                        : (ClassLoader) getFieldRecursive(runtime[0], "mClassLoader");
                if (loader == null) continue;
                try {
                    Class<?> caller = Class.forName(className, false, loader);
                    if (caller.getClassLoader() == loader) return true;
                } catch (Throwable ignored) {}
            }
        }
        return false;
    }
    static android.content.ComponentName guestServiceComponent(android.content.Intent intent) {
        if (intent == null) return null;
        android.content.ComponentName component = intent.getComponent();
        if (component != null && guestPackages.containsKey(component.getPackageName())) return component;
        return null;
    }
    static synchronized android.app.Service ensureGuestService(android.content.ComponentName component,
            android.content.Intent intent) throws Exception {
        String key = guestServiceKey(component);
        android.app.Service existing = gGuestServices.get(key);
        if (existing != null) return existing;
        android.content.pm.ServiceInfo info = guestServiceInfo(component);
        Object[] runtime = ensureGuestApplication(info.packageName, info.applicationInfo);
        Object loadedApk = runtime[0];
        android.app.Application app = (android.app.Application) runtime[1];
        ClassLoader loader = (ClassLoader) getFieldRecursive(loadedApk, "mClassLoader");
        if (loader == null) loader = app.getClass().getClassLoader();
        Class<?> serviceClass = loader.loadClass(info.name);
        Object factory = null;
        try {
            java.lang.reflect.Method getFactory = findMethodRecursive(loadedApk.getClass(), "getAppFactory");
            if (getFactory != null) factory = getFactory.invoke(loadedApk);
            if (factory == null) factory = getFieldRecursive(loadedApk, "mAppFactory");
        } catch (Throwable ignored) {}
        android.app.Service service;
        if (factory != null) {
            java.lang.reflect.Method instantiate = findMethodRecursive(factory.getClass(), "instantiateService",
                    ClassLoader.class, String.class, android.content.Intent.class);
            service = instantiate != null
                    ? (android.app.Service) instantiate.invoke(factory, loader, info.name, intent)
                    : (android.app.Service) serviceClass.getDeclaredConstructor().newInstance();
        } else service = (android.app.Service) serviceClass.getDeclaredConstructor().newInstance();
        Class<?> atClass = Class.forName("android.app.ActivityThread");
        Object at = atClass.getMethod("currentActivityThread").invoke(null);
        java.lang.reflect.Method makeBase = findMethodRecursive(serviceClass, "createServiceBaseContext", atClass,
                Class.forName("android.app.LoadedApk"));
        if (makeBase == null) makeBase = findMethodRecursive(android.app.Service.class, "createServiceBaseContext",
                atClass, Class.forName("android.app.LoadedApk"));
        if (makeBase == null) throw new NoSuchMethodException("Service.createServiceBaseContext");
        makeBase.setAccessible(true);
        android.content.Context serviceContext = (android.content.Context) makeBase.invoke(service, at, loadedApk);
        java.lang.reflect.Method setOuter = findMethodRecursive(serviceContext.getClass(), "setOuterContext", Object.class);
        if (setOuter != null) { setOuter.setAccessible(true); setOuter.invoke(serviceContext, service); }
        java.lang.reflect.Method attach = findMethodRecursive(android.app.Service.class, "attach",
                android.content.Context.class, atClass, String.class, android.os.IBinder.class,
                android.app.Application.class, Object.class);
        if (attach == null) throw new NoSuchMethodException("Service.attach");
        attach.setAccessible(true);
        android.os.IBinder token = new android.os.Binder();
        Object activityManager = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
        attach.invoke(service, serviceContext, at, info.name, token, app, activityManager);
        service.onCreate();
        android.app.Service raced = gGuestServices.putIfAbsent(key, service);
        if (raced != null) return raced;
        System.out.println("SystemServerProbe: guest service created component=" + component
                + " app=" + info.packageName + " context=" + serviceContext.getClass().getSimpleName());
        return service;
    }
    static boolean guestServiceHasConnections(String key) {
        return gGuestServiceConnections.containsValue(key);
    }
    static void destroyGuestServiceIfIdle(String key) {
        if (key == null || gGuestServiceStartIds.containsKey(key) || guestServiceHasConnections(key)) return;
        android.app.Service service = gGuestServices.remove(key);
        gGuestServiceBinders.remove(key);
        gGuestServiceBindCreated.remove(key);
        gGuestServiceRebinds.remove(key);
        if (service != null) try {
            service.onDestroy();
            java.lang.reflect.Method cleanup = findMethodRecursive(android.app.Service.class, "detachAndCleanUp");
            if (cleanup != null) cleanup.invoke(service);
            System.out.println("SystemServerProbe: guest service destroyed component=" + key);
        } catch (Throwable t) { System.out.println("SystemServerProbe: guest service onDestroy FAIL component=" + key + " :: " + t); }
    }
    static Object dispatchGuestService(String methodName, Object[] args, Class<?> returnType) {
        android.content.Intent intent = null;
        Object connection = null;
        Class<?> connectionClass = null;
        try { connectionClass = Class.forName("android.app.IServiceConnection"); } catch (Throwable ignored) {}
        if (args != null) for (Object arg : args) {
            if (arg instanceof android.content.Intent && intent == null) intent = (android.content.Intent) arg;
            else if (arg != null && connectionClass != null && connectionClass.isInstance(arg)) connection = arg;
        }
        if (methodName.equals("unbindService") && args != null) {
            for (Object arg : args) if (arg != null && gGuestServiceConnections.containsKey(arg)) {
                String serviceKey = gGuestServiceConnections.remove(arg);
                android.app.Service service = gGuestServices.get(serviceKey);
                if (service != null && !guestServiceHasConnections(serviceKey)) try {
                    boolean wantsRebind = service.onUnbind(new android.content.Intent());
                    if (wantsRebind) gGuestServiceRebinds.add(serviceKey);
                    else { gGuestServiceBindCreated.remove(serviceKey); gGuestServiceBinders.remove(serviceKey); }
                } catch (Throwable t) { System.out.println("SystemServerProbe: guest service onUnbind FAIL component=" + serviceKey + " :: " + t); }
                System.out.println("SystemServerProbe: guest service unbound component=" + serviceKey);
                destroyGuestServiceIfIdle(serviceKey);
                return Boolean.TRUE;
            }
            return null;
        }
        android.content.ComponentName component = guestServiceComponent(intent);
        if (component == null) return null;
        String key = guestServiceKey(component);
        try {
            if (methodName.equals("startService") || methodName.equals("startForegroundService")) {
                android.app.Service service = ensureGuestService(component, intent);
                int startId = gGuestServiceStartIds.merge(key, Integer.valueOf(1), (oldValue, one) -> Integer.valueOf(oldValue + 1)).intValue();
                try { intent.setExtrasClassLoader(service.getClassLoader()); } catch (Throwable ignored) {}
                int result = service.onStartCommand(intent, 0, startId);
                System.out.println("SystemServerProbe: guest service started component=" + component + " startId=" + startId + " result=" + result);
                return component;
            }
            if (methodName.equals("stopService")) {
                boolean wasStarted = gGuestServiceStartIds.remove(key) != null;
                destroyGuestServiceIfIdle(key);
                System.out.println("SystemServerProbe: guest service stopped component=" + component + " wasStarted=" + wasStarted);
                return Integer.valueOf(wasStarted ? 1 : 0);
            }
            if (methodName.equals("bindService") || methodName.equals("bindServiceInstance")
                    || methodName.equals("bindIsolatedService")) {
                android.app.Service service = ensureGuestService(component, intent);
                android.os.IBinder binder;
                if (gGuestServiceBindCreated.contains(key)) {
                    if (gGuestServiceRebinds.remove(key)) service.onRebind(intent);
                    binder = gGuestServiceBinders.get(key);
                } else {
                    binder = service.onBind(intent);
                    if (binder != null) gGuestServiceBinders.put(key, binder);
                    gGuestServiceBindCreated.add(key);
                }
                if (connection != null) {
                    java.lang.reflect.Method connected = null;
                    try { connected = connectionClass.getMethod("connected", android.content.ComponentName.class,
                            android.os.IBinder.class, boolean.class); } catch (Throwable ignored) {}
                    if (connected == null && connectionClass != null) {
                        for (java.lang.reflect.Method candidate : connectionClass.getDeclaredMethods())
                            if ("connected".equals(candidate.getName()) && (candidate.getParameterTypes().length == 3
                                    || candidate.getParameterTypes().length == 4)) { connected = candidate; break; }
                    }
                    if (connected == null) {
                        for (java.lang.reflect.Method candidate : connection.getClass().getMethods())
                            if ("connected".equals(candidate.getName()) && (candidate.getParameterTypes().length == 3
                                    || candidate.getParameterTypes().length == 4)) { connected = candidate; break; }
                    }
                    if (connected == null) connected = findMethodRecursive(connection.getClass(), "connected",
                            android.content.ComponentName.class, android.os.IBinder.class, boolean.class);
                    if (connected != null) {
                        connected.setAccessible(true);
                        if (connected.getParameterTypes().length == 4)
                            connected.invoke(connection, component, binder, null, Boolean.FALSE);
                        else connected.invoke(connection, component, binder, Boolean.FALSE);
                        gGuestServiceConnections.put(connection, key);
                    } else {
                        java.lang.reflect.Method[] candidates = connectionClass == null ? new java.lang.reflect.Method[0] : connectionClass.getMethods();
                        System.out.println("SystemServerProbe: IServiceConnection lookup FAIL type=" + connection.getClass().getName()
                                + " iface=" + connectionClass + " methods=" + java.util.Arrays.toString(candidates));
                        throw new NoSuchMethodException("IServiceConnection.connected");
                    }
                }
                System.out.println("SystemServerProbe: guest service bound component=" + component + " binder=" + (binder != null));
                if (returnType == boolean.class) return Boolean.TRUE;
                return Integer.valueOf(1);
            }
        } catch (Throwable t) {
            Throwable cause = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: guest service " + methodName + " FAIL component=" + component + " :: " + cause);
            cause.printStackTrace(System.out);
            if (returnType == boolean.class) return Boolean.FALSE;
            if (returnType == int.class) return Integer.valueOf(0);
            return null;
        }
        return null;
    }
    static Object gPowerKeepAliveLoggedPlaceholder;
    static boolean gPowerKeepAliveLogged = false;


    static boolean gWatchdogDisabledLogged = false;
    static void keepGuestAwake() {
        try { installVirtualKeyboardFix(); } catch (Throwable t) {}
        try {
            Object pb = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "power");
            if (pb == null) return;
            Class<?> stub = Class.forName("android.os.IPowerManager$Stub");
            Object pm = stub.getMethod("asInterface", android.os.IBinder.class).invoke(null, pb);
            boolean interactive = true;
            try {
                if (gLauncherActivity instanceof android.content.Context) {
                    android.os.PowerManager hpm = (android.os.PowerManager) ((android.content.Context) gLauncherActivity).getSystemService(android.content.Context.POWER_SERVICE);
                    if (hpm != null) interactive = hpm.isInteractive();
                }
            } catch (Throwable ig) {}
            long now = android.os.SystemClock.uptimeMillis();
            boolean invoked = false;
            for (java.lang.reflect.Method m : pm.getClass().getMethods()) {
                String mn = m.getName();
                if (mn.equals("userActivity") || mn.equals("wakeUp")) {
                    Class<?>[] pt = m.getParameterTypes();
                    Object[] args = new Object[pt.length];
                    for (int i = 0; i < pt.length; i++) {
                        Class<?> c = pt[i];
                        if (c == long.class) args[i] = Long.valueOf(now);
                        else if (c == int.class) args[i] = Integer.valueOf(2);
                        else if (c == boolean.class) args[i] = Boolean.TRUE;
                        else if (c == String.class) args[i] = "SilverAPK";
                        else args[i] = null;
                    }
                    try { m.invoke(pm, args); invoked = true; } catch (Throwable tt) {
                        if (!gPowerKeepAliveLogged) System.out.println("SystemServerProbe: power keepalive " + mn + " FAIL " + (tt.getCause() != null ? tt.getCause() : tt));
                    }
                }
            }
            try {
                Class<?> wdCls = Class.forName("com.android.server.Watchdog");
                Object wd = wdCls.getMethod("getInstance").invoke(null);
                if (wd != null) {
                    java.lang.reflect.Method sar = wdCls.getMethod("setAllowRestart", boolean.class);
                    sar.invoke(wd, Boolean.FALSE);
                    if (!gWatchdogDisabledLogged) {
                        gWatchdogDisabledLogged = true;
                        System.out.println("SystemServerProbe: Watchdog allowRestart=false (guest survives dead helper threads)");
                        System.out.flush();
                    }
                }
            } catch (Throwable tw) {
                if (!gWatchdogDisabledLogged) { gWatchdogDisabledLogged = true; System.out.println("SystemServerProbe: Watchdog disable FAIL " + tw); }
            }
            if (!gPowerKeepAliveLogged) {
                gPowerKeepAliveLogged = true;
                System.out.println("SystemServerProbe: power keepalive active invoked=" + invoked + " interactive=" + interactive + " wakeUpAlways=true");
                System.out.flush();
            }
        } catch (Throwable t) {
            if (!gPowerKeepAliveLogged) System.out.println("SystemServerProbe: power keepalive FAIL " + t);
        }
    }
    // --- guest command channel: <ANDROID_DATA>/root/sfs/guest-cmd, one line "<seq>|<cmd>|<arg>" ---
    // Used by adb test scripts (seq must grow between commands; e.g. epoch millis).
    static long gGuestCmdLastSeq = System.currentTimeMillis();
    static long gSlowPollLast = 0;
    static java.io.File guestCmdFile() {
        String data = System.getenv("ANDROID_DATA");
        if (data == null || data.isEmpty()) data = "/data/user/0/dev.silver.shell/files";
        return new java.io.File(data, "root/sfs/guest-cmd");
    }
    static void guestCmdTap(String arg, boolean up) {
        String[] p = arg == null ? new String[0] : arg.split(",");
        if (p.length < 2) return;
        int x = Integer.parseInt(p[0].trim()), y = Integer.parseInt(p[1].trim());
        long now = android.os.SystemClock.uptimeMillis();
        android.view.View target = chooseHostInputTarget(x, y);
        if (target == null) { System.out.println("SystemServerProbe: GuestCmd tap no target"); return; }
        int action = up ? android.view.MotionEvent.ACTION_UP : android.view.MotionEvent.ACTION_DOWN;
        android.view.MotionEvent ev = android.view.MotionEvent.obtain(now - (up ? 60L : 0L), now, action, x, y, 0);
        ev.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
        if (!up) { gInputTarget = target; gInputDownTime = now; gInputLastX = x; gInputLastY = y; gInputDownX = x; gInputDownY = y; gInputDownShadeExpanded = isShadeExpanded(); }
        boolean h = dispatchGuestTouch(target, ev);
        ev.recycle();
        if (up) {
            gInputLastX = x; gInputLastY = y;
            if (target == gLauncherDecor && gGuestActivity == null && Math.hypot(x - gInputDownX, y - gInputDownY) < 40 && now - gInputDownTime < 700L) tryGuestLaunchOnTap(x, y);
            gInputTarget = null;
        }
        System.out.println("SystemServerProbe: GuestCmd tap " + (up ? "UP" : "DOWN") + " x=" + x + " y=" + y + " target=" + target.getClass().getSimpleName() + " handled=" + h);
    }
    static void guestCmdDump() {
        java.util.Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
        for (Map.Entry<Thread, StackTraceElement[]> e : all.entrySet()) {
            Thread th = e.getKey();
            if (th == Thread.currentThread()) continue;
            System.out.println("Guestdump THREAD " + th.getName() + " id=" + th.getId() + " state=" + th.getState() + " prio=" + th.getPriority());
            StackTraceElement[] st = e.getValue();
            for (int i = 0; i < st.length && i < 14; i++) System.out.println("Guestdump   at " + st[i]);
        }
        System.out.println("Guestdump END threads=" + all.size());
    }
    static void guestCmdQueue(String namePrefix) {
        try {
            java.lang.reflect.Field mQ = android.os.Looper.class.getDeclaredField("mQueue"); mQ.setAccessible(true);
            java.lang.reflect.Field mMsg = android.os.MessageQueue.class.getDeclaredField("mMessages"); mMsg.setAccessible(true);
            java.lang.reflect.Field tgt = android.os.Message.class.getDeclaredField("target"); tgt.setAccessible(true);
            java.lang.reflect.Field cb = android.os.Message.class.getDeclaredField("callback"); cb.setAccessible(true);
            java.lang.reflect.Field when = android.os.Message.class.getDeclaredField("when"); when.setAccessible(true);
            java.lang.reflect.Field what = android.os.Message.class.getDeclaredField("what"); what.setAccessible(true);
            java.lang.reflect.Field argF = android.os.Message.class.getDeclaredField("arg1"); argF.setAccessible(true);
            for (Thread th : Thread.getAllStackTraces().keySet()) {
                if (!th.getName().startsWith(namePrefix) || !(th instanceof android.os.HandlerThread)) continue;
                Object queue = mQ.get(((android.os.HandlerThread) th).getLooper());
                Object m = mMsg.get(queue);
                int n = 0;
                while (m != null && n < 12) {
                    Object t = tgt.get(m), c = cb.get(m);
                    System.out.println("SystemServerProbe: GuestQueue " + namePrefix + " msg when=+" + (((Number) when.get(m)).longValue() - android.os.SystemClock.uptimeMillis()) + "ms what=" + what.get(m) + " arg1=" + argF.get(m) + " target=" + (t == null ? "null" : t.getClass().getName()) + " cb=" + (c == null ? null : c.getClass().getName()));
                    m = android.os.Message.class.getDeclaredMethod("getNext").invoke(m);
                    n++;
                }
                System.out.println("SystemServerProbe: GuestQueue " + namePrefix + " listed=" + n);
            }
        } catch (Throwable t) { System.out.println("SystemServerProbe: GuestQueue FAIL " + t); }
    }
    static void guestCmdExec(String cmd, String arg) {
        try {
            if (cmd.equals("dump")) { guestCmdDump(); return; }
            if (cmd.equals("mirror")) { gMirrorForced = arg.equalsIgnoreCase("on"); System.out.println("SystemServerProbe: GuestCmd mirror forced=" + gMirrorForced); return; }
            if (cmd.equals("tree")) {
                final int maxDepth = arg.isEmpty() ? 12 : Integer.parseInt(arg.trim());
                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                    Object dv = gGuestDecor == null ? gLauncherDecor : gGuestDecor;
                    if (!(dv instanceof android.view.View)) { System.out.println("SystemServerProbe: GuestCmd tree no decor"); return; }
                    StringBuilder tb = new StringBuilder();
                    dumpViewTree((android.view.View) dv, 0, maxDepth, tb);
                    System.out.println("SystemServerProbe: GuestCmd tree:" + tb);
                });
                return;
            }
            if (cmd.equals("hot")) {
                final int samples = arg.isEmpty() ? 120 : Integer.parseInt(arg.trim());
                new Thread(() -> {
                    Thread main = android.os.Looper.getMainLooper().getThread();
                    java.util.Map<String, Integer> top = new java.util.HashMap<>(), deep = new java.util.HashMap<>();
                    for (int i = 0; i < samples; i++) {
                        StackTraceElement[] st = main.getStackTrace();
                        boolean idle = st.length > 0 && st[st.length - 1].getMethodName().contains("nativePollOnce") && st.length <= 4;
                        if (!idle) {
                            for (int k = 0; k < st.length && k < 40; k++) {
                                String f = st[k].getClassName().replaceAll("^com\\.android\\.(server|internal|systemui)", "$1") + "." + st[k].getMethodName();
                                int lim = k == 0 ? 1 : (k < 6 ? 2 : 0);
                                if (k < 6) deep.merge(k + ":" + f, 1, Integer::sum);
                            }
                            top.merge(st[0].getClassName() + "." + st[0].getMethodName(), 1, Integer::sum);
                        }
                        try { Thread.sleep(3L); } catch (Throwable ig) {}
                    }
                    System.out.println("SystemServerProbe: GuestHot samples=" + samples);
                    top.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(12).forEach(e -> System.out.println("SystemServerProbe: GuestHot top " + e.getValue() + " " + e.getKey()));
                    deep.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(30).forEach(e -> System.out.println("SystemServerProbe: GuestHot deep " + e.getValue() + " " + e.getKey()));
                }, "silver-hot").start();
                return;
            }
            if (cmd.equals("shadeexp")) { System.out.println("SystemServerProbe: GuestCmd shadeexp"); tryDirectExpandMain(); return; }
            if (cmd.equals("shadecol")) { System.out.println("SystemServerProbe: GuestCmd shadecol"); tryDirectCollapseMain(); return; }
            if (cmd.equals("openurl")) {
                final String url = arg.trim();
                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                    try {
                        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url));
                        i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                        if (gLauncherActivity instanceof android.content.Context) {
                            System.out.println("SystemServerProbe: GuestCmd openurl " + url + " -> " + guestStartActivity((android.content.Context) gLauncherActivity, i));
                        } else System.out.println("SystemServerProbe: GuestCmd openurl no launcher context");
                    } catch (Throwable t) { System.out.println("SystemServerProbe: GuestCmd openurl FAIL " + t); }
                });
                return;
            }
            if (cmd.equals("nettest")) {
                final String target = arg.trim();
                new Thread(() -> {
                    try {
                        String a = target.isEmpty() ? "example.com:443" : target;
                        String host = a; int port = 443;
                        int c = a.lastIndexOf(':');
                        if (c > 0) { host = a.substring(0, c); port = Integer.parseInt(a.substring(c + 1)); }
                        long t0 = System.currentTimeMillis();
                        java.net.InetAddress[] addrs = java.net.InetAddress.getAllByName(host);
                        System.out.println("SystemServerProbe: NetTest dns " + host + " -> " + java.util.Arrays.toString(addrs) + " ms=" + (System.currentTimeMillis() - t0));
                        java.net.Socket s = new java.net.Socket();
                        s.connect(new java.net.InetSocketAddress(addrs[0], port), 5000);
                        System.out.println("SystemServerProbe: NetTest connect " + addrs[0] + ":" + port + " OK ms=" + (System.currentTimeMillis() - t0));
                        s.close();
                    } catch (Throwable t) {
                        System.out.println("SystemServerProbe: NetTest FAIL " + t);
                    }
                }, "silver-nettest").start();
                return;
            }
            if (cmd.equals("gpuleaf")) { gpuLeafDiag(arg); return; }
            if (cmd.equals("gpureg")) { gGpuReceiverRegistered = false; gpuBridgeRegister(true); return; }
            if (cmd.equals("gpu")) { System.out.println("SystemServerProbe: GuestCmd gpu container=" + gGpuContainer + " root=" + gGpuRoot + " direct=" + gGpuDirect + " -> " + gpuApplyReparent()); return; }
            if (cmd.equals("queue")) { guestCmdQueue(arg); return; }
            if (cmd.equals("killthread")) {
                int n = 0;
                for (Thread th : Thread.getAllStackTraces().keySet()) {
                    if (!th.getName().startsWith(arg)) continue;
                    Object looper = th instanceof android.os.HandlerThread ? ((android.os.HandlerThread) th).getLooper() : null;
                    boolean q = looper != null && (boolean) looper.getClass().getMethod("quitSafely").invoke(looper);
                    System.out.println("SystemServerProbe: GuestCmd quitSafely thread=" + th.getName() + " -> " + q);
                    n++;
                }
                System.out.println("SystemServerProbe: GuestCmd killthread '" + arg + "' matched=" + n);
                return;
            }
            if (cmd.equals("tap")) { guestCmdTap(arg, false); final String a2 = arg; new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> guestCmdTap(a2, true), 50L); return; }
            if (cmd.equals("launch")) { System.out.println("SystemServerProbe: GuestCmd launch " + arg + " -> " + launchGuestActivity(arg, null)); return; }
            if (cmd.equals("resolve")) {
                String[] parts = arg.split("\\s+", 3);
                if (parts.length < 2 || !(gLauncherActivity instanceof android.content.Context)) {
                    System.out.println("SystemServerProbe: GuestCmd resolve needs <activity|service|receiver|provider> <action> [uri]"); return;
                }
                android.content.Intent query = new android.content.Intent(parts[1]);
                if (parts.length > 2) {
                    query.setData(android.net.Uri.parse(parts[2]));
                    query.addCategory(android.content.Intent.CATEGORY_BROWSABLE);
                }
                java.util.List<android.content.pm.ResolveInfo> direct = queryGuestComponents(query, parts[0], 0);
                if (direct.isEmpty() && "android.intent.action.VIEW".equals(parts[1])) {
                    String resolvedType = query.resolveTypeIfNeeded(((android.content.Context) gLauncherActivity).getContentResolver());
                    for (java.util.Map.Entry<android.content.ComponentName, java.util.List<android.content.IntentFilter>> entry : gGuestIntentFilters.entrySet()) {
                        if (!"org.lineageos.jelly".equals(entry.getKey().getPackageName())) continue;
                        for (android.content.IntentFilter filter : entry.getValue()) {
                            int filterMatch = filter.match(query.getAction(), resolvedType, query.getScheme(), query.getData(), query.getCategories(), "GuestPackageRegistry");
                            System.out.println("SystemServerProbe: resolve diagnostic " + entry.getKey().flattenToShortString()
                                    + " action=" + filter.hasAction(parts[1]) + " match=" + filterMatch + " filter=" + filter);
                        }
                    }
                }
                android.content.pm.PackageManager pm = ((android.content.Context) gLauncherActivity).getPackageManager();
                java.util.List<android.content.pm.ResolveInfo> matches;
                if ("service".equals(parts[0])) matches = pm.queryIntentServices(query, 0);
                else if ("receiver".equals(parts[0])) matches = pm.queryBroadcastReceivers(query, 0);
                else if ("provider".equals(parts[0])) matches = pm.queryIntentContentProviders(query, 0);
                else {
                    if (android.content.Intent.ACTION_MAIN.equals(parts[1]))
                        query.addCategory(android.content.Intent.CATEGORY_LAUNCHER);
                    matches = pm.queryIntentActivities(query, 0);
                }
                java.util.ArrayList<String> guestMatches = new java.util.ArrayList<>();
                if (matches != null) for (android.content.pm.ResolveInfo ri : matches) {
                    android.content.ComponentName cn = resolveInfoComponent(ri, parts[0]);
                    if (cn != null && guestPackages.containsKey(cn.getPackageName()))
                        guestMatches.add(cn.flattenToShortString() + "[match=0x" + Integer.toHexString(ri.match)
                                + ",priority=" + ri.priority + ",default=" + ri.isDefault + "]");
                }
                System.out.println("SystemServerProbe: GuestCmd resolve kind=" + parts[0] + " action=" + parts[1]
                        + " direct=" + direct.size() + " total=" + (matches == null ? 0 : matches.size()) + " guest=" + guestMatches);
                return;
            }
            if (cmd.equals("service")) {
                String[] parts = arg.split("\\s+", 2);
                String spec = parts.length > 0 ? parts[0] : "";
                String action = parts.length > 1 ? parts[1].trim().toLowerCase(java.util.Locale.ROOT) : "start";
                android.content.ComponentName serviceComponent = android.content.ComponentName.unflattenFromString(spec);
                if (serviceComponent == null || !guestPackages.containsKey(serviceComponent.getPackageName())) {
                    System.out.println("SystemServerProbe: GuestCmd service invalid guest component=" + spec); return;
                }
                android.content.Intent serviceIntent = new android.content.Intent().setComponent(serviceComponent);
                String method = "start".equals(action) ? "startService"
                        : "bind".equals(action) ? "bindService" : "stop".equals(action) ? "stopService"
                        : "unbind".equals(action) ? "unbindService" : null;
                if (method == null) { System.out.println("SystemServerProbe: GuestCmd service unknown action=" + action); return; }
                Object connection = null;
                if ("bindService".equals(method)) {
                    Class<?> connectionIface = Class.forName("android.app.IServiceConnection");
                    connection = Proxy.newProxyInstance(connectionIface.getClassLoader(), new Class<?>[]{connectionIface},
                            (proxy, callback, callbackArgs) -> {
                                if ("hashCode".equals(callback.getName())) return Integer.valueOf(System.identityHashCode(proxy));
                                if ("equals".equals(callback.getName())) return Boolean.valueOf(callbackArgs != null && callbackArgs.length > 0 && proxy == callbackArgs[0]);
                                if ("toString".equals(callback.getName())) return "GuestServiceConnectionSmoke";
                                if ("connected".equals(callback.getName()))
                                    System.out.println("SystemServerProbe: GuestCmd IServiceConnection.connected component="
                                            + (callbackArgs == null ? null : callbackArgs[0]) + " binder="
                                            + (callbackArgs == null ? null : callbackArgs[1]));
                                return null;
                            });
                }
                Object result = dispatchGuestService(method,
                        "unbindService".equals(method) ? new Object[]{gGuestServiceTestConnection}
                                : "bindService".equals(method) ? new Object[]{serviceIntent, connection} : new Object[]{serviceIntent},
                        "stopService".equals(method) ? int.class : "bindService".equals(method) ? int.class
                                : "unbindService".equals(method) ? boolean.class : android.content.ComponentName.class);
                if ("bindService".equals(method)) {
                    gGuestServiceTestConnection = connection;
                    Object unbound = dispatchGuestService("unbindService", new Object[]{connection}, boolean.class);
                    System.out.println("SystemServerProbe: GuestCmd service unbind callback result=" + unbound);
                }
                System.out.println("SystemServerProbe: GuestCmd service action=" + action + " component=" + serviceComponent + " result=" + result);
                return;
            }
            if (cmd.equals("close")) { closeGuestActivity(false); return; }
            if (cmd.equals("back")) { guestNavBack(); return; }
            if (cmd.equals("home")) { guestNavHome(); return; }
            if (cmd.equals("recents")) { guestNavRecents(); return; }
            System.out.println("SystemServerProbe: GuestCmd unknown cmd=" + cmd);
        } catch (Throwable t) { System.out.println("SystemServerProbe: GuestCmd FAIL cmd=" + cmd + " :: " + t); }
    }
    static void scheduleGuestCommand() {
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    java.io.File f = guestCmdFile();
                    if (f.exists()) {
                        String txt = new String(java.nio.file.Files.readAllBytes(f.toPath())).trim();
                        int s1 = txt.indexOf('|'), s2 = txt.indexOf('|', s1 + 1);
                        if (s1 > 0) {
                            long seq = Long.parseLong(txt.substring(0, s1).trim());
                            if (seq > gGuestCmdLastSeq) {
                                gGuestCmdLastSeq = seq;
                                String cmd = s2 > 0 ? txt.substring(s1 + 1, s2) : txt.substring(s1 + 1);
                                String arg = s2 > 0 ? txt.substring(s2 + 1) : "";
                                System.out.println("SystemServerProbe: GuestCmd seq=" + seq + " cmd=" + cmd + " arg=" + arg);
                                guestCmdExec(cmd.trim(), arg.trim());
                            }
                        }
                    }
                } catch (Throwable t) { System.out.println("SystemServerProbe: GuestCmd poll FAIL " + t); }
                try {
                    try {
                        java.io.File grst = gpuStateFile("gpu-reset");
                        if (grst.exists()) {
                            grst.delete();
                            gGpuContainer = null;
                            gGpuDirect = false;
                            gGpuRequestNs = 0;
                            gpuStateFile("gpu-active").delete();
                            System.out.println("SystemServerProbe: GPU-bridge reset requested by host; re-requesting container");
                        }
                    } catch (Throwable ig) {}
                    if (gGpuContainer != null && !gGpuDirect) gpuApplyReparent();
                    if (gGpuReceiverKeep != null) gpuSendRequest();
                    gpuApplyRect(false);
                    if (gGpuDirect) {
                        float sf = shadeExpandedFraction();
                        if (sf > 0.001f) startShadeFastWatch();
                        if (gShadeWasOpen && sf <= 0.001f) { gGpuWatchLast = 0; }
                        gShadeWasOpen = sf > 0.001f;
                        gpuWatchWindows();
                    }

                    if (gGpuDirect && gGpuRoot != null) installNullSafeWrapper("notification", "android.app.INotificationManager");
                    long nowMs0 = android.os.SystemClock.uptimeMillis();
                    if (nowMs0 - gSlowPollLast > 3000L) {
                        gSlowPollLast = nowMs0;
                        stopBiometricLoops();
                        installHwServiceFilter();
                        applyHostSettings();
                        applyGuestSettings();
                    }
                    ensureProvisioned();
                } catch (Throwable ig) {}
                h.postDelayed(this, 150L);
            }
        }, 1500L);
    }
    static void startLauncherInProcess() {
        gLauncherStartedMs = android.os.SystemClock.uptimeMillis();
        System.out.println("SystemServerProbe: Launcher3 start requested");
        try { applyHostSettings(); applyGuestSettings(); } catch (Throwable ig) {}
        scheduleGuestCommand();
        gpuBridgeRegister();
        try { installVirtualKeyboardFix(); } catch (Throwable t) { }
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            java.lang.reflect.Field hf = atCls.getDeclaredField("sMainThreadHandler");
            hf.setAccessible(true);
            if (hf.get(null) == null) {
                android.os.Looper mainL = android.os.Looper.getMainLooper();
                if (mainL == null) mainL = android.os.Looper.myLooper();
                hf.set(null, new android.os.Handler(mainL));
                System.out.println("SystemServerProbe: installed ActivityThread.sMainThreadHandler at launcher start looper=" + mainL);
            }
        } catch (Throwable th) { System.out.println("SystemServerProbe: launcher install sMainThreadHandler FAIL " + th); }
        try {
            Object usvc = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "user");
            if (usvc instanceof IBinder) markUserUnlocked((IBinder) usvc);
        } catch (Throwable tu) { System.out.println("SystemServerProbe: Launcher3 pre-mark user FAIL " + tu); }
        System.out.flush();
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getMethod("currentActivityThread").invoke(null);
            Object pm = Class.forName("android.app.AppGlobals").getMethod("getPackageManager").invoke(null);
            Class<?> ipmCls = Class.forName("android.content.pm.IPackageManager");
            Object ai;
            try {
                ai = ipmCls.getMethod("getApplicationInfo", String.class, long.class, int.class).invoke(pm, "com.android.launcher3", 0L, 0);
            } catch (Throwable e) {
                System.out.println("SystemServerProbe: Launcher3 getApplicationInfo failed " + e);
                return;
            }
            System.out.println("SystemServerProbe: Launcher3 ai=" + ai);
            if (ai == null) { System.out.println("SystemServerProbe: Launcher3 ApplicationInfo null"); return; }
            ai = guestApk((android.content.pm.ApplicationInfo) ai);
        System.out.println("SystemServerProbe: Launcher3 sourceDir=" + getField(ai, "sourceDir") + " className=" + getField(ai, "className") + " uid=" + getFieldInt(ai, "uid"));
            String data = System.getenv("ANDROID_DATA");
            if (data == null || data.isEmpty()) data = "/data/user/0/dev.silver.shell/files";
            java.io.File launcherData = new java.io.File(data, "launcher_data");
            for (String sub : new String[]{"", "/files", "/cache", "/databases", "/shared_prefs", "/code_cache", "/no_backup"}) new java.io.File(launcherData, sub).mkdirs();
            setField(ai, "dataDir", launcherData.getAbsolutePath());
            try { setField(ai, "credentialProtectedDataDir", launcherData.getAbsolutePath()); } catch (Throwable ig) {}
            try { setField(ai, "deviceProtectedDataDir", launcherData.getAbsolutePath()); } catch (Throwable ig) {}
            try { setField(ai, "uid", 1000); } catch (Throwable ig) {}
            System.out.println("SystemServerProbe: Launcher3 dataDir=" + getField(ai, "dataDir"));
            Class<?> compatCls = Class.forName("android.content.res.CompatibilityInfo");
            Object compat = compatCls.getField("DEFAULT_COMPATIBILITY_INFO").get(null);
            Object loadedApk = atCls.getMethod("getPackageInfoNoCheck", Class.forName("android.content.pm.ApplicationInfo"), compatCls).invoke(at, ai, compat);
            gLauncherLoadedApk = loadedApk;
            System.out.println("SystemServerProbe: Launcher3 loadedApk=" + loadedApk);
            // Classloader: launcher APK + systemui APK + lineage platform jar.
            ClassLoader sysCl = ClassLoader.getSystemClassLoader();
            String patchDex = data + "/doublecheck_patch.dex";
            String suiPatch = data + "/sui_patch.dex";
            String apkPath = (String) getField(ai, "sourceDir");
            String suiApk = null;
            try {
                Object sai = ipmCls.getMethod("getApplicationInfo", String.class, long.class, int.class).invoke(pm, "com.android.systemui", 0L, 0);
                if (sai != null) suiApk = guestApk((android.content.pm.ApplicationInfo) sai).sourceDir;
            } catch (Throwable ig) {}
            ClassLoader parent = sysCl;
            try {
                if (new java.io.File(patchDex).isFile()) {
                    java.io.File opt = new java.io.File(data + "/dalvik-cache-patch");
                    opt.mkdirs();
                    parent = new dalvik.system.DexClassLoader(patchDex, opt.getAbsolutePath(), null, sysCl);
                    if (new java.io.File(suiPatch).isFile()) {
                        parent = new SuiClassLoader(suiPatch, parent);
                    }
                }
            } catch (Throwable tp) { System.out.println("SystemServerProbe: Launcher3 parent CL FAIL " + tp); }
            StringBuilder cp = new StringBuilder(apkPath);
            if (suiApk != null) cp.append(':').append(suiApk);
            cp.append(":" + System.getenv("ANDROID_DATA") + "/guest-framework/org.lineageos.platform.jar");
            java.io.File lopt = new java.io.File(data + "/dalvik-cache-launcher");
            lopt.mkdirs();
            ClassLoader lcl = new SuiClassLoader(cp.toString(), parent);
            gLauncherSuiCl = lcl;
            java.lang.reflect.Field clF = findFieldRecursive(loadedApk, "mClassLoader");
            if (clF != null) clF.set(loadedApk, lcl);
            System.out.println("SystemServerProbe: Launcher3 classloader=" + lcl + " paths=" + cp);
            System.out.flush();
            java.lang.reflect.Method makeApp = loadedApk.getClass().getDeclaredMethod("makeApplication", boolean.class, Class.forName("android.app.Instrumentation"));
            makeApp.setAccessible(true);
            Object app = makeApp.invoke(loadedApk, false, null);
            System.out.println("SystemServerProbe: Launcher3 app=" + app + " cls=" + (app == null ? null : app.getClass().getName()));
            if (app == null) return;
            gLauncherApp = app;
            try {
                java.lang.reflect.Field mia = atCls.getDeclaredField("mInitialApplication");
                mia.setAccessible(true);
                Object prevApp = mia.get(at);
                mia.set(at, app);
                System.out.println("SystemServerProbe: Launcher3 mInitialApplication " + prevApp + " -> " + atCls.getMethod("currentApplication").invoke(null));
            } catch (Throwable tm) { System.out.println("SystemServerProbe: Launcher3 set mInitialApplication FAIL " + tm); }
            try {
                android.content.Context lBase = ((android.app.Application) app).getBaseContext();
                android.content.Context lDp = lBase.createDeviceProtectedStorageContext();
                java.lang.reflect.Field lmb = findFieldRecursive(app, "mBase");
                if (lmb != null) lmb.set(app, lDp);
                if (lDp.getApplicationContext() != app) {
                    java.lang.reflect.Field loc = findFieldRecursive(lDp, "mOuterContext");
                    if (loc != null) loc.set(lDp, app);
                }
                System.out.println("SystemServerProbe: Launcher3 dp context base=" + lBase + " dp=" + lDp + " dpAppCtxIsApp=" + (lDp.getApplicationContext() == app));
                System.out.println("SystemServerProbe: Launcher3 ctxs before " + ctxDiag("lBase", lBase) + " " + ctxDiag("lDp", lDp) + " " + ctxDiag("app", (android.content.Context) app));
                fixContextPackageInfo(lDp, lBase);
                fixContextPackageInfo((android.content.Context) app, lBase);
                System.out.println("SystemServerProbe: Launcher3 ctxs after " + ctxDiag("lBase", lBase) + " " + ctxDiag("lDp", lDp) + " " + ctxDiag("app", (android.content.Context) app));
            } catch (Throwable tdp) { System.out.println("SystemServerProbe: Launcher3 dp context FAIL " + tdp); }
            try { ((android.app.Application) app).onCreate(); } catch (Throwable t) { System.out.println("SystemServerProbe: Launcher3 Application.onCreate FAIL " + t); t.printStackTrace(System.out); }
            System.out.println("SystemServerProbe: Launcher3 Application.onCreate returned");
            System.out.flush();
            java.lang.reflect.Field instF = atCls.getDeclaredField("mInstrumentation");
            instF.setAccessible(true);
            Object inst = instF.get(at);
            if (inst == null) { inst = Class.forName("android.app.Instrumentation").getDeclaredConstructor().newInstance(); instF.set(at, inst); }
            System.out.println("SystemServerProbe: Launcher3 instrumentation=" + inst);
            String actName = "com.android.launcher3.uioverrides.QuickstepLauncher";
            Object actInfo = null;
            try {
                Object cn = Class.forName("android.content.ComponentName").getConstructor(String.class, String.class).newInstance("com.android.launcher3", actName);
                actInfo = guestActivityInfo((android.content.ComponentName) cn);
                if (actInfo == null) actInfo = ipmCls.getMethod("getActivityInfo", Class.forName("android.content.ComponentName"), long.class, int.class).invoke(pm, cn, 0L, 0);
            } catch (Throwable ta) { System.out.println("SystemServerProbe: Launcher3 getActivityInfo FAIL " + ta); }
            if (actInfo == null) {
                android.content.pm.ActivityInfo ai2 = new android.content.pm.ActivityInfo();
                ai2.packageName = "com.android.launcher3";
                ai2.name = actName;
                ai2.applicationInfo = (android.content.pm.ApplicationInfo) ai;
                try { setField(ai2, "uid", 1000); } catch (Throwable ig) {}
                ai2.enabled = true;
                ai2.exported = true;
                ai2.launchMode = 2;
                ai2.taskAffinity = "";
                int themeRes = 0;
                try { themeRes = getFieldInt(ai, "theme"); } catch (Throwable ig) {}
                ai2.theme = themeRes != 0 ? themeRes : 0x7f14001b;
                ai2.flags = android.content.pm.ActivityInfo.FLAG_HARDWARE_ACCELERATED;
                ai2.screenOrientation = -1;
                ai2.configChanges = 0xff3;
                ai2.softInputMode = 0x20;
                try { setField(ai2, "resizeableActivity", true); } catch (Throwable ig) {}
                actInfo = ai2;
                System.out.println("SystemServerProbe: Launcher3 constructed ActivityInfo theme=0x" + Integer.toHexString(ai2.theme));
            }
            System.out.println("SystemServerProbe: Launcher3 actInfo=" + actInfo);
            android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_MAIN);
            intent.addCategory(android.content.Intent.CATEGORY_HOME);
            intent.setClassName("com.android.launcher3", actName);
            Class<?> actCls = lcl.loadClass(actName);
            System.out.println("SystemServerProbe: Launcher3 activity class=" + actCls + " info=" + actInfo);
            android.content.Context appCtx = (android.content.Context) app;
            android.os.IBinder token = new android.os.Binder();
            gLauncherToken = token;
            Object activity = null;
            try {
                java.lang.reflect.Method newAct = findMethodRecursive(inst.getClass(), "newActivity", Class.class, android.content.Context.class, android.os.IBinder.class, android.app.Application.class, android.content.Intent.class, android.content.pm.ActivityInfo.class, CharSequence.class, android.app.Activity.class, String.class, Object.class);
                System.out.println("SystemServerProbe: Launcher3 newActivity method=" + newAct);
                if (newAct != null && actInfo != null) {
                    activity = newAct.invoke(inst, actCls, appCtx, token, app, intent, actInfo, "Launcher3", null, null, null);
                }
            } catch (Throwable tn) {
                Throwable c = tn instanceof java.lang.reflect.InvocationTargetException && tn.getCause() != null ? tn.getCause() : tn;
                System.out.println("SystemServerProbe: Launcher3 Instrumentation.newActivity FAIL " + c);
                c.printStackTrace(System.out);
            }
            System.out.println("SystemServerProbe: Launcher3 activity=" + activity + " cls=" + (activity == null ? null : activity.getClass().getName()));
            if (activity == null) return;
            gLauncherActivity = activity;
            // The PackageManager ActivityInfo we get back has theme=0 (application theme
            // inheritance is not resolved for this synthetic activity launch), so the
            // activity falls back to Theme.DeviceDefault.System without launcher attrs.
            // Apply the manifest <application android:theme> AppTheme explicitly.
            try {
                int lTheme = getFieldInt(actInfo, "theme");
                if (lTheme == 0) lTheme = 0x7f14001b;
                activity.getClass().getMethod("setTheme", int.class).invoke(activity, Integer.valueOf(lTheme));
                System.out.println("SystemServerProbe: Launcher3 applied theme 0x" + Integer.toHexString(lTheme));
            } catch (Throwable tt) { System.out.println("SystemServerProbe: Launcher3 setTheme FAIL " + tt); }
            try { diagUserUnlocked(activity); } catch (Throwable td) { System.out.println("SystemServerProbe: diagUserUnlocked FAIL " + td); }
            // onCreate via Instrumentation.callActivityOnCreate
            try {
                java.lang.reflect.Method callCreate = findMethodRecursive(inst.getClass(), "callActivityOnCreate", android.app.Activity.class, android.os.Bundle.class);
                if (callCreate != null) callCreate.invoke(inst, activity, null);
                else { java.lang.reflect.Method oc = findMethodRecursive(activity.getClass(), "onCreate", android.os.Bundle.class); oc.invoke(activity, (Object) null); }
            } catch (Throwable tc) {
                Throwable c = tc instanceof java.lang.reflect.InvocationTargetException && tc.getCause() != null ? tc.getCause() : tc;
                System.out.println("SystemServerProbe: Launcher3 onCreate FAIL " + c);
                c.printStackTrace(System.out);
                return;
            }
            System.out.println("SystemServerProbe: Launcher3 onCreate returned");
            System.out.flush();
            try { java.lang.reflect.Method m = findMethodRecursive(activity.getClass(), "onStart"); if (m != null) m.invoke(activity); } catch (Throwable t) { System.out.println("SystemServerProbe: Launcher3 onStart FAIL " + (t.getCause() != null ? t.getCause() : t)); }
            try { java.lang.reflect.Method m = findMethodRecursive(activity.getClass(), "onResume"); if (m != null) m.invoke(activity); } catch (Throwable t) { System.out.println("SystemServerProbe: Launcher3 onResume FAIL " + (t.getCause() != null ? t.getCause() : t)); }
            System.out.println("SystemServerProbe: Launcher3 lifecycle start/resume returned");
            gLauncherResumedMs = android.os.SystemClock.uptimeMillis();
            try {
                android.view.Window win = ((android.app.Activity) activity).getWindow();
                android.view.View decor = win.getDecorView();
                gLauncherDecor = decor;
                // No WallpaperService behind the launcher in the guest: paint the framework default
                // wallpaper as the decor background so the launcher window is opaque (GPU-direct needs it).
                try {
                    android.content.res.Resources sysRes = ((android.app.Activity) activity).getPackageManager().getResourcesForApplication("android");
                    int wpId = sysRes.getIdentifier("default_wallpaper", "drawable", "android");
                    if (wpId != 0 && gGpuDirect) {
                        android.graphics.drawable.Drawable wp = sysRes.getDrawable(wpId, null);
                        if (wp instanceof android.graphics.drawable.BitmapDrawable) {
                            android.graphics.drawable.BitmapDrawable bd = (android.graphics.drawable.BitmapDrawable) wp;
                            bd.setGravity(android.view.Gravity.FILL);
                            decor.setBackground(bd);
                            System.out.println("SystemServerProbe: Launcher3 decor background = framework default_wallpaper");
                        }
                    }
                } catch (Throwable twp) { System.out.println("SystemServerProbe: Launcher3 decor wallpaper FAIL " + twp); }
                android.view.WindowManager wm = win.getWindowManager();
                android.view.WindowManager.LayoutParams lp = win.getAttributes();
                // We do not have a real ActivityRecord/WindowToken in WMS, and
                // DisplayContent.addWindowToken cannot attach an app-type token without
                // one (findAreaForToken returns TaskDisplayArea -> asTokens()==null).
                // Add the launcher decor as a system overlay window (uid 1000), for
                // which WMS creates the token/surface itself (like SystemUI windows).
                lp.type = 2038; // TYPE_APPLICATION_OVERLAY
                lp.token = null;
                lp.setTitle("Launcher3");
                System.out.println("SystemServerProbe: Launcher3 window lp type=" + lp.type + " token=" + lp.token + " decor=" + decor + " wm=" + wm + " title=" + lp.getTitle());
                decor.setVisibility(android.view.View.VISIBLE);
                wm.addView(decor, lp);
                System.out.println("SystemServerProbe: Launcher3 window addView returned");
                try {
                    new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                        () -> repairLauncherWindowVisibility(), 1500L);
                } catch (Throwable tr) { System.out.println("SystemServerProbe: Launcher3 repair schedule FAIL " + tr); }
                try {
                    java.lang.reflect.Method m = findMethodRecursive(activity.getClass(), "onWindowFocusChanged", boolean.class);
                    if (m == null) m = findMethodRecursive(activity.getClass(), "onWindowFocusChanged");
                    if (m != null) { m.setAccessible(true); m.invoke(activity, Boolean.TRUE); System.out.println("SystemServerProbe: Launcher3 onWindowFocusChanged(true) invoked"); }
                    else System.out.println("SystemServerProbe: Launcher3 onWindowFocusChanged method not found");
                } catch (Throwable tf) { System.out.println("SystemServerProbe: Launcher3 onWindowFocusChanged FAIL " + tf); }
                try { decor.requestFocus(); decor.dispatchWindowFocusChanged(true); } catch (Throwable ig) {}
            } catch (Throwable tw) {
                Throwable c = tw instanceof java.lang.reflect.InvocationTargetException && tw.getCause() != null ? tw.getCause() : tw;
                System.out.println("SystemServerProbe: Launcher3 window addView FAIL " + c);
                c.printStackTrace(System.out);
            }
            System.out.println("SystemServerProbe: Launcher3 in-process startup finished");
            System.out.flush();
            try {
                final android.os.Handler kh = new android.os.Handler(android.os.Looper.getMainLooper());
                kh.postDelayed(new Runnable() {
                    @Override public void run() {
                        try { keepGuestAwake(); } catch (Throwable t) {}
                        kh.postDelayed(this, 10000L);
                    }
                }, 100L);
                System.out.println("SystemServerProbe: guest power keepalive scheduled");
            } catch (Throwable tk) { System.out.println("SystemServerProbe: power keepalive schedule FAIL " + tk); }
        } catch (Throwable t) {
            Throwable c = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: Launcher3 startup FAIL " + c);
            c.printStackTrace(System.out);
            System.out.flush();
        }
    }
    static void scheduleWindowDiag() {
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() { scheduleMirrorRenderer(); }
            }, 700L);
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() { dumpWindowState("t+2s"); }
            }, 2000L);
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() { dumpWindowState("t+5s"); }
            }, 5000L);
        } catch (Throwable t) { System.out.println("SystemServerProbe: window diag sched FAIL " + t); }
    }
    static void probeDisplayTokensLabel(String label) {
        try {
            Class<?> dc = Class.forName("com.android.server.display.DisplayControl");
            java.lang.reflect.Method mGetIds = dc.getMethod("getPhysicalDisplayIds");
            java.lang.reflect.Method mGetTok = dc.getMethod("getPhysicalDisplayToken", long.class);
            long[] ids = null;
            try { ids = (long[]) mGetIds.invoke(null); System.out.println("SystemServerProbe: DCTRL " + label + " physicalIds=" + java.util.Arrays.toString(ids)); }
            catch (Throwable t) { Throwable c = t.getCause()!=null?t.getCause():t; System.out.println("SystemServerProbe: DCTRL " + label + " getPhysicalDisplayIds ERR " + c); }
            if (ids != null) for (long id : ids) {
                try { Object tok = mGetTok.invoke(null, id); System.out.println("SystemServerProbe: DCTRL " + label + " token(" + id + ")=" + tok + " cls=" + (tok==null?null:tok.getClass().getName())); }
                catch (Throwable t) { Throwable c = t.getCause()!=null?t.getCause():t; System.out.println("SystemServerProbe: DCTRL " + label + " token(" + id + ") ERR " + c); }
            }
            Class<?> smc = Class.forName("android.os.ServiceManager");
            Object wms = smc.getMethod("getService", String.class).invoke(null, "window");
            Object root = null;
            java.lang.reflect.Field rf = findFieldRecursive(wms, "mRoot");
            if (rf != null) root = rf.get(wms);
            System.out.println("SystemServerProbe: DCTRL " + label + " wms=" + wms + " root=" + (root==null?null:root.getClass().getName()));
            if (root != null) {
                for (java.lang.reflect.Field f : root.getClass().getDeclaredFields()) {
                    String n = f.getName();
                    if (!n.toLowerCase().contains("display")) continue;
                    try { f.setAccessible(true); Object v = f.get(root); System.out.println("SystemServerProbe: DCTRL " + label + " root." + n + "=" + v + " cls=" + (v==null?null:v.getClass().getName())); } catch (Throwable tt) {}
                }
                Object dcObj = root.getClass().getMethod("getDefaultDisplay").invoke(root);
                if (dcObj != null) {
                    System.out.println("SystemServerProbe: DCTRL " + label + " defaultDisplay cls=" + dcObj.getClass().getName());
                    for (Class<?> cc = dcObj.getClass(); cc != null && cc != Object.class; cc = cc.getSuperclass()) {
                        for (java.lang.reflect.Field f : cc.getDeclaredFields()) {
                            if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                            String n = f.getName();
                            if (!(n.equals("mDisplayToken") || n.equals("mDisplayId") || n.equals("mDisplayInfo") || n.equals("mDisplayContent") || n.contains("LayerStack") || n.contains("Surface") || n.contains("Root"))) continue;
                            try { f.setAccessible(true); Object v = f.get(dcObj); String vs = String.valueOf(v); if (vs.length() > 160) vs = vs.substring(0,160)+"..."; System.out.println("SystemServerProbe: DCTRL " + label + " DC." + n + "=" + vs + " cls=" + (v==null?null:v.getClass().getName())); } catch (Throwable tt) {}
                        }
                    }
                    System.out.println("SystemServerProbe: DCTRL " + label + " DC all field names:");
                    StringBuilder names = new StringBuilder();
                    for (Class<?> cc = dcObj.getClass(); cc != null && cc != Object.class; cc = cc.getSuperclass()) for (java.lang.reflect.Field f : cc.getDeclaredFields()) { if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) names.append(f.getName()).append(" "); }
                    System.out.println("SystemServerProbe: DCTRL " + label + " DC fields " + names);
                }
            }
        } catch (Throwable t) { System.out.println("SystemServerProbe: DCTRL " + label + " FAIL " + t); }
        System.out.flush();
    }
    static android.view.SurfaceControl gOverlaySc;
    static android.view.Surface gOverlaySurface;
    static void tryExperimentB(String label) {
        try {
            Object token = null;
            try {
                Class<?> dc = Class.forName("com.android.server.display.DisplayControl");
                long[] ids = (long[]) dc.getMethod("getPhysicalDisplayIds").invoke(null);
                if (ids != null && ids.length > 0) token = dc.getMethod("getPhysicalDisplayToken", long.class).invoke(null, ids[0]);
            } catch (Throwable t) { System.out.println("SystemServerProbe: EXPB " + label + " phys token ERR " + (t.getCause()!=null?t.getCause():t)); }
            // prefer WMS offscreen display token if present
            Object wms = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "window");
            Object root = findFieldRecursive(wms, "mRoot").get(wms);
            Object wmsToken = null;
            try {
                Object dcObj = root.getClass().getMethod("getDefaultDisplay").invoke(root);
                java.lang.reflect.Field tokf = findFieldRecursive(dcObj, "mDisplayToken");
                if (tokf != null) { wmsToken = tokf.get(dcObj); System.out.println("SystemServerProbe: EXPB " + label + " DCont token=" + wmsToken + " cls=" + (wmsToken==null?null:wmsToken.getClass().getName())); }
                else System.out.println("SystemServerProbe: EXPB " + label + " mDisplayToken field not found on " + dcObj.getClass().getName());
            } catch (Throwable t) { System.out.println("SystemServerProbe: EXPB " + label + " get WMS token ERR " + t); }
            if (gOverlaySc == null) {
                android.view.SurfaceControl.Builder b = new android.view.SurfaceControl.Builder()
                    .setName("silver-host-overlay")
                    .setBufferSize(1240, 2772)
                    .setFormat(android.graphics.PixelFormat.TRANSLUCENT);
                try { b.setParent(null); } catch (Throwable ig) {}
                gOverlaySc = b.build();
                gOverlaySurface = new android.view.Surface(gOverlaySc);
                System.out.println("SystemServerProbe: EXPB created overlay sc=" + gOverlaySc + " surface=" + gOverlaySurface + " valid=" + gOverlaySurface.isValid());
            }
            Class<?> txCls = android.view.SurfaceControl.Transaction.class;
            java.lang.reflect.Method mSetDisplaySurface = txCls.getMethod("setDisplaySurface", IBinder.class, android.view.Surface.class);
            java.lang.reflect.Method mSetDisplayLayerStack = txCls.getMethod("setDisplayLayerStack", IBinder.class, int.class);
            java.lang.reflect.Method mSetLayerStack = txCls.getMethod("setLayerStack", android.view.SurfaceControl.class, int.class);
            android.view.SurfaceControl.Transaction tx = new android.view.SurfaceControl.Transaction();
            mSetLayerStack.invoke(tx, gOverlaySc, 0);
            tx.setLayer(gOverlaySc, 0x7ffffffe);
            tx.setPosition(gOverlaySc, 0f, 0f);
            tx.setAlpha(gOverlaySc, 1.0f);
            try { txCls.getMethod("show", android.view.SurfaceControl.class).invoke(tx, gOverlaySc); } catch (Throwable ig) { System.out.println("SystemServerProbe: EXPB show method ERR " + ig); }
            Object useTok = wmsToken != null ? wmsToken : token;
            System.out.println("SystemServerProbe: EXPB " + label + " useToken=" + useTok + " wmsToken=" + wmsToken + " physToken=" + token);
            if (useTok != null) {
                try { mSetDisplayLayerStack.invoke(tx, (IBinder) useTok, 0); System.out.println("SystemServerProbe: EXPB " + label + " setDisplayLayerStack(0) OK"); } catch (Throwable t) { Throwable c = t.getCause()!=null?t.getCause():t; System.out.println("SystemServerProbe: EXPB " + label + " setDisplayLayerStack ERR " + c); }
                try { mSetDisplaySurface.invoke(tx, (IBinder) useTok, gOverlaySurface); System.out.println("SystemServerProbe: EXPB " + label + " setDisplaySurface OK"); } catch (Throwable t) { Throwable c = t.getCause()!=null?t.getCause():t; System.out.println("SystemServerProbe: EXPB " + label + " setDisplaySurface ERR " + c); }
            }
            tx.apply();
            try { txCls.getMethod("close").invoke(tx); } catch (Throwable ig) {}
            System.out.println("SystemServerProbe: EXPB " + label + " apply done");
        } catch (Throwable t) { System.out.println("SystemServerProbe: EXPB " + label + " FAIL " + t + (t.getCause()!=null?(" cause="+t.getCause()):"")); }
        System.out.flush();
    }
    static final int MIRROR_MAGIC = 0x534D4952;
    static final int MIRROR_VERSION = 1;
    static final int MIRROR_HEADER_OFF = 0x100000;
    static final int MIRROR_MAGIC_OFF = 0x100000;
    static final int MIRROR_VER_OFF = 0x100004;
    static final int MIRROR_W_OFF = 0x100008;
    static final int MIRROR_H_OFF = 0x10000C;
    static final int MIRROR_TILEH_OFF = 0x100010;
    static final int MIRROR_TILECOUNT_OFF = 0x100014;
    static final int MIRROR_FRAMESEQ_OFF = 0x100018;
    static final int MIRROR_TIMESTAMP_OFF = 0x100020;
    static final int MIRROR_TILESEQ_OFF = 0x100040;
    static final int MIRROR_TILEDATA_OFF = 0x102000;
    static final int MIRROR_W = 1240;
    static final int MIRROR_H = 2772;
    static final int MIRROR_TILE_H = 64;
    static final int MIRROR_TILE_COUNT = 44;
    static final int MIRROR_STRIDE = MIRROR_W * MIRROR_TILE_H * 4;
    static final int MIRROR_FILE_SIZE = MIRROR_TILEDATA_OFF + MIRROR_TILE_COUNT * MIRROR_STRIDE;
    static final int MIRROR_DESKTOP_OFF = 0x1000F0;
    static final long MIRROR_ALL_TILES_MASK = (1L << MIRROR_TILE_COUNT) - 1L;
    static final Object gMirrorDrawLock = new Object();
    static final java.util.Map<String, Integer> gMirrorTitleDrawGen = new java.util.HashMap<>();
    static final java.util.Map<String, Integer> gMirrorLastCapturedDrawGen = new java.util.HashMap<>();
    static final java.util.Map<String, android.view.ViewTreeObserver.OnDrawListener> gMirrorDrawListeners = new java.util.HashMap<>();
    static java.io.RandomAccessFile gMirrorRaf;
    static java.nio.MappedByteBuffer gMirrorBuf;
    static android.graphics.Bitmap gMirrorBitmap;
    static android.graphics.Canvas gMirrorCanvas;
    static int[] gMirrorPixels;
    static long gLauncherAlphaLogNs = 0L;
    static int gMirrorFrameSeq;
    static int gMirrorFrames;
    static long gMirrorLastLogNs;
    static long gMirrorTotalRenderNs;
    static long gMirrorTotalWriteNs;
    static boolean gMirrorFailedLogged;
    static java.util.Map<String, Boolean> gMirrorDrawFailLogged = new java.util.HashMap<>();
    static boolean gMirrorScheduled;
    static volatile boolean gMirrorDirty = true;
    static volatile long gMirrorLastCaptureNs;
    static java.util.List<android.view.ViewTreeObserver.OnDrawListener> gMirrorOnDrawListeners = new java.util.ArrayList<>();
    static android.view.View gInputTarget;
    static long gInputDownTime;
    static int gInputLastX, gInputLastY;
    static int gInputLastType = -1;
    static int gInputDownX, gInputDownY;
    static boolean gInputDownShadeExpanded;
    static volatile String gInputDownLauncherState = "";
    static volatile int gHostBattLevel = 80;
    static volatile int gHostBattStatus = 2;
    static volatile int gHostBattPlugged = 1;
    static volatile int gHostBattTemp = 300;
    static volatile int gHostBattVolt = 4200;
    static volatile int gHostWifi = 0, gHostWifiLevel = 0, gHostMobile = 0, gHostAirplane = 0;
    static volatile int gHostRinger = 2, gHostMusicVol = 0, gHostMusicMax = 15, gHostRingVol = 0, gHostRingMax = 7;
    static volatile long gHostEpoch = 0L;
    static volatile String gHostTz = "";
    static volatile int gHostStatusSeq = -1;
    static boolean gDemoEntered;
    static long gLastHostStatusLog;
    static boolean gStatusBarTreeDumped;
    static boolean gHostStatusScheduled;
    static Object gHealthCb;
    static Class<?> gHealthInfoCls;
    static java.lang.reflect.Method gHealthCbOn;
    static boolean gInputScheduled;

    static synchronized boolean initMirrorBuffer() {
        if (gMirrorBuf != null) return true;
        try {
            String data = System.getenv("ANDROID_DATA");
            if (data == null || data.isEmpty()) data = "/data/user/0/dev.silver.shell/files";
            java.io.File f = new java.io.File(data, "root/dev/display");
            f.getParentFile().mkdirs();
            gMirrorRaf = new java.io.RandomAccessFile(f, "rw");
            if (gMirrorRaf.length() < MIRROR_FILE_SIZE) gMirrorRaf.setLength(MIRROR_FILE_SIZE);
            gMirrorBuf = gMirrorRaf.getChannel().map(java.nio.channels.FileChannel.MapMode.READ_WRITE, 0, MIRROR_FILE_SIZE);
            gMirrorBuf.order(java.nio.ByteOrder.LITTLE_ENDIAN);
            gMirrorBuf.putInt(0x80008, 0);
            if (gMirrorBuf.getInt(MIRROR_MAGIC_OFF) != MIRROR_MAGIC || gMirrorBuf.getInt(MIRROR_VER_OFF) != MIRROR_VERSION) {
                gMirrorBuf.putInt(MIRROR_MAGIC_OFF, MIRROR_MAGIC);
                gMirrorBuf.putInt(MIRROR_VER_OFF, MIRROR_VERSION);
                gMirrorBuf.putInt(MIRROR_W_OFF, MIRROR_W);
                gMirrorBuf.putInt(MIRROR_H_OFF, MIRROR_H);
                gMirrorBuf.putInt(MIRROR_TILEH_OFF, MIRROR_TILE_H);
                gMirrorBuf.putInt(MIRROR_TILECOUNT_OFF, MIRROR_TILE_COUNT);
                gMirrorBuf.putInt(MIRROR_FRAMESEQ_OFF, 0);
                gMirrorBuf.putLong(MIRROR_TIMESTAMP_OFF, 0L);
                for (int i = 0; i < MIRROR_TILE_COUNT; i++) gMirrorBuf.putInt(MIRROR_TILESEQ_OFF + i * 4, 0);
                gMirrorBuf.force();
            }
            gMirrorFrameSeq = gMirrorBuf.getInt(MIRROR_FRAMESEQ_OFF);
            System.out.println("SystemServerProbe: Mirror mapped " + f.getAbsolutePath() + " size=" + MIRROR_FILE_SIZE + " tileCount=" + MIRROR_TILE_COUNT + " stride=" + MIRROR_STRIDE);
            System.out.flush();
            return true;
        } catch (Throwable t) {
            if (!gMirrorFailedLogged) { gMirrorFailedLogged = true; System.out.println("SystemServerProbe: Mirror init FAIL " + t); t.printStackTrace(System.out); System.out.flush(); }
            return false;
        }
    }

    static final java.util.Map<String, Long> gMirrorWinHiddenSince = new java.util.HashMap<>();
    static boolean mirrorWindowVisible(String title) {
        try {
            Class<?> smc = Class.forName("android.os.ServiceManager");
            Object wms = smc.getMethod("getService", String.class).invoke(null, "window");
            java.lang.reflect.Field mf = findFieldRecursive(wms, "mWindowMap");
            if (mf == null) return true;
            java.util.Map map = (java.util.Map) mf.get(wms);
            if (map == null) return true;
            for (Object o : map.values()) {
                java.lang.reflect.Field af = findFieldRecursive(o, "mAttrs");
                if (af == null) continue;
                android.view.WindowManager.LayoutParams lp = (android.view.WindowManager.LayoutParams) af.get(o);
                if (!title.equals(String.valueOf(lp.getTitle()))) continue;
                java.lang.reflect.Field hf = findFieldRecursive(o, "mHidden");
                boolean hidden = hf != null && hf.getBoolean(o);
                java.lang.reflect.Field vf = findFieldRecursive(o, "mViewVisibility");
                int vis = vf != null ? vf.getInt(o) : 0;
                java.lang.reflect.Field af2 = findFieldRecursive(o, "mShownAlpha");
                float alpha = af2 != null ? af2.getFloat(o) : 1f;
                java.lang.reflect.Field hsf = findFieldRecursive(o, "mHasSurface");
                boolean hasSurf = hsf == null || hsf.getBoolean(o);
                boolean visible = hasSurf && !hidden && vis == 0 && alpha > 0.01f;
                if (visible) { gMirrorWinHiddenSince.remove(title); return true; }
                long now = System.nanoTime();
                Long since = gMirrorWinHiddenSince.get(title);
                if (since == null) { gMirrorWinHiddenSince.put(title, now); return true; }
                if (now - since > 250000000L) return false;
                return true;
            }
        } catch (Throwable t) { }
        return true;
    }

    static void mirrorDumpViewTree(StringBuilder sb, android.view.View v, int depth) {
        if (v == null || depth > 12) return;
        for (int i = 0; i < depth; i++) sb.append("  ");
        sb.append(v.getClass().getName()).append(" vis=").append(v.getVisibility()).append(" a=").append(v.getAlpha()).append(" ").append(v.getWidth()).append("x").append(v.getHeight()).append(" at=").append(v.isAttachedToWindow()).append(" wn=").append(v.willNotDraw());
        if (v instanceof android.widget.TextView) sb.append(" text=").append(((android.widget.TextView) v).getText());
        sb.append("\n");
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            int n = Math.min(vg.getChildCount(), 40);
            for (int i = 0; i < n; i++) mirrorDumpViewTree(sb, vg.getChildAt(i), depth + 1);
        }
    }

    static void renderMirrorFrame() {
        if (!initMirrorBuffer()) return;
        long t0 = System.nanoTime();
        if (gMirrorBitmap == null) {
            gMirrorBitmap = android.graphics.Bitmap.createBitmap(MIRROR_W, MIRROR_H, android.graphics.Bitmap.Config.ARGB_8888);
            gMirrorCanvas = new android.graphics.Canvas(gMirrorBitmap);
            gMirrorPixels = new int[MIRROR_W * MIRROR_H];
        }
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            java.lang.reflect.Field sf = wmg.getDeclaredField("sDefaultWindowManager");
            sf.setAccessible(true);
            Object inst = sf.get(null);
            java.lang.reflect.Field vf = wmg.getDeclaredField("mViews");
            vf.setAccessible(true);
            java.lang.reflect.Field rf = wmg.getDeclaredField("mRoots");
            rf.setAccessible(true);
            java.util.List views = inst == null ? null : (java.util.List) vf.get(inst);
            java.util.List roots = inst == null ? null : (java.util.List) rf.get(inst);
            gMirrorCanvas.save();
            gMirrorCanvas.drawColor(android.graphics.Color.BLACK);
            int visibleCount = 0;
            StringBuilder drawnTitles = new StringBuilder();
            if (views != null) {
                Integer[] order = new Integer[views.size()];
                String[] titles = new String[views.size()];
                for (int i = 0; i < views.size(); i++) {
                    String title = "";
                    try {
                        if (roots != null && i < roots.size()) {
                            java.lang.reflect.Field af = findFieldRecursive(roots.get(i), "mWindowAttributes");
                            android.view.WindowManager.LayoutParams lp = (android.view.WindowManager.LayoutParams) af.get(roots.get(i));
                            title = String.valueOf(lp.getTitle());
                        }
                    } catch (Throwable ig) {}
                    titles[i] = title;
                    order[i] = i;
                }
                java.util.Arrays.sort(order, (a, b) -> Integer.compare(mirrorZ(titles[a]), mirrorZ(titles[b])));
                for (int oi = 0; oi < order.length; oi++) {
                    int i = order[oi];
                    String title = titles[i];
                    android.view.View v = (android.view.View) views.get(i);
                    int w = v.getWidth(), h = v.getHeight();
                    if (w <= 0 || h <= 0 || v.getVisibility() != android.view.View.VISIBLE || !v.isAttachedToWindow()) continue;
                    if (!mirrorWindowVisible(title)) continue;
                    int left = 0, top = 0;
                    if (title.contains("ScreenDecorOverlayBottom")) top = MIRROR_H - h;
                    else if (title.contains("ScreenDecorOverlay") || title.contains("StatusBar")) top = 0;
                    else if (title.contains("NotificationShade")) top = 0;
                    gMirrorCanvas.save();
                    gMirrorCanvas.translate(left, top);
                    gMirrorCanvas.clipRect(0, 0, w, h);
                    try {
                        v.draw(gMirrorCanvas);
                        visibleCount++;
                        if (title.contains("StatusBar") && (gMirrorFrames == 0 || gMirrorFrames == 8)) {
                            StringBuilder vt = new StringBuilder();
                            mirrorDumpViewTree(vt, v, 0);
                            System.out.println("SystemServerProbe: Mirror viewtree frame=" + gMirrorFrames + " title=" + title + "\n" + vt);
                        }
                        if (gMirrorFrames < 3) drawnTitles.append(title).append("(").append(w).append("x").append(h).append("@").append(top).append(",vis=").append(v.getVisibility()).append(",cls=").append(v.getClass().getSimpleName()).append(") ");
                    } catch (Throwable dt) {
                        if (!gMirrorDrawFailLogged.containsKey(title)) {
                            gMirrorDrawFailLogged.put(title, true);
                            System.out.println("SystemServerProbe: Mirror draw FAIL title=" + title + " :: " + dt);
                        }
                    }
                    gMirrorCanvas.restore();
                }
            }
            gMirrorCanvas.restore();
            long t1 = System.nanoTime();
            gMirrorBitmap.getPixels(gMirrorPixels, 0, MIRROR_W, 0, 0, MIRROR_W, MIRROR_H);
            int nonBlack = 0;
            for (int pi = 0; pi < gMirrorPixels.length; pi++) if ((gMirrorPixels[pi] & 0x00FFFFFF) != 0) nonBlack++;
            if (gMirrorFrames < 3) {
                System.out.println("SystemServerProbe: Mirror draw0 visible=" + visibleCount + " nonBlack=" + nonBlack + " titles=" + drawnTitles);
                System.out.flush();
            }
            for (int tile = 0; tile < MIRROR_TILE_COUNT; tile++) {
                int y = tile * MIRROR_TILE_H;
                int rows = Math.min(MIRROR_TILE_H, MIRROR_H - y);
                int seqOff = MIRROR_TILESEQ_OFF + tile * 4;
                int seq = gMirrorBuf.getInt(seqOff);
                gMirrorBuf.putInt(seqOff, seq + 1);
                java.nio.ByteBuffer tb = gMirrorBuf.duplicate();
                tb.order(java.nio.ByteOrder.LITTLE_ENDIAN);
                tb.position(MIRROR_TILEDATA_OFF + tile * MIRROR_STRIDE);
                tb.asIntBuffer().put(gMirrorPixels, y * MIRROR_W, rows * MIRROR_W);
                gMirrorBuf.putInt(seqOff, seq + 2);
            }
            gMirrorFrameSeq++;
            gMirrorBuf.putInt(MIRROR_TILECOUNT_OFF, MIRROR_TILE_COUNT);
            gMirrorBuf.putInt(MIRROR_W_OFF, MIRROR_W);
            gMirrorBuf.putInt(MIRROR_H_OFF, MIRROR_H);
            gMirrorBuf.putInt(MIRROR_TILEH_OFF, MIRROR_TILE_H);
            gMirrorBuf.putInt(MIRROR_FRAMESEQ_OFF, gMirrorFrameSeq);
            gMirrorBuf.putLong(MIRROR_TIMESTAMP_OFF, System.currentTimeMillis());
            long t2 = System.nanoTime();
            if (gMirrorFrames < 5) {
                System.out.println("SystemServerProbe: Mirror tile0 firstPix=" + Integer.toHexString(gMirrorBuf.getInt(MIRROR_TILEDATA_OFF)) + " src0=" + Integer.toHexString(gMirrorPixels[0]) + " srcNonBlackFirstRow=" + java.util.Arrays.stream(java.util.Arrays.copyOfRange(gMirrorPixels, 0, MIRROR_W)).filter(v -> (v & 0x00FFFFFF) != 0).count());
            }
            gMirrorFrames++;
            gMirrorTotalRenderNs += (t1 - t0);
            gMirrorTotalWriteNs += (t2 - t1);
            if (gMirrorLastLogNs == 0 || t2 - gMirrorLastLogNs >= 3000000000L) {
                int n = gMirrorFrames;
                System.out.println("SystemServerProbe: Mirror frame=" + gMirrorFrameSeq + " frames=" + n + " visible=" + visibleCount + " nonBlack=" + nonBlack + " lastRenderMs=" + String.format(java.util.Locale.US, "%.1f", (t1 - t0) / 1e6) + " lastWriteMs=" + String.format(java.util.Locale.US, "%.1f", (t2 - t1) / 1e6) + " avgRenderMs=" + String.format(java.util.Locale.US, "%.1f", gMirrorTotalRenderNs / 1e6 / n) + " avgWriteMs=" + String.format(java.util.Locale.US, "%.1f", gMirrorTotalWriteNs / 1e6 / n));
                System.out.flush();
                gMirrorLastLogNs = t2;
            }
        } catch (Throwable t) {
            if (!gMirrorFailedLogged) { gMirrorFailedLogged = true; System.out.println("SystemServerProbe: Mirror frame FAIL " + t); t.printStackTrace(System.out); System.out.flush(); }
        }
    }

    static int mirrorZ(String title) {
        if (title.contains("ShellDropTarget")) return 0;
        if (title.toLowerCase().contains("launcher3")) return 5;
        if (title.contains("ScreenDecorOverlayBottom")) return 10;
        if (title.contains("ScreenDecorOverlay")) return 11;
        if (title.contains("NotificationShade")) return 20;
        if (title.contains("StatusBar")) return 30;
        return 15;
    }

    static void mirrorPixelCopyTest() {
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            java.lang.reflect.Field sf = wmg.getDeclaredField("sDefaultWindowManager");
            sf.setAccessible(true);
            Object inst = sf.get(null);
            java.lang.reflect.Field vf = wmg.getDeclaredField("mViews");
            vf.setAccessible(true);
            java.lang.reflect.Field rf = wmg.getDeclaredField("mRoots");
            rf.setAccessible(true);
            java.util.List views = (java.util.List) vf.get(inst);
            java.util.List roots = (java.util.List) rf.get(inst);
            final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
            for (int i = 0; i < views.size(); i++) {
                android.view.View v = (android.view.View) views.get(i);
                String title = "";
                try {
                    java.lang.reflect.Field af = findFieldRecursive(roots.get(i), "mWindowAttributes");
                    android.view.WindowManager.LayoutParams lp = (android.view.WindowManager.LayoutParams) af.get(roots.get(i));
                    title = String.valueOf(lp.getTitle());
                } catch (Throwable ig) {}
                if (!title.contains("StatusBar")) continue;
                java.lang.reflect.Field sfF = findFieldRecursive(roots.get(i), "mSurface");
                final android.view.Surface surface = (android.view.Surface) sfF.get(roots.get(i));
                final int w = v.getWidth(), h = v.getHeight();
                if (surface == null || !surface.isValid() || w <= 0 || h <= 0) { System.out.println("SystemServerProbe: PC test no surface title=" + title + " surf=" + surface + " valid=" + (surface != null && surface.isValid()) + " " + w + "x" + h); continue; }
                final android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
                System.out.println("SystemServerProbe: PC test request title=" + title + " surf=" + surface + " size=" + w + "x" + h);
                try {
                    android.view.PixelCopy.request(surface, bmp, new android.view.PixelCopy.OnPixelCopyFinishedListener() {
                        @Override public void onPixelCopyFinished(int resultCode) {
                            int nb = 0;
                            int[] px = new int[bmp.getWidth() * bmp.getHeight()];
                            bmp.getPixels(px, 0, bmp.getWidth(), 0, 0, bmp.getWidth(), bmp.getHeight());
                            for (int pxi = 0; pxi < px.length; pxi++) if ((px[pxi] & 0x00FFFFFF) != 0) nb++;
                            System.out.println("SystemServerProbe: PC test result=" + resultCode + " nonBlack=" + nb + " firstPix=" + (px.length > 0 ? Integer.toHexString(px[0]) : "?"));
                            System.out.flush();
                        }
                    }, main);
                } catch (Throwable t) { System.out.println("SystemServerProbe: PC test request FAIL " + t); }
            }
        } catch (Throwable t) { System.out.println("SystemServerProbe: PC test outer FAIL " + t); }
        System.out.flush();
    }
    static android.view.View mirrorFindClass(android.view.View v, String clsName, int depth) {
        if (v == null || depth > 12) return null;
        if (v.getClass().getName().equals(clsName)) return v;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                android.view.View r = mirrorFindClass(vg.getChildAt(i), clsName, depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }
    static final class MirrorPcWindow {
        String title;
        android.view.View view;
        android.view.Surface surface;
        int left, top, w, h;
        android.graphics.Bitmap bmp;
        boolean ok;
        boolean dirty;
    }
    static final class MirrorPcSlot {
        int id;
        int state; // 0=free, 1=capturing, 2=ready, 3=composing
        long gen;
        long configGen;
        long startNs, doneNs;
        int pending, ok, total;
        long dirtyTileMask;
        java.util.List<MirrorPcWindow> wins = new java.util.ArrayList<>();
        java.util.Map<String, android.graphics.Bitmap> bmps = new java.util.HashMap<>();
    }
    static final int MIRROR_PC_SLOT_COUNT = 4;
    static final MirrorPcSlot[] gMirrorPcSlots = new MirrorPcSlot[MIRROR_PC_SLOT_COUNT];
    static final Object gMirrorPcLock = new Object();
    static final java.util.ArrayDeque<MirrorPcSlot> gMirrorPcReadyQueue = new java.util.ArrayDeque<>();
    static long gMirrorPcGenNext;
    static volatile long gMirrorPcConfigGen;
    static volatile String gMirrorPcWindowSig = "";
    static boolean gMirrorPcWorkerStarted;
    static android.graphics.Paint gMirrorComposePaint;
    static int[] gMirrorPrevPixels;
    static boolean gMirrorPrevValid;
    static java.nio.ByteBuffer gMirrorTileWriter;
    static long gMirrorLogWindowStartNs;
    static long gMirrorLogWindowFrames;
    static long gMirrorLogLatencySumMs;
    static boolean gMirrorLastDesktopMode;
    static boolean gMirrorLastDesktopModeValid;
    static int[] gMirrorLayerPixels;
    static java.nio.ByteBuffer gMirrorPixelsDirect;
    static java.nio.IntBuffer gMirrorPixelsDirectInt;
    static java.nio.ByteBuffer gMirrorLayerDirect;
    static java.nio.IntBuffer gMirrorLayerDirectInt;
    static android.view.View gMirrorBenchView;
    static boolean gMirrorBenchActive;
    static long gMirrorBenchCheckNs;
    static java.io.File gMirrorBenchFile;

    static void mirrorEnsureDrawListener(final String title, android.view.View v) {
        if (title == null || title.isEmpty() || v == null) return;
        synchronized (gMirrorDrawLock) {
            if (gMirrorDrawListeners.containsKey(title)) return;
        }
        try {
            android.view.ViewTreeObserver vto = v.getViewTreeObserver();
            if (vto == null || !vto.isAlive()) return;
            android.view.ViewTreeObserver.OnDrawListener dl = new android.view.ViewTreeObserver.OnDrawListener() {
                @Override public void onDraw() {
                    synchronized (gMirrorDrawLock) {
                        Integer g = gMirrorTitleDrawGen.get(title);
                        gMirrorTitleDrawGen.put(title, (g == null ? 0 : g) + 1);
                    }
                    gMirrorDirty = true;
                }
            };
            vto.addOnDrawListener(dl);
            synchronized (gMirrorDrawLock) { gMirrorDrawListeners.put(title, dl); }
        } catch (Throwable t) { }
    }

    static void mirrorPcStartWorker() {
        if (gMirrorPcWorkerStarted) return;
        gMirrorPcWorkerStarted = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (true) {
                    MirrorPcSlot slot;
                    synchronized (gMirrorPcLock) {
                        while (gMirrorPcReadyQueue.isEmpty()) {
                            try { gMirrorPcLock.wait(); } catch (InterruptedException ie) { return; }
                        }
                        slot = gMirrorPcReadyQueue.poll();
                        slot.state = 3;
                    }
                    try { mirrorPcCompose(slot); } catch (Throwable t) {
                        if (!gMirrorFailedLogged) { gMirrorFailedLogged = true; System.out.println("SystemServerProbe: Mirror PC compose FAIL " + t); t.printStackTrace(System.out); System.out.flush(); }
                    }
                    synchronized (gMirrorPcLock) {
                        slot.wins.clear();
                        slot.state = 0;
                    }
                }
            }
        }, "MirrorPcCompose");
        t.setDaemon(true);
        t.start();
    }

    static void mirrorBlendLayer(android.graphics.Bitmap bmp, int w, int h, int left, int top) {
        int n = w * h;
        if (gMirrorLayerPixels == null || gMirrorLayerPixels.length < n) gMirrorLayerPixels = new int[n];
        if (gMirrorLayerDirect == null || gMirrorLayerDirect.capacity() < n * 4) {
            gMirrorLayerDirect = java.nio.ByteBuffer.allocateDirect(n * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            gMirrorLayerDirectInt = gMirrorLayerDirect.asIntBuffer();
        }
        gMirrorLayerDirect.clear();
        bmp.copyPixelsToBuffer(gMirrorLayerDirect);
        gMirrorLayerDirectInt.position(0);
        gMirrorLayerDirectInt.get(gMirrorLayerPixels, 0, n);
        for (int row = 0; row < h; row++) {
            int dy = top + row;
            if (dy < 0 || dy >= MIRROR_H) continue;
            int sx = Math.max(0, -left);
            int ex = Math.min(w, MIRROR_W - left);
            int srow = row * w;
            int drow = dy * MIRROR_W + left;
            for (int sx1 = sx; sx1 < ex; sx1++) {
                int sp = gMirrorLayerPixels[srow + sx1];
                int sa = sp >>> 24;
                if (sa == 0) continue;
                int di = drow + sx1;
                if (sa == 255) { gMirrorPixels[di] = sp; continue; }
                int dp = gMirrorPixels[di];
                int da = dp >>> 24;
                if (da == 0) { gMirrorPixels[di] = sp; continue; }
                int outA = sa + da * (255 - sa) / 255;
                int wS = sa * 255;
                int wD = da * (255 - sa);
                int den = outA * 255;
                int outR = (((sp >> 16) & 255) * wS + ((dp >> 16) & 255) * wD) / den;
                int outG = (((sp >> 8) & 255) * wS + ((dp >> 8) & 255) * wD) / den;
                int outB = ((sp & 255) * wS + (dp & 255) * wD) / den;
                gMirrorPixels[di] = (outA << 24) | (outR << 16) | (outG << 8) | outB;
            }
        }
    }

    static void mirrorPcCompose(MirrorPcSlot slot) {
        if (gMirrorBitmap == null) {
            gMirrorBitmap = android.graphics.Bitmap.createBitmap(MIRROR_W, MIRROR_H, android.graphics.Bitmap.Config.ARGB_8888);
            gMirrorCanvas = new android.graphics.Canvas(gMirrorBitmap);
            gMirrorPixels = new int[MIRROR_W * MIRROR_H];
            gMirrorPrevPixels = new int[MIRROR_W * MIRROR_H];
            gMirrorComposePaint = new android.graphics.Paint();
            gMirrorPixelsDirect = java.nio.ByteBuffer.allocateDirect(MIRROR_W * MIRROR_H * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            gMirrorPixelsDirectInt = gMirrorPixelsDirect.asIntBuffer();
            gMirrorTileWriter = gMirrorBuf.duplicate();
            gMirrorTileWriter.order(java.nio.ByteOrder.LITTLE_ENDIAN);
        }
        long t0 = System.nanoTime();
        int drawn = 0;
        int baseIdx = -1;
        for (int wi = 0; wi < slot.wins.size(); wi++) {
            MirrorPcWindow win = slot.wins.get(wi);
            if (win.ok && win.bmp != null && win.left == 0 && win.top == 0 && win.w == MIRROR_W && win.h == MIRROR_H) baseIdx = wi;
        }
        boolean desktopMode = baseIdx < 0;
        if (baseIdx >= 0) {
            MirrorPcWindow base = slot.wins.get(baseIdx);
            gMirrorPixelsDirect.clear();
            base.bmp.copyPixelsToBuffer(gMirrorPixelsDirect);
            gMirrorPixelsDirectInt.position(0);
            gMirrorPixelsDirectInt.get(gMirrorPixels, 0, MIRROR_W * MIRROR_H);
            if (base.title.contains("Launcher3")) {
                long nowA = System.nanoTime();
                if (nowA - gLauncherAlphaLogNs >= 2000000000L) {
                    gLauncherAlphaLogNs = nowA;
                    int a0 = 0, a255 = 0, aOther = 0, rgbNonZero = 0;
                    for (int pi = 0; pi < MIRROR_W * MIRROR_H; pi += 17) {
                        int px = gMirrorPixels[pi];
                        int al = px >>> 24;
                        if (al == 0) a0++; else if (al == 255) a255++; else aOther++;
                        if ((px & 0x00FFFFFF) != 0) rgbNonZero++;
                    }
                    System.out.println("SystemServerProbe: Launcher3 base alpha sample a0=" + a0 + " a255=" + a255 + " aOther=" + aOther + " rgbNonZero=" + rgbNonZero);
                    System.out.flush();
                }
            }
            drawn++;
            for (int wi = baseIdx + 1; wi < slot.wins.size(); wi++) {
                MirrorPcWindow win = slot.wins.get(wi);
                if (!win.ok || win.bmp == null) continue;
                mirrorBlendLayer(win.bmp, win.w, win.h, win.left, win.top);
                drawn++;
            }
        } else {
            java.util.Arrays.fill(gMirrorPixels, 0);
            for (MirrorPcWindow win : slot.wins) {
                if (!win.ok || win.bmp == null) continue;
                mirrorBlendLayer(win.bmp, win.w, win.h, win.left, win.top);
                drawn++;
            }
        }
        long t1 = System.nanoTime();
        boolean modeChanged = !gMirrorLastDesktopModeValid || desktopMode != gMirrorLastDesktopMode;
        gMirrorLastDesktopMode = desktopMode;
        gMirrorLastDesktopModeValid = true;
        gMirrorBuf.putInt(MIRROR_DESKTOP_OFF, desktopMode ? 1 : 0);
        long tileMask = (modeChanged || !gMirrorPrevValid) ? MIRROR_ALL_TILES_MASK : slot.dirtyTileMask;
        int changedTiles = 0;
        for (int tile = 0; tile < MIRROR_TILE_COUNT; tile++) {
            if ((tileMask & (1L << tile)) == 0) continue;
            int y = tile * MIRROR_TILE_H;
            int rows = Math.min(MIRROR_TILE_H, MIRROR_H - y);
            int start = y * MIRROR_W;
            int end = start + rows * MIRROR_W;
            boolean changed = !gMirrorPrevValid;
            if (!changed) {
                for (int pi = start; pi < end; pi++) {
                    if (gMirrorPixels[pi] != gMirrorPrevPixels[pi]) { changed = true; break; }
                }
            }
            if (!changed) continue;
            changedTiles++;
            int seqOff = MIRROR_TILESEQ_OFF + tile * 4;
            int seq = gMirrorBuf.getInt(seqOff);
            gMirrorBuf.putInt(seqOff, seq + 1);
            gMirrorTileWriter.position(MIRROR_TILEDATA_OFF + tile * MIRROR_STRIDE);
            gMirrorTileWriter.asIntBuffer().put(gMirrorPixels, start, rows * MIRROR_W);
            gMirrorBuf.putInt(seqOff, seq + 2);
            System.arraycopy(gMirrorPixels, start, gMirrorPrevPixels, start, rows * MIRROR_W);
        }
        gMirrorPrevValid = true;
        gMirrorFrameSeq++;
        gMirrorBuf.putInt(MIRROR_TILECOUNT_OFF, MIRROR_TILE_COUNT);
        gMirrorBuf.putInt(MIRROR_W_OFF, MIRROR_W);
        gMirrorBuf.putInt(MIRROR_H_OFF, MIRROR_H);
        gMirrorBuf.putInt(MIRROR_TILEH_OFF, MIRROR_TILE_H);
        gMirrorBuf.putInt(MIRROR_FRAMESEQ_OFF, gMirrorFrameSeq);
        gMirrorBuf.putLong(MIRROR_TIMESTAMP_OFF, System.currentTimeMillis());
        long t2 = System.nanoTime();
        gMirrorFrames++;
        gMirrorTotalRenderNs += (t1 - t0);
        gMirrorTotalWriteNs += (t2 - t1);
        if (gMirrorLogWindowStartNs == 0) gMirrorLogWindowStartNs = t2;
        gMirrorLogWindowFrames++;
        gMirrorLogLatencySumMs += Math.max(0L, (slot.doneNs - slot.startNs) / 1000000L);
        if (t2 - gMirrorLastLogNs >= 3000000000L) {
            long elapsedNs = Math.max(1L, t2 - gMirrorLogWindowStartNs);
            double fps = gMirrorLogWindowFrames * 1000000000.0 / elapsedNs;
            double latMs = gMirrorLogLatencySumMs / (double) Math.max(1L, gMirrorLogWindowFrames);
            System.out.println("SystemServerProbe: Mirror frame=" + gMirrorFrameSeq + " frames=" + gMirrorFrames
                + " fps=" + String.format(java.util.Locale.US, "%.1f", fps)
                + " slots=" + MIRROR_PC_SLOT_COUNT + " pc=" + slot.ok + "/" + slot.total
                + " desk=" + (desktopMode ? 1 : 0)
                + " winSig=" + gMirrorPcWindowSig
                + " tiles=" + changedTiles + "/" + MIRROR_TILE_COUNT
                + " renderMs=" + String.format(java.util.Locale.US, "%.1f", (t1 - t0) / 1e6)
                + " writeMs=" + String.format(java.util.Locale.US, "%.1f", (t2 - t1) / 1e6)
                + " avgRenderMs=" + String.format(java.util.Locale.US, "%.1f", gMirrorTotalRenderNs / (double) Math.max(1, gMirrorFrames) / 1e6)
                + " avgWriteMs=" + String.format(java.util.Locale.US, "%.1f", gMirrorTotalWriteNs / (double) Math.max(1, gMirrorFrames) / 1e6)
                + " avgLatencyMs=" + String.format(java.util.Locale.US, "%.1f", latMs)
                + " rssMb=" + probeRssMb());
            System.out.flush();
            gMirrorLastLogNs = t2;
            gMirrorLogWindowStartNs = t2;
            gMirrorLogWindowFrames = 0;
            gMirrorLogLatencySumMs = 0;
        }
    }

    static void mirrorPcWindowDone(MirrorPcSlot slot, long gen, MirrorPcWindow win, boolean success) {
        synchronized (gMirrorPcLock) {
            if (slot.gen != gen || slot.state != 1) return;
            if (success) { win.ok = true; slot.ok++; }
            slot.pending--;
            if (slot.pending <= 0) {
                slot.doneNs = System.nanoTime();
                if (slot.configGen == gMirrorPcConfigGen) {
                    slot.state = 2;
                    gMirrorPcReadyQueue.add(slot);
                    gMirrorPcLock.notifyAll();
                } else {
                    slot.wins.clear();
                    slot.state = 0;
                }
            }
        }
    }

    static android.graphics.Bitmap mirrorPcSlotBitmap(MirrorPcSlot slot, MirrorPcWindow win) {
        String key = win.title + "|" + win.w + "x" + win.h;
        android.graphics.Bitmap bmp = slot.bmps.get(key);
        if (bmp == null || bmp.isRecycled() || bmp.getWidth() != win.w || bmp.getHeight() != win.h) {
            bmp = android.graphics.Bitmap.createBitmap(win.w, win.h, android.graphics.Bitmap.Config.ARGB_8888);
            slot.bmps.put(key, bmp);
        }
        return bmp;
    }

    // GPU-direct mode: windows go straight to the host virtual display. Only track draw counts
    // (for the host perf overlay) and register draw listeners; no PixelCopy / compose.
    static long gGpuLastListenerNs, gGpuLastFpsNs, gGpuFpsVsync, gGpuVsyncLastNs, gGpuVsyncIntNs;
    static int gGpuFpsDraws0;
    static volatile boolean gGpuVsyncScheduled;
    static int gGpuDrawTotal() {
        int t = 0;
        synchronized (gMirrorDrawLock) { for (Integer g : gMirrorTitleDrawGen.values()) if (g != null) t += g; }
        return t;
    }
    static void gpuDirectVsync() {
        if (gGpuVsyncScheduled) return;
        gGpuVsyncScheduled = true;
        android.view.Choreographer.getInstance().postFrameCallback(new android.view.Choreographer.FrameCallback() {
            @Override public void doFrame(long frameTimeNanos) {
                gGpuVsyncScheduled = false;
                long now = System.nanoTime();
                gGpuFpsVsync++;
                if (gGpuVsyncLastNs != 0) gGpuVsyncIntNs += Math.min(now - gGpuVsyncLastNs, 250000000L);
                gGpuVsyncLastNs = now;
                if (now - gGpuLastFpsNs >= 1000000000L) {
                    long ms = gGpuFpsVsync == 0 ? 16 : gGpuVsyncIntNs / gGpuFpsVsync / 1000000L;
                    long fps = ms == 0 ? 0 : 1000L / ms;
                    int draws = gGpuDrawTotal();
                    int dfps = draws - gGpuFpsDraws0;
                    gGpuFpsDraws0 = draws;
                    try {
                        String data = System.getenv("ANDROID_DATA");
                        if (data == null || data.isEmpty()) data = "/data/user/0/dev.silver.shell/files";
                        java.nio.file.Files.write(new java.io.File(data, "root/sfs/guest-fps").toPath(), ("vsyncFps=" + fps + " ms=" + ms + " draws=" + dfps + " drawsTotal=" + draws + " t=" + android.os.SystemClock.uptimeMillis() + "\n").getBytes());
                    } catch (Throwable ig) {}
                    gGpuFpsVsync = 0; gGpuVsyncIntNs = 0;
                    gGpuLastFpsNs = now;
                }
                gpuDirectVsync();
            }
        });
    }
    static volatile boolean gGpuFpsInit = false;
    static void gpuDirectTick() {
        long now = System.nanoTime();
        if (now - gGpuLastListenerNs < 1000000000L) return;
        gGpuLastListenerNs = now;
        int draws = gGpuDrawTotal();
        if (!gGpuFpsInit) { gGpuFpsInit = true; gGpuFpsDraws0 = draws; }
        int dfps = draws - gGpuFpsDraws0;
        gGpuFpsDraws0 = draws;
        try {
            String data = System.getenv("ANDROID_DATA");
            if (data == null || data.isEmpty()) data = "/data/user/0/dev.silver.shell/files";
            java.nio.file.Files.write(new java.io.File(data, "root/sfs/guest-fps").toPath(),
                ("vsyncFps=60 ms=16 draws=" + dfps + " drawsTotal=" + draws + " t=" + android.os.SystemClock.uptimeMillis() + "\n").getBytes());
        } catch (Throwable ig) {}
        // Draw listeners must be attached on the main thread; one posted scan per second is enough.
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            try {
                Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
                java.lang.reflect.Field sf = wmg.getDeclaredField("sDefaultWindowManager");
                sf.setAccessible(true);
                Object inst = sf.get(null);
                java.lang.reflect.Field vf = wmg.getDeclaredField("mViews");
                vf.setAccessible(true);
                java.lang.reflect.Field rf = wmg.getDeclaredField("mRoots");
                rf.setAccessible(true);
                java.util.List views = inst == null ? null : (java.util.List) vf.get(inst);
                java.util.List roots = inst == null ? null : (java.util.List) rf.get(inst);
                if (views != null && roots != null) {
                    for (int i = 0; i < views.size() && i < roots.size(); i++) {
                        try {
                            Object vr = roots.get(i);
                            java.lang.reflect.Field af = findFieldRecursive(vr, "mWindowAttributes");
                            android.view.WindowManager.LayoutParams lp = (android.view.WindowManager.LayoutParams) af.get(vr);
                            android.view.View v = (android.view.View) views.get(i);
                            if (v.getVisibility() == android.view.View.VISIBLE && v.isAttachedToWindow()) mirrorEnsureDrawListener(String.valueOf(lp.getTitle()), v);
                        } catch (Throwable ig) {}
                    }
                }
            } catch (Throwable t) { System.out.println("SystemServerProbe: GPU-direct listeners FAIL " + t); }
        });
    }
    static void mirrorPcTick() {
        if (!initMirrorBuffer()) return;
        // GPU-direct: guest layers are shown on a host virtual display, no CPU mirror needed.
        if (gGpuDirect && !gMirrorForced) { gpuDirectTick(); return; }
        mirrorPcStartWorker();
        long now = System.nanoTime();
        if (gMirrorBenchFile == null) {
            String data = System.getenv("ANDROID_DATA");
            if (data == null || data.isEmpty()) data = "/data/user/0/dev.silver.shell/files";
            gMirrorBenchFile = new java.io.File(data, "root/sfs/mirror-bench");
        }
        if (now - gMirrorBenchCheckNs >= 250000000L) {
            gMirrorBenchCheckNs = now;
            boolean active = gMirrorBenchFile.exists();
            if (active != gMirrorBenchActive) {
                gMirrorBenchActive = active;
                System.out.println("SystemServerProbe: Mirror bench " + (active ? "ON" : "OFF"));
                System.out.flush();
            }
        }
        if (gMirrorBenchActive) {
            if (gMirrorBenchView != null) gMirrorBenchView.invalidate();
            gMirrorDirty = true;
        }
        boolean needCapture = gMirrorDirty || now - gMirrorLastCaptureNs >= 500000000L;
        MirrorPcSlot free = null;
        for (int si = 0; si < MIRROR_PC_SLOT_COUNT; si++) {
            if (gMirrorPcSlots[si] == null) {
                MirrorPcSlot ns = new MirrorPcSlot();
                ns.id = si;
                gMirrorPcSlots[si] = ns;
            }
            if (gMirrorPcSlots[si].state == 0) { free = gMirrorPcSlots[si]; break; }
        }
        if (!needCapture || free == null) return;
        boolean staleDue = now - gMirrorLastCaptureNs >= 480000000L;
        gMirrorDirty = false;
        gMirrorLastCaptureNs = now;
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            java.lang.reflect.Field sf = wmg.getDeclaredField("sDefaultWindowManager");
            sf.setAccessible(true);
            Object inst = sf.get(null);
            java.lang.reflect.Field vf = wmg.getDeclaredField("mViews");
            vf.setAccessible(true);
            java.lang.reflect.Field rf = wmg.getDeclaredField("mRoots");
            rf.setAccessible(true);
            java.util.List views = inst == null ? null : (java.util.List) vf.get(inst);
            java.util.List roots = inst == null ? null : (java.util.List) rf.get(inst);
            java.util.List<MirrorPcWindow> wins = new java.util.ArrayList<>();
            StringBuilder sig = new StringBuilder();
            if (views != null) {
                for (int i = 0; i < views.size(); i++) {
                    String title = "";
                    android.view.Surface surface = null;
                    try {
                        if (roots != null && i < roots.size()) {
                            Object vr = roots.get(i);
                            java.lang.reflect.Field af = findFieldRecursive(vr, "mWindowAttributes");
                            android.view.WindowManager.LayoutParams lp = (android.view.WindowManager.LayoutParams) af.get(vr);
                            title = String.valueOf(lp.getTitle());
                            java.lang.reflect.Field sfF = findFieldRecursive(vr, "mSurface");
                            surface = sfF == null ? null : (android.view.Surface) sfF.get(vr);
                        }
                    } catch (Throwable ig) {}
                    android.view.View v = (android.view.View) views.get(i);
                    int w = v.getWidth(), h = v.getHeight();
                    if (w <= 0 || h <= 0 || v.getVisibility() != android.view.View.VISIBLE || !v.isAttachedToWindow()) continue;
                    if (!mirrorWindowVisible(title)) continue;
                    if (surface == null || !surface.isValid()) continue;
                    MirrorPcWindow win = new MirrorPcWindow();
                    win.title = title; win.view = v; win.surface = surface; win.w = w; win.h = h;
                    if (title.equals("StatusBar")) gMirrorBenchView = v;
                    if (title.contains("ScreenDecorOverlayBottom")) win.top = MIRROR_H - h;
                    else win.top = 0;
                    win.left = 0;
                    wins.add(win);
                }
            }
            wins.sort((a, b) -> Integer.compare(mirrorZ(a.title), mirrorZ(b.title)));
            for (MirrorPcWindow win : wins) {
                mirrorPcSlotBitmap(free, win);
                mirrorEnsureDrawListener(win.title, win.view);
                sig.append(win.title).append(':').append(win.w).append('x').append(win.h).append(',');
            }
            String newSig = sig.toString();
            boolean configChanged = false;
            if (!newSig.equals(gMirrorPcWindowSig)) {
                if (gMirrorPcWindowSig.length() > 0) {
                    System.out.println("SystemServerProbe: Mirror PC windows changed [" + gMirrorPcWindowSig + "] -> [" + newSig + "]");
                    System.out.flush();
                }
                gMirrorPcWindowSig = newSig;
                configChanged = true;
                gMirrorPcConfigGen++;
            }
            long dirtyMask = 0L;
            boolean staleRefresh = staleDue;
            boolean allDirty = configChanged || staleRefresh;
            synchronized (gMirrorDrawLock) {
                for (MirrorPcWindow win : wins) {
                    Integer curObj = gMirrorTitleDrawGen.get(win.title);
                    int cur = curObj == null ? 0 : curObj;
                    Integer lastObj = gMirrorLastCapturedDrawGen.get(win.title);
                    int last = lastObj == null ? -1 : lastObj;
                    win.dirty = cur != last;
                    gMirrorLastCapturedDrawGen.put(win.title, cur);
                }
            }
            for (MirrorPcWindow win : wins) {
                if (!allDirty && !win.dirty) continue;
                int y0 = Math.max(0, win.top);
                int y1 = Math.min(MIRROR_H, win.top + win.h);
                if (y1 <= y0) continue;
                int t0 = y0 / MIRROR_TILE_H;
                int t1 = Math.min(MIRROR_TILE_COUNT - 1, (y1 - 1) / MIRROR_TILE_H);
                for (int ti = t0; ti <= t1; ti++) dirtyMask |= (1L << ti);
            }
            free.dirtyTileMask = dirtyMask;
            if (wins.isEmpty()) {
                // No visible windows: compose a black frame directly into the freed slot.
                free.wins.clear();
                free.gen = ++gMirrorPcGenNext;
                free.configGen = gMirrorPcConfigGen;
                free.startNs = now;
                free.doneNs = now;
                free.pending = 0; free.ok = 0; free.total = 0;
                synchronized (gMirrorPcLock) {
                    free.state = 2;
                    gMirrorPcReadyQueue.add(free);
                    gMirrorPcLock.notifyAll();
                }
                return;
            }
            free.gen = ++gMirrorPcGenNext;
            free.configGen = gMirrorPcConfigGen;
            free.startNs = System.nanoTime();
            free.doneNs = 0;
            free.ok = 0;
            free.total = wins.size();
            free.wins = wins;
            free.pending = wins.size();
            free.state = 1;
            final long gen = free.gen;
            final MirrorPcSlot slot = free;
            final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
            for (final MirrorPcWindow win : wins) {
                win.ok = false;
                win.bmp = mirrorPcSlotBitmap(slot, win);
                try {
                    android.view.PixelCopy.request(win.surface, win.bmp, new android.view.PixelCopy.OnPixelCopyFinishedListener() {
                        @Override public void onPixelCopyFinished(int resultCode) {
                            mirrorPcWindowDone(slot, gen, win, resultCode == android.view.PixelCopy.SUCCESS);
                        }
                    }, main);
                } catch (Throwable pt) {
                    if (!gMirrorDrawFailLogged.containsKey("pixelcopy:" + win.title)) {
                        gMirrorDrawFailLogged.put("pixelcopy:" + win.title, true);
                        System.out.println("SystemServerProbe: Mirror PC request FAIL title=" + win.title + " :: " + pt);
                    }
                    mirrorPcWindowDone(slot, gen, win, false);
                }
            }
        } catch (Throwable t) {
            free.state = 0;
            free.wins.clear();
            if (!gMirrorFailedLogged) { gMirrorFailedLogged = true; System.out.println("SystemServerProbe: Mirror PC tick FAIL " + t); t.printStackTrace(System.out); System.out.flush(); }
        }
    }

    static boolean gShadeExpandTried;
    static Object shadeFindFieldType(Object obj, String typeSubstr, int depth) {
        if (obj == null || depth > 3) return null;
        for (Class<?> cc = obj.getClass(); cc != null && cc != Object.class; cc = cc.getSuperclass()) {
            for (java.lang.reflect.Field f : cc.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                String tn = f.getType().getName();
                if (!tn.contains(typeSubstr)) continue;
                try { f.setAccessible(true); return f.get(obj); } catch (Throwable ig) {}
            }
        }
        return null;
    }
    static Object shadeFindField(Object obj, String nameSubstr) {
        if (obj == null) return null;
        for (Class<?> cc = obj.getClass(); cc != null && cc != Object.class; cc = cc.getSuperclass()) {
            for (java.lang.reflect.Field f : cc.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                if (!f.getName().contains(nameSubstr)) continue;
                try { f.setAccessible(true); return f.get(obj); } catch (Throwable ig) {}
            }
        }
        return null;
    }
    static String shadeObjName(Object o) { return o == null ? "null" : o.getClass().getName(); }
    static Object getShadePanel() {
        if (gShadeController != null) {
            try { return gShadeController.getClass().getMethod("getNpvc").invoke(gShadeController); } catch (Throwable ig) {}
            Object lazy = shadeFindField(gShadeController, "mNpvc");
            if (lazy != null) { try { return lazy.getClass().getMethod("get").invoke(lazy); } catch (Throwable ig) {} }
        }
        Object p = shadeFindFieldType(gShadeController, "NotificationPanelViewController", 1);
        if (p == null) p = shadeFindFieldType(gCentralSurfaces, "NotificationPanelViewController", 2);
        return p;
    }
    static Object getShadeWindowCtrl() {
        Object w = shadeFindFieldType(gShadeController, "NotificationShadeWindowController", 2);
        if (w == null) w = shadeFindFieldType(gCentralSurfaces, "NotificationShadeWindowController", 2);
        return w;
    }
    static Object getShadeWindowViewController() {
        Object lazy = shadeFindField(gShadeController, "mNotifShadeWindowViewController");
        if (lazy == null) lazy = shadeFindField(gCentralSurfaces, "mNotificationShadeWindowViewControllerLazy");
        if (lazy == null) return null;
        try { if (lazy.getClass().getName().startsWith("dagger.")) return lazy.getClass().getMethod("get").invoke(lazy); } catch (Throwable t) {}
        return lazy;
    }
    static Object getShadePanelController() {
        Object wvc = getShadeWindowViewController();
        if (wvc == null) return null;
        Object p = shadeFindFieldType(wvc, "NotificationPanelViewController", 1);
        if (p != null) return p;
        for (Class<?> cc = wvc.getClass(); cc != null && cc != Object.class; cc = cc.getSuperclass()) {
            for (java.lang.reflect.Field f : cc.getDeclaredFields()) {
                if (!java.lang.reflect.Modifier.isStatic(f.getModifiers()) && f.getType().getName().contains("PanelViewController")) {
                    try { f.setAccessible(true); return f.get(wvc); } catch (Throwable ig) {}
                }
            }
        }
        return null;
    }
    static String describeView(android.view.View v) {
        if (v == null) return "null";
        return v.getClass().getSimpleName() + "{vis=" + v.getVisibility() + ",a=" + v.getAlpha() + "," + v.getWidth() + "x" + v.getHeight() + ",y=" + v.getY() + ",ty=" + v.getTranslationY() + "}";
    }
    static void logShadeState(String tag) {
        try {
            Object state = null;
            if (gStateController != null) {
                try { state = gStateController.getClass().getMethod("getState").invoke(gStateController); } catch (Throwable t) { state = "ERR:" + t; }
            }
            String constants = "";
            try {
                ClassLoader scl = gStateController != null ? gStateController.getClass().getClassLoader() : SystemServerProbe.class.getClassLoader();
                Class<?> sbCls = Class.forName("com.android.systemui.statusbar.StatusBarState", false, scl);
                StringBuilder cs = new StringBuilder();
                for (java.lang.reflect.Field f : sbCls.getFields()) {
                    if (f.getType() == int.class) { try { cs.append(f.getName()).append("=").append(f.getInt(null)).append(" "); } catch (Throwable ig) {} }
                }
                constants = cs.toString();
            } catch (Throwable t) { constants = "ERR:" + t; }
            Object panelCtrl = getShadePanel();
            Object expFrac = null;
            if (panelCtrl != null) {
                try { expFrac = panelCtrl.getClass().getMethod("getExpandedFraction").invoke(panelCtrl); } catch (Throwable t) {
                    Object f = shadeFindField(panelCtrl, "ExpandedFraction");
                    expFrac = f instanceof Float ? f : "noMethod/" + panelCtrl.getClass().getSimpleName();
                }
            }
            String scFlags = "";
            if (gShadeController != null) {
                scFlags = " expandedVisible=" + shadeFindField(gShadeController, "mExpandedVisible") + " lockscreenOrShadeVisible=" + shadeFindField(gShadeController, "mLockscreenOrShadeVisible");
            }
            String wcFlags = "";
            Object winCtrl = getShadeWindowCtrl();
            if (winCtrl != null) {
                for (Class<?> cc = winCtrl.getClass(); cc != null && cc != Object.class; cc = cc.getSuperclass()) {
                    for (java.lang.reflect.Field f : cc.getDeclaredFields()) {
                        if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                        String nl = f.getName().toLowerCase();
                        if (nl.contains("visible") || nl.contains("showing") || nl.contains("panel") || nl.contains("force") || nl.contains("attach")) {
                            try { f.setAccessible(true); Object v = f.get(winCtrl); wcFlags += " " + f.getName() + "=" + v; } catch (Throwable ig) {}
                        }
                    }
                }
            }
            android.view.View shadeRoot = findRootViewByTitle("NotificationShade");
            android.view.View panelView = shadeRoot == null ? null : mirrorFindClass(shadeRoot, "com.android.systemui.shade.NotificationPanelView", 0);
            android.view.View qsCompose = panelView == null ? null : mirrorFindClass(panelView, "androidx.compose.ui.platform.ComposeView", 0);
            android.view.View qsAndroid = panelView == null ? null : mirrorFindClass(panelView, "androidx.compose.ui.platform.AndroidComposeView", 0);
            String peiInfo = "";
            try {
                Object wvc2 = getShadeWindowViewController();
                Object pei = wvc2 == null ? null : shadeFindField(wvc2, "mPanelExpansionInteractor");
                if (pei != null) {
                    for (java.lang.reflect.Method m : pei.getClass().getMethods()) {
                        String mn = m.getName().toLowerCase();
                        if (m.getParameterCount() == 0 && m.getReturnType() != void.class && (mn.contains("expand") || mn.contains("fraction") || mn.contains("visible"))) {
                            try { peiInfo += " " + m.getName() + "=" + m.invoke(pei); } catch (Throwable ig) {}
                        }
                    }
                }
            } catch (Throwable t) { peiInfo = " ERR:" + t; }
            System.out.println("SystemServerProbe: ShadeState[" + tag + "] state=" + state + " constants[" + constants.trim() + "] expPanel=" + expFrac + " panelCtrl=" + shadeObjName(panelCtrl) + " shadeCtrl=" + shadeObjName(gShadeController) + " scFlags[" + scFlags.trim() + "] winCtrl=" + shadeObjName(winCtrl) + " wcFlags[" + wcFlags.trim() + "] pei[" + peiInfo.trim() + "]");
            System.out.println("SystemServerProbe: ShadeViews[" + tag + "] rootView=" + describeView(shadeRoot) + " panelView=" + describeView(panelView) + " qsCompose=" + describeView(qsCompose) + " qsAndroid=" + describeView(qsAndroid));
        } catch (Throwable t) { System.out.println("SystemServerProbe: ShadeState[" + tag + "] FAIL " + t); t.printStackTrace(System.out); }
        System.out.flush();
    }
    static void tryExpandShadeMain() {
        if (gShadeExpandTried) return;
        gShadeExpandTried = true;
        try {
            IBinder sb = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "statusbar");
            if (sb == null) { System.out.println("SystemServerProbe: Shade no statusbar service"); return; }
            Class<?> iface = Class.forName("com.android.internal.statusbar.IStatusBarService");
            Object svc = Class.forName("com.android.internal.statusbar.IStatusBarService$Stub").getMethod("asInterface", IBinder.class).invoke(null, sb);
            try { Object r = iface.getMethod("expandNotificationsPanel").invoke(svc); System.out.println("SystemServerProbe: Shade expandNotificationsPanel on main -> " + r); }
            catch (Throwable t) { Throwable c = t.getCause() != null ? t.getCause() : t; System.out.println("SystemServerProbe: Shade expand ERR " + c); }
        } catch (Throwable t) { System.out.println("SystemServerProbe: Shade expand FAIL " + t); }
        System.out.flush();
    }
    static void logShadeMethodProbe() {
        try {
            Object panel = getShadePanel();
            if (panel != null) {
                System.out.println("SystemServerProbe: Shade panel " + panel.getClass().getName());
                int n = 0;
                for (java.lang.reflect.Method m : panel.getClass().getDeclaredMethods()) {
                    if (m.getParameterCount() <= 1 && (m.getName().toLowerCase().contains("expand") || m.getName().toLowerCase().contains("fraction") || m.getName().toLowerCase().contains("touch"))) {
                        System.out.println("SystemServerProbe: Shade panelMethod " + m.getName() + "(" + m.getParameterCount() + ") " + java.util.Arrays.toString(m.getParameterTypes()));
                        if (++n > 20) break;
                    }
                }
            }
            Object sc = gShadeController;
            if (sc != null) {
                System.out.println("SystemServerProbe: Shade ctrl fields:");
                for (Class<?> cc = sc.getClass(); cc != null && cc != Object.class; cc = cc.getSuperclass()) for (java.lang.reflect.Field f : cc.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    String nl = f.getName().toLowerCase();
                    if (nl.contains("panel") || nl.contains("window") || nl.contains("visible") || nl.contains("show") || nl.contains("expanded") || nl.contains("keyguard")) System.out.println("SystemServerProbe:   sc." + f.getName() + " : " + f.getType().getName());
                }
            }
            Object central = gCentralSurfaces;
            if (central != null) {
                System.out.println("SystemServerProbe: Shade central fields:");
                for (Class<?> cc = central.getClass(); cc != null && cc != Object.class; cc = cc.getSuperclass()) for (java.lang.reflect.Field f : cc.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    String nl = f.getName().toLowerCase();
                    if (nl.contains("panel") || nl.contains("window") || nl.contains("visible") || nl.contains("show") || nl.contains("expanded") || nl.contains("keyguard")) System.out.println("SystemServerProbe:   central." + f.getName() + " : " + f.getType().getName());
                }
            }
            Object wvc = getShadeWindowViewController();
            if (wvc != null) {
                System.out.println("SystemServerProbe: Shade wvc=" + wvc.getClass().getName());
                for (Class<?> cc = wvc.getClass(); cc != null && cc != Object.class; cc = cc.getSuperclass()) for (java.lang.reflect.Field f : cc.getDeclaredFields()) {
                    if (!java.lang.reflect.Modifier.isStatic(f.getModifiers()) && (f.getName().toLowerCase().contains("panel") || f.getName().toLowerCase().contains("touch") || f.getName().toLowerCase().contains("root"))) System.out.println("SystemServerProbe:   wvc." + f.getName() + " : " + f.getType().getName());
                }
            }
            Object wc = getShadeWindowCtrl();
            if (wc != null) {
                System.out.println("SystemServerProbe: Shade winCtrl methods:");
                int k = 0;
                for (java.lang.reflect.Method m : wc.getClass().getMethods()) {
                    String n = m.getName().toLowerCase();
                    if (m.getParameterCount() <= 1 && (n.contains("show") || n.contains("visib") || n.contains("force") || n.contains("panel") || n.contains("attach"))) { System.out.println("SystemServerProbe:   wc." + m.getName() + "(" + m.getParameterCount() + ") " + java.util.Arrays.toString(m.getParameterTypes())); if (++k > 25) break; }
                }
            }
        } catch (Throwable t) { System.out.println("SystemServerProbe: Shade probe FAIL " + t); }
        System.out.flush();
    }
    static void dispatchSwipe(final android.view.View root, final boolean hold, final long upDelayMs) {
        try {
            final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            final long downTime = android.os.SystemClock.uptimeMillis();
            final float x = 620f;
            final float yStart = 2600f, yEnd = 150f;
            final int steps = 12;
            final int dur = 240;
            for (int i = 0; i <= steps; i++) {
                final int idx = i;
                h.postDelayed(new Runnable() {
                    @Override public void run() {
                        try {
                            float y = yStart + (yEnd - yStart) * idx / (float) steps;
                            long t = android.os.SystemClock.uptimeMillis();
                            int action = idx == 0 ? android.view.MotionEvent.ACTION_DOWN : android.view.MotionEvent.ACTION_MOVE;
                            android.view.MotionEvent ev = android.view.MotionEvent.obtain(downTime, t, action, x, y, 0);
                            ev.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
                            boolean handled = root.dispatchTouchEvent(ev);
                            if (idx == 0 || idx == steps || idx % 4 == 0) System.out.println("SystemServerProbe: Swipe idx=" + idx + " action=" + action + " y=" + (int) y + " handled=" + handled + " root=" + root.getClass().getSimpleName());
                            ev.recycle();
                        } catch (Throwable t) { System.out.println("SystemServerProbe: Swipe step FAIL " + t); }
                    }
                }, i * (dur / steps));
            }
            Runnable up = new Runnable() {
                @Override public void run() {
                    try {
                        android.view.MotionEvent ev = android.view.MotionEvent.obtain(downTime, android.os.SystemClock.uptimeMillis(), android.view.MotionEvent.ACTION_UP, x, yEnd, 0);
                        ev.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
                        boolean handled = root.dispatchTouchEvent(ev);
                        System.out.println("SystemServerProbe: Swipe UP y=" + (int) yEnd + " handled=" + handled);
                        ev.recycle();
                    } catch (Throwable t) { System.out.println("SystemServerProbe: Swipe UP FAIL " + t); }
                }
            };
            if (hold) h.postDelayed(up, upDelayMs);
            else up.run();
        } catch (Throwable t) { System.out.println("SystemServerProbe: Swipe FAIL " + t); }
        System.out.flush();
    }
    static android.view.View findRootViewByTitle(String needle) {
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            java.lang.reflect.Field sf = wmg.getDeclaredField("sDefaultWindowManager"); sf.setAccessible(true);
            Object inst = sf.get(null);
            java.lang.reflect.Field vf = wmg.getDeclaredField("mViews"); vf.setAccessible(true);
            java.lang.reflect.Field rf = wmg.getDeclaredField("mRoots"); rf.setAccessible(true);
            java.util.List views = (java.util.List) vf.get(inst);
            java.util.List roots = (java.util.List) rf.get(inst);
            for (int i = 0; i < views.size(); i++) {
                try {
                    java.lang.reflect.Field af = findFieldRecursive(roots.get(i), "mWindowAttributes");
                    String title = String.valueOf(((android.view.WindowManager.LayoutParams) af.get(roots.get(i))).getTitle());
                    if (title.contains(needle)) return (android.view.View) views.get(i);
                } catch (Throwable ig) {}
            }
        } catch (Throwable ig) {}
        return null;
    }
    static void tryDirectExpandMain() {
        startShadeFastWatch();
        try {
            System.out.println("SystemServerProbe: DirectExpand shadeCtrl=" + shadeObjName(gShadeController));
            if (gShadeController != null) {
                java.lang.reflect.Method expand = null;
                String expandName = null;
                for (String name : new String[]{"animateExpandQs", "animateExpandShade"}) {
                    try { expand = gShadeController.getClass().getMethod(name); expandName = name; break; }
                    catch (NoSuchMethodException ignored) {}
                }
                if (expand != null) {
                    expand.setAccessible(true);
                    System.out.println("SystemServerProbe: DirectExpand " + expandName + " -> " + expand.invoke(gShadeController));
                } else {
                    java.lang.reflect.Method instant = gShadeController.getClass().getMethod("instantExpandShade");
                    instant.setAccessible(true);
                    System.out.println("SystemServerProbe: DirectExpand legacy instantExpandShade -> " + instant.invoke(gShadeController));
                    try {
                        java.lang.reflect.Method toQs = gShadeController.getClass().getMethod("expandToQs");
                        toQs.setAccessible(true);
                        System.out.println("SystemServerProbe: DirectExpand legacy expandToQs -> " + toQs.invoke(gShadeController));
                    } catch (Throwable t2) { System.out.println("SystemServerProbe: DirectExpand expandToQs ERR " + t2); }
                }
            }
        } catch (Throwable t) { System.out.println("SystemServerProbe: DirectExpand FAIL " + t); t.printStackTrace(System.out); }
        System.out.flush();
    }
    static boolean isShadeExpanded() {
        try {
            Object panel = getShadePanel();
            if (panel != null) {
                try {
                    Object v = panel.getClass().getMethod("getExpandedFraction").invoke(panel);
                    if (v instanceof Float) return ((Float) v) > 0.5f;
                } catch (Throwable ig) {}
            }
            if (gShadeController != null) {
                Object v = shadeFindField(gShadeController, "mExpandedVisible");
                if (v instanceof Boolean) return (Boolean) v;
            }
        } catch (Throwable t) { }
        return false;
    }
    static void tryDirectCollapseMain() {
        try {
            if (gShadeController == null) return;
            String[] names = new String[]{"animateCollapseShade", "animateCollapsePanels", "animateCollapseQs", "collapseShade"};
            for (String name : names) {
                for (java.lang.reflect.Method m : gShadeController.getClass().getMethods()) {
                    if (!m.getName().equals(name)) continue;
                    try {
                        m.setAccessible(true);
                        Object[] args = new Object[m.getParameterCount()];
                        Class<?>[] pt = m.getParameterTypes();
                        for (int i = 0; i < args.length; i++) {
                            if (pt[i] == int.class) args[i] = 0;
                            else if (pt[i] == float.class) args[i] = 0f;
                            else if (pt[i] == boolean.class) args[i] = false;
                            else args[i] = null;
                        }
                        Object r = m.invoke(gShadeController, args);
                        System.out.println("SystemServerProbe: DirectCollapse " + name + "/" + args.length + " -> " + r);
                        System.out.flush();
                        scheduleShadeCloseWatch();
                        return;
                    } catch (Throwable t) {
                        System.out.println("SystemServerProbe: DirectCollapse " + name + " ERR " + t);
                    }
                }
            }
            System.out.println("SystemServerProbe: DirectCollapse no method found");
            System.out.flush();
            scheduleShadeCloseWatch();
        } catch (Throwable t) { System.out.println("SystemServerProbe: DirectCollapse FAIL " + t); }
    }
    static void prepareShadeForSwipe() {
        System.out.println("SystemServerProbe: desktop-first boot: shade left collapsed (swipe down to open)");
        System.out.flush();
    }
    static int mirrorForceVisible(android.view.View v, int depth) {
        if (v == null || depth > 16) return 0;
        int n = 0;
        String cn = v.getClass().getName();
        if (cn.contains("KeyguardRootView") || cn.contains("KeyguardBottomAreaView") || cn.contains("KeyguardStatusBarView") || cn.contains("KeyguardIndication")) return 0;
        try {
            if (v.getVisibility() != android.view.View.VISIBLE) { v.setVisibility(android.view.View.VISIBLE); n++; }
            if (v.getAlpha() < 1f) { v.setAlpha(1f); n++; }
        } catch (Throwable ig) {}
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) n += mirrorForceVisible(vg.getChildAt(i), depth + 1);
        }
        return n;
    }
    static void probeStatusBarService() {
        try {
            Object sb = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "statusbar");
            System.out.println("SystemServerProbe: SBService obj=" + sb + " cls=" + (sb == null ? null : sb.getClass().getName()));
            if (sb != null) {
                for (Class<?> cc = sb.getClass(); cc != null && cc != Object.class; cc = cc.getSuperclass()) {
                    for (java.lang.reflect.Field f : cc.getDeclaredFields()) {
                        if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                        String n = f.getName();
                        if (!(n.toLowerCase().contains("bar") || n.toLowerCase().contains("listener") || n.toLowerCase().contains("service") || n.toLowerCase().contains("context"))) continue;
                        try { f.setAccessible(true); Object v = f.get(sb); System.out.println("SystemServerProbe: SBService." + n + "=" + v + " cls=" + (v == null ? null : v.getClass().getName())); } catch (Throwable tt) { System.out.println("SystemServerProbe: SBService." + n + " ERR " + tt); }
                    }
                }
            }
        } catch (Throwable t) { System.out.println("SystemServerProbe: SBService FAIL " + t); }
        System.out.flush();
    }
    static int mirrorForceStatusBar(android.view.View v, int depth) {
        if (v == null || depth > 16) return 0;
        String cn = v.getClass().getName();
        if (cn.contains("OngoingCall") || cn.contains("CallChip") || cn.contains("CallStatusBar")
                || cn.contains("ChipBackgroundContainer") || cn.contains("ChipChronometer")
                || cn.contains("ChipTextView") || cn.contains("ChipDateTimeView")
                || cn.contains("SecondaryOngoingActivityChip")) {
            try {
                if (v.getVisibility() != android.view.View.GONE) { v.setVisibility(android.view.View.GONE); return 1; }
            } catch (Throwable ig) {}
            return 0;
        }
        if (cn.equals("com.android.systemui.statusbar.policy.Clock")) {
            try {
                android.view.ViewParent vp = v.getParent();
                int pw = vp instanceof android.view.View ? ((android.view.View) vp).getWidth() : 0;
                int[] loc = new int[2];
                v.getLocationOnScreen(loc);
                if (pw > 800 || loc[0] > 300) {
                    if (v.getVisibility() != android.view.View.GONE) { v.setVisibility(android.view.View.GONE); return 1; }
                    return 0;
                }
            } catch (Throwable ig) {}
        }
        if (cn.contains("HeadsUp") || cn.contains("Chip") || cn.contains("Button") || cn.contains("TapAgain") || cn.contains("PrivacyChip") || cn.contains("Keyguard")) return 0;
        int n = 0;
        if (v instanceof android.view.ViewGroup) {
            try {
                if (v.getVisibility() != android.view.View.VISIBLE) { v.setVisibility(android.view.View.VISIBLE); n++; }
                if (v.getAlpha() < 1f) { v.setAlpha(1f); n++; }
            } catch (Throwable ig) {}
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) n += mirrorForceStatusBar(vg.getChildAt(i), depth + 1);
        } else {
            boolean leaf = cn.equals("com.android.systemui.statusbar.policy.Clock") || cn.contains("StatusBarIconView") || cn.contains("SingleBindableStatusBar") || cn.contains("NotificationIconContainer") || cn.contains("StatusIconContainer") || cn.contains("BatteryMeterView") || cn.contains("LogoImageView");
            if (leaf) {
                try {
                    if (v.getVisibility() != android.view.View.VISIBLE) { v.setVisibility(android.view.View.VISIBLE); n++; }
                    if (v.getAlpha() < 1f) { v.setAlpha(1f); n++; }
                } catch (Throwable ig) {}
            }
        }
        return n;
    }
    static void forceShadeVisible() {
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            java.lang.reflect.Field sf = wmg.getDeclaredField("sDefaultWindowManager"); sf.setAccessible(true);
            Object inst = sf.get(null);
            java.lang.reflect.Field vf = wmg.getDeclaredField("mViews"); vf.setAccessible(true);
            java.lang.reflect.Field rf = wmg.getDeclaredField("mRoots"); rf.setAccessible(true);
            java.util.List views = (java.util.List) vf.get(inst);
            java.util.List roots = (java.util.List) rf.get(inst);
            for (int i = 0; i < views.size(); i++) {
                String title = "";
                try { java.lang.reflect.Field af = findFieldRecursive(roots.get(i), "mWindowAttributes"); title = String.valueOf(((android.view.WindowManager.LayoutParams) af.get(roots.get(i))).getTitle()); } catch (Throwable ig) {}
                android.view.View v = (android.view.View) views.get(i);
                System.out.println("SystemServerProbe: ForceShade [" + i + "] " + title + " vis=" + v.getVisibility() + " a=" + v.getAlpha());
                try {
                    mirrorEnsureDrawListener(title, v);
                } catch (Throwable ig) {}
                if (title.contains("StatusBar")) {
                    android.view.View psb = mirrorFindClass(v, "com.android.systemui.statusbar.phone.PhoneStatusBarView", 0);
                    if (psb != null) {
                        int forcedS = mirrorForceStatusBar(psb, 0);
                        System.out.println("SystemServerProbe: ForceShade statusbar forced=" + forcedS);
                        if (!gStatusBarTreeDumped) {
                            gStatusBarTreeDumped = true;
                            StringBuilder vt = new StringBuilder();
                            mirrorDumpViewTree(vt, psb, 0);
                            System.out.println("SystemServerProbe: StatusBarTree\n" + vt);
                            System.out.flush();
                        }
                        psb.requestLayout(); psb.invalidate();
                    }
                }
            }
            prepareShadeForSwipe();
        } catch (Throwable t) { System.out.println("SystemServerProbe: ForceShade FAIL " + t); t.printStackTrace(System.out); }
        System.out.flush();
    }
    static Object gDemoModeController;
    static Object getDemoModeController() {
        if (gDemoModeController != null) return gDemoModeController;
        try {
            if (gSuiApp == null) return null;
            Object comp = null;
            try { comp = gSuiApp.getClass().getField("mSysUIComponent").get(gSuiApp); } catch (Throwable t) {}
            if (comp == null) return null;
            Object obj = comp;
            for (Class<?> cc = obj.getClass(); cc != null && cc != Object.class; cc = cc.getSuperclass()) {
                for (java.lang.reflect.Field f : cc.getDeclaredFields()) {
                    if (f.getName().contains("provideDemoModeController")) {
                        f.setAccessible(true);
                        Object prov = f.get(obj);
                        if (prov != null) {
                            try { Object dc = prov.getClass().getMethod("get").invoke(prov); if (dc != null) { gDemoModeController = dc; return dc; } } catch (Throwable ig) {}
                        }
                    }
                }
            }
            for (java.lang.reflect.Method m : obj.getClass().getMethods()) {
                if (m.getParameterCount() == 0 && m.getName().toLowerCase().contains("demomode")) {
                    try { Object dc = m.invoke(obj); if (dc != null) { gDemoModeController = dc; return dc; } } catch (Throwable ig) {}
                }
            }
        } catch (Throwable t) { System.out.println("SystemServerProbe: HostStatus demo controller FAIL " + t); }
        return null;
    }
    static void dispatchDemoCommand(Object dc, String cmd, String[][] extras) throws Exception {
        android.os.Bundle b = new android.os.Bundle();
        b.putString("command", cmd);
        for (String[] kv : extras) b.putString(kv[0], kv[1]);
        java.lang.reflect.Method m = dc.getClass().getMethod("dispatchDemoCommand", android.os.Bundle.class, String.class);
        m.setAccessible(true);
        m.invoke(dc, b, cmd);
    }
    static void sendHostDemoMode(String reason) {
        try {
            Object dc = getDemoModeController();
            if (dc == null) { System.out.println("SystemServerProbe: HostStatus demo controller unavailable"); return; }
            if (!gDemoEntered) { dispatchDemoCommand(dc, "enter", new String[][]{}); gDemoEntered = true; }
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("HHmm", java.util.Locale.US);
            if (gHostEpoch > 0) fmt.setTimeZone(java.util.TimeZone.getTimeZone(gHostTz.isEmpty() ? java.util.TimeZone.getDefault().getID() : gHostTz));
            String hhmm = gHostEpoch > 0 ? fmt.format(new java.util.Date(gHostEpoch)) : "";
            if (!hhmm.isEmpty()) dispatchDemoCommand(dc, "clock", new String[][]{{"hhmm", hhmm}, {"ss", "00"}});
            dispatchDemoCommand(dc, "battery", new String[][]{{"level", String.valueOf(gHostBattLevel)}, {"plugged", gHostBattPlugged != 0 ? "true" : "false"}, {"charging", gHostBattStatus == 2 ? "true" : "false"}, {"powersave", "false"}});
            dispatchDemoCommand(dc, "network", new String[][]{{"wifi", gHostWifi == 1 ? "true" : "false"}, {"level", String.valueOf(gHostWifiLevel)}, {"mobile", gHostMobile == 1 ? "true" : "false"}, {"datatype", gHostMobile == 1 ? "LTE" : ""}, {"airplane", gHostAirplane == 1 ? "true" : "false"}, {"nosim", gHostMobile != 1 ? "true" : "false"}, {"sims", "1"}, {"mobile_roaming", "false"}});
            dispatchDemoCommand(dc, "volume", new String[][]{{"muted", gHostRinger == 0 ? "true" : "false"}, {"vibrate", gHostRinger == 1 ? "true" : "false"}, {"ring", gHostRinger == 2 ? "true" : "false"}, {"speaker", gHostMusicVol > 0 ? "true" : "false"}, {"bluetooth", "false"}, {"zen", "false"}});
            System.out.println("SystemServerProbe: HostStatus demo(" + reason + ") batt=" + gHostBattLevel + "/" + gHostBattStatus + " wifi=" + gHostWifi + " lvl=" + gHostWifiLevel + " mobile=" + gHostMobile + " ringer=" + gHostRinger + " music=" + gHostMusicVol + "/" + gHostMusicMax + " clock=" + hhmm + " tz=" + gHostTz);
            System.out.flush();
        } catch (Throwable t) { System.out.println("SystemServerProbe: HostStatus demo FAIL " + t); t.printStackTrace(System.out); }
    }
    static void processHostStatus() {
        if (!initMirrorBuffer()) return;
        try {
            if (gMirrorBuf.getInt(0xC0000) != 0x48535431 || gMirrorBuf.getInt(0xC0004) != 1) return;
            int s1 = gMirrorBuf.getInt(0xC0008);
            if ((s1 & 1) != 0 || s1 == gHostStatusSeq) return;
            long epoch = gMirrorBuf.getLong(0xC0010);
            int tzoff = gMirrorBuf.getInt(0xC0018);
            int level = gMirrorBuf.getInt(0xC001C);
            int status = gMirrorBuf.getInt(0xC0020);
            int plugged = gMirrorBuf.getInt(0xC0024);
            int temp = gMirrorBuf.getInt(0xC0028);
            int volt = gMirrorBuf.getInt(0xC002C);
            int wifi = gMirrorBuf.getInt(0xC0030);
            int wifiLevel = gMirrorBuf.getInt(0xC0034);
            int mobile = gMirrorBuf.getInt(0xC0038);
            int airplane = gMirrorBuf.getInt(0xC003C);
            int ringer = gMirrorBuf.getInt(0xC0040);
            int musicVol = gMirrorBuf.getInt(0xC0044);
            int musicMax = gMirrorBuf.getInt(0xC0048);
            byte[] tzb = new byte[64];
            for (int i = 0; i < 64; i++) tzb[i] = gMirrorBuf.get(0xC0080 + i);
            int s2 = gMirrorBuf.getInt(0xC0008);
            if (s1 != s2 || (s2 & 1) != 0) return;
            int zlen = 0; while (zlen < tzb.length && tzb[zlen] != 0) zlen++;
            String tz = new String(tzb, 0, zlen, java.nio.charset.StandardCharsets.UTF_8);
            boolean changed = s2 != gHostStatusSeq;
            gHostStatusSeq = s2;
            gHostEpoch = epoch;
            if (!tz.isEmpty()) gHostTz = tz;
            gHostBattLevel = level; gHostBattStatus = status; gHostBattPlugged = plugged;
            gHostBattTemp = temp; gHostBattVolt = volt;
            gHostWifi = wifi; gHostWifiLevel = wifiLevel; gHostMobile = mobile; gHostAirplane = airplane;
            gHostRinger = ringer; gHostMusicVol = musicVol; gHostMusicMax = musicMax;
            if (!tz.isEmpty()) {
                try { java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(tz)); } catch (Throwable ig) {}
            }
            if (changed) {
                sendHostDemoMode("sync");
                long now = System.currentTimeMillis();
                if (now - gLastHostStatusLog > 5000) {
                    gLastHostStatusLog = now;
                    System.out.println("SystemServerProbe: HostStatus applied batt=" + level + " status=" + status + " plugged=" + plugged + " wifi=" + wifi + " lvl=" + wifiLevel + " mobile=" + mobile + " ringer=" + ringer + " tz=" + tz + " tzoff=" + tzoff);
                    System.out.flush();
                }
            }
        } catch (Throwable t) { }
    }
    static void scheduleHostStatus() {
        if (gHostStatusScheduled) return;
        gHostStatusScheduled = true;
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override public void run() {
                try { processHostStatus(); } catch (Throwable t) { }
                h.postDelayed(this, 1000L);
            }
        }, 600L);
    }
    static android.view.View mirrorFindRootView(String titleNeedle) {
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            java.lang.reflect.Field sf = wmg.getDeclaredField("sDefaultWindowManager"); sf.setAccessible(true);
            Object inst = sf.get(null);
            java.lang.reflect.Field vf = wmg.getDeclaredField("mViews"); vf.setAccessible(true);
            java.lang.reflect.Field rf = wmg.getDeclaredField("mRoots"); rf.setAccessible(true);
            java.util.List views = (java.util.List) vf.get(inst);
            java.util.List roots = (java.util.List) rf.get(inst);
            for (int i = 0; i < views.size(); i++) {
                try {
                    java.lang.reflect.Field af = findFieldRecursive(roots.get(i), "mWindowAttributes");
                    String title = String.valueOf(((android.view.WindowManager.LayoutParams) af.get(roots.get(i))).getTitle());
                    if (title.contains(titleNeedle)) return (android.view.View) views.get(i);
                } catch (Throwable ig) {}
            }
        } catch (Throwable ig) {}
        return null;
    }
    static android.view.View activeDialog() {
        try {
            Class<?> cls = Class.forName("android.view.WindowManagerGlobal");
            Object global = cls.getMethod("getInstance").invoke(null);
            java.util.List views = (java.util.List)getFieldRecursive(global, "mViews");
            for (int i = views.size()-1; i >= 0; --i) {
                android.view.View v = (android.view.View)views.get(i);
                if (!v.isShown() || !v.isAttachedToWindow()) continue;
                Object w = getFieldRecursive(v, "mWindow");
                if (w instanceof android.view.Window && ((android.view.Window)w).getCallback() instanceof android.app.Dialog)
                    return v;
            }
        } catch (Exception ignored) {}
        return null;
    }

    static android.view.View editor;
    static android.view.inputmethod.InputConnection connection;
    static final StringBuilder editTextBuffer = new StringBuilder();
    static int editorId = (int)android.os.SystemClock.elapsedRealtime();
    static void selectEditor(android.view.View root) {
        android.view.View v = root == null ? null : root.findFocus();
        if (v == null || !v.isShown() || !v.onCheckIsTextEditor()) v = null;
        if (v == null && editor == null) return;
        if (connection != null) connection.finishComposingText();
        editTextBuffer.setLength(0);
        editor = v;
        android.view.inputmethod.EditorInfo info = new android.view.inputmethod.EditorInfo();
        connection = v == null ? null : v.onCreateInputConnection(info);
        gMirrorBuf.putInt(0x8000c, info.inputType);
        gMirrorBuf.putInt(0x80008, connection == null ? 0 : ++editorId);
    }
    static void editGuest(int type, int value, int arg, int session) {
        if (connection == null || session != editorId || editor == null) return;
        if (!editor.isShown() || !editor.isFocused()) { selectEditor(null); return; }
        switch (type) {
            case 20: case 24:
                if (value != -1) { editTextBuffer.appendCodePoint(value); break; }
                String text = editTextBuffer.toString();
                editTextBuffer.setLength(0);
                if (type == 20) connection.commitText(text, arg);
                else connection.setComposingText(text, arg);
                break;
            case 25: connection.finishComposingText(); break;
            case 21: connection.deleteSurroundingText(value, arg); break;
            case 22: connection.performEditorAction(value); break;
            case 23: connection.sendKeyEvent(new android.view.KeyEvent(arg, value)); break;
        }
    }
    static boolean dispatchGuestTouch(android.view.View target, android.view.MotionEvent ev) {
        int[] location = new int[2];
        target.getLocationOnScreen(location);
        ev.offsetLocation(-location[0], -location[1]);
        boolean handled = target.dispatchTouchEvent(ev);
        if (ev.getActionMasked() == android.view.MotionEvent.ACTION_UP)
            target.post(() -> { try { selectEditor(target); } catch (Exception e) { System.out.println("Guest editor unavailable " + e.getClass()); } });
        return handled;
    }
    static android.view.View chooseHostInputTarget(int x, int y) {
        android.view.View dialog = activeDialog();
        if (dialog != null) return dialog;
        android.view.View shade = mirrorFindRootView("NotificationShade");
        android.view.View status = mirrorFindRootView("StatusBar");
        android.view.View launcher = mirrorFindRootView("Launcher3");
        if (launcher == null) launcher = mirrorFindRootView("launcher3");
        int sbH = status == null ? 84 : status.getHeight();
        if (status != null && y >= 0 && y < sbH) return status;
        // NotificationShade's WindowState stays mHidden=false with a valid
        // surface even while the shade is fully collapsed (root view GONE), so
        // checking WindowState visibility alone stole every touch from Launcher3.
        // Route to the real launcher unless the shade panel is actually expanded.
        boolean shadeExpanded = false;
        try { shadeExpanded = isShadeExpanded(); } catch (Throwable ig) {}
        if (shadeExpanded && shade != null) return shade;
        if (gGuestActivity != null) {
            android.view.View guest = mirrorFindRootView("GuestApp:");
            if (guest != null) return guest;
        }
        if (launcher != null) return launcher;
        if (shade != null) return shade;
        return status;
    }
    static Object launcherStateManager() throws Exception {
        Object a = gLauncherActivity;
        if (a == null) return null;
        java.lang.reflect.Method gm = findMethodRecursive(a.getClass(), "getStateManager");
        if (gm == null) return null;
        gm.setAccessible(true);
        return gm.invoke(a);
    }
    static ClassLoader launcherClassLoader() {
        try { if (gLauncherSuiCl instanceof ClassLoader) return (ClassLoader) gLauncherSuiCl; } catch (Throwable ig) {}
        try { if (gLauncherActivity != null) return gLauncherActivity.getClass().getClassLoader(); } catch (Throwable ig) {}
        return SystemServerProbe.class.getClassLoader();
    }
    static Object launcherStateField(String name) throws Exception {
        return Class.forName("com.android.launcher3.LauncherState", true, launcherClassLoader()).getField(name).get(null);
    }
    static String launcherStateName(Object st) {
        if (st == null) return "null";
        try {
            Class<?> ls = Class.forName("com.android.launcher3.LauncherState", true, launcherClassLoader());
            for (java.lang.reflect.Field f : ls.getFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) && f.getType() == ls && f.get(null) == st) return f.getName();
            }
        } catch (Throwable ig) {}
        return String.valueOf(st);
    }
    static String currentLauncherState() {
        try {
            Object sm = launcherStateManager();
            if (sm == null) return "null";
            return launcherStateName(sm.getClass().getMethod("getState").invoke(sm));
        } catch (Throwable t) { return "err:" + t; }
    }
    static boolean launcherGoTo(String field, boolean animate) {
        try {
            Object sm = launcherStateManager();
            if (sm == null) { System.out.println("SystemServerProbe: GuestNav state manager null"); return false; }
            String cur = launcherStateName(sm.getClass().getMethod("getState").invoke(sm));
            Object target = launcherStateField(field);
            System.out.println("SystemServerProbe: GuestNav state " + cur + " -> " + field);
            Class<?> base = Class.forName("com.android.launcher3.statemanager.BaseState", true, launcherClassLoader());
            java.lang.reflect.Method go = sm.getClass().getMethod("goToState", base, boolean.class);
            go.invoke(sm, target, Boolean.valueOf(animate));
            System.out.println("SystemServerProbe: GuestNav state now " + currentLauncherState());
            return true;
        } catch (Throwable t) {
            Throwable c = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: GuestNav goTo " + field + " FAIL " + c);
            c.printStackTrace(System.out);
            return false;
        }
    }
    static void guestVolumeUp() {
        try {
            android.content.Context ctx = null;
            if (gLauncherActivity instanceof android.content.Context) ctx = (android.content.Context) gLauncherActivity;
            else if (gLauncherApp instanceof android.content.Context) ctx = (android.content.Context) gLauncherApp;
            if (ctx == null) { System.out.println("SystemServerProbe: GuestNav VOL no context"); return; }
            android.media.AudioManager am = (android.media.AudioManager) ctx.getSystemService(android.content.Context.AUDIO_SERVICE);
            if (am == null) { System.out.println("SystemServerProbe: GuestNav VOL no AudioManager"); return; }
            int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
            int cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
            int next = cur + 1;
            if (next > max) next = 0;
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, next, android.media.AudioManager.FLAG_SHOW_UI);
            System.out.println("SystemServerProbe: GuestNav VOL -> guest STREAM_MUSIC " + cur + "->" + next + "/" + max);
        } catch (Throwable t) { System.out.println("SystemServerProbe: GuestNav VOL FAIL " + t); }
    }
    static void guestNavBack() {
        try {
            if (isShadeExpanded()) { tryDirectCollapseMain(); System.out.println("SystemServerProbe: GuestNav BACK -> collapse shade"); return; }
            if (gGuestActivity != null) {
                android.content.Intent prev = gGuestBackStack.pollLast();
                if (prev != null) {
                    android.content.ComponentName pc = prev.getComponent();
                    System.out.println("SystemServerProbe: GuestNav BACK -> " + (pc == null ? "?" : pc.flattenToShortString()) + " depth=" + gGuestBackStack.size());
                    gGuestPopDepth++;
                    launchGuestActivity(pc == null ? null : pc.flattenToString(), prev);
                    return;
                }
                closeGuestActivity(false); System.out.println("SystemServerProbe: GuestNav BACK -> close guest app"); return;
            }
            gGuestBackStack.clear();
            String cur = currentLauncherState();
            if ("ALL_APPS".equals(cur) || "OVERVIEW".equals(cur) || "EDIT_MODE".equals(cur) || "OVERVIEW_MODAL_TASK".equals(cur)) {
                if (launcherGoTo("NORMAL", true)) { System.out.println("SystemServerProbe: GuestNav BACK -> NORMAL"); return; }
            }
            try {
                ClassLoader lcl2 = launcherClassLoader();
                Class<?> af = Class.forName("com.android.launcher3.AbstractFloatingView", true, lcl2);
                java.lang.reflect.Method cl = af.getMethod("closeAllOpenViews", Class.forName("com.android.launcher3.views.ActivityContext", true, lcl2));
                cl.invoke(null, gLauncherActivity);
                System.out.println("SystemServerProbe: GuestNav BACK -> closeAllOpenViews (state=" + cur + ")");
            } catch (Throwable tf) { System.out.println("SystemServerProbe: GuestNav BACK (state=" + cur + ")"); }
        } catch (Throwable t) { System.out.println("SystemServerProbe: GuestNav BACK FAIL " + (t.getCause() != null ? t.getCause() : t)); }
    }
    static void guestNavHome() {
        try {
            if (isShadeExpanded()) tryDirectCollapseMain();
            if (gGuestActivity != null) { closeGuestActivity(false); System.out.println("SystemServerProbe: GuestNav HOME -> close guest app"); }
            String cur = currentLauncherState();
            if (!"NORMAL".equals(cur)) {
                if (launcherGoTo("NORMAL", true)) { System.out.println("SystemServerProbe: GuestNav HOME -> NORMAL"); return; }
            }
            // Already home: scroll workspace to first page.
            try {
                Object a = gLauncherActivity;
                java.lang.reflect.Method gw = findMethodRecursive(a.getClass(), "getWorkspace");
                if (gw != null) {
                    gw.setAccessible(true);
                    Object ws = gw.invoke(a);
                    java.lang.reflect.Method curP = findMethodRecursive(ws.getClass(), "getCurrentPage");
                    int page = curP == null ? 0 : ((Integer) curP.invoke(ws)).intValue();
                    System.out.println("SystemServerProbe: GuestNav HOME page=" + page);
                    if (page != 0) {
                        for (String mn : new String[]{"scrollToPage", "setCurrentPage"}) {
                            java.lang.reflect.Method m = findMethodRecursive(ws.getClass(), mn, int.class);
                            if (m != null) { m.setAccessible(true); m.invoke(ws, Integer.valueOf(0)); System.out.println("SystemServerProbe: GuestNav HOME -> " + mn + "(0)"); return; }
                        }
                    }
                }
            } catch (Throwable tw) { System.out.println("SystemServerProbe: GuestNav HOME page FAIL " + tw); }
            System.out.println("SystemServerProbe: GuestNav HOME (already home state=" + cur + ")");
        } catch (Throwable t) { System.out.println("SystemServerProbe: GuestNav HOME FAIL " + (t.getCause() != null ? t.getCause() : t)); }
    }
    static void guestNavRecents() {
        try {
            if (isShadeExpanded()) tryDirectCollapseMain();
            if (gGuestActivity != null) { closeGuestActivity(false); System.out.println("SystemServerProbe: GuestNav RECENTS -> close guest app"); }
            String cur = currentLauncherState();
            if ("OVERVIEW".equals(cur) || "OVERVIEW_MODAL_TASK".equals(cur)) {
                launcherGoTo("NORMAL", true);
                System.out.println("SystemServerProbe: GuestNav RECENTS -> close overview");
                return;
            }
            if (launcherGoTo("OVERVIEW", true)) {
                System.out.println("SystemServerProbe: GuestNav RECENTS -> OVERVIEW");
                return;
            }
            System.out.println("SystemServerProbe: GuestNav RECENTS (failed, state=" + cur + ")");
        } catch (Throwable t) { System.out.println("SystemServerProbe: GuestNav RECENTS FAIL " + (t.getCause() != null ? t.getCause() : t)); }
    }
    static void processHostInput() {
        if (!initMirrorBuffer()) return;
        try {
            int head = gMirrorBuf.getInt(0x80000);
            int tail = gMirrorBuf.getInt(0x80004);
            if (head == tail) return;
            int guard = 0;
            while (tail != head && guard++ < 256) {
                int off = 0x80010 + tail * 16;
                int type = gMirrorBuf.getInt(off);
                int x = gMirrorBuf.getInt(off + 4);
                int y = gMirrorBuf.getInt(off + 8);
                int pressure = gMirrorBuf.getInt(off + 12);
                tail = (tail + 1) % 256;
                long now = android.os.SystemClock.uptimeMillis();
                try {
                    if (type >= 10) {
                        if (type >= 20) editGuest(type, x, y, pressure);
                        else if (type == 10) guestNavBack();
                        else if (type == 11) guestNavHome();
                        else if (type == 12) guestNavRecents();
                        else if (type == 13) guestVolumeUp();
                        gInputLastType = type;
                        continue;
                    }
                    if (type == 0) {
                        gInputTarget = chooseHostInputTarget(x, y);
                        gInputDownTime = now;
                        gInputLastX = x; gInputLastY = y;
                        gInputDownX = x; gInputDownY = y;
                        gInputDownShadeExpanded = isShadeExpanded();
                        gInputDownLauncherState = currentLauncherState();
                        if (gInputTarget != null) {
                            android.view.MotionEvent ev = android.view.MotionEvent.obtain(gInputDownTime, now, android.view.MotionEvent.ACTION_DOWN, x, y, 0);
                            ev.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
                            boolean h = dispatchGuestTouch(gInputTarget, ev);
                            ev.recycle();
                            System.out.println("SystemServerProbe: HostInput DOWN x=" + x + " y=" + y + " target=" + gInputTarget.getClass().getSimpleName() + " handled=" + h + " focus=" + gInputTarget.hasWindowFocus());
                        } else {
                            System.out.println("SystemServerProbe: HostInput DOWN x=" + x + " y=" + y + " target=null");
                        }
                    } else if (type == 1 && gInputTarget != null) {
                        android.view.MotionEvent ev = android.view.MotionEvent.obtain(gInputDownTime, now, android.view.MotionEvent.ACTION_MOVE, x, y, 0);
                        ev.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
                        dispatchGuestTouch(gInputTarget, ev);
                        ev.recycle();
                        gInputLastX = x; gInputLastY = y;
                    } else if (type == 2 && gInputTarget != null) {
                        android.view.MotionEvent ev = android.view.MotionEvent.obtain(gInputDownTime, now, android.view.MotionEvent.ACTION_UP, gInputLastX, gInputLastY, 0);
                        ev.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
                        boolean h = dispatchGuestTouch(gInputTarget, ev);
                        ev.recycle();
                        System.out.println("SystemServerProbe: HostInput UP x=" + gInputLastX + " y=" + gInputLastY + " target=" + gInputTarget.getClass().getSimpleName() + " handled=" + h + " dur=" + (now - gInputDownTime) + "ms");
                        boolean tapOnLauncher = (gInputTarget == gLauncherDecor) && gGuestActivity == null;
                        gInputTarget = null;
                        final int gdx = gInputLastX - gInputDownX;
                        final int gdy = gInputLastY - gInputDownY;
                        if (tapOnLauncher && Math.abs(gdx) < 40 && Math.abs(gdy) < 40 && (now - gInputDownTime) < 700L) {
                            try { tryGuestLaunchOnTap(gInputLastX, gInputLastY); } catch (Throwable tl) { System.out.println("SystemServerProbe: GuestLaunch tap outer FAIL " + tl); }
                        }
                        if (activeDialog() != null) continue;
                        boolean vertical = Math.abs(gdy) * 2 > Math.abs(gdx);
                        if (!gInputDownShadeExpanded) {
                            String lst0 = gInputDownLauncherState == null ? "" : gInputDownLauncherState;
                            boolean homeOrApp = "ALL_APPS".equals(lst0) || "OVERVIEW".equals(lst0) || "OVERVIEW_MODAL_TASK".equals(lst0) || "EDIT_MODE".equals(lst0);
                            boolean swipeOpen = vertical && gdy > 100 && !homeOrApp;
                            boolean tapStatusBar = Math.abs(gdy) < 60 && Math.abs(gdx) < 60 && gInputDownY < 84;
                            if (swipeOpen || tapStatusBar) {
                                final android.os.Handler mh = new android.os.Handler(android.os.Looper.getMainLooper());
                                mh.postDelayed(new Runnable() { @Override public void run() { tryDirectExpandMain(); } }, 90L);
                                System.out.println("SystemServerProbe: Gesture open-shade dy=" + gdy + " tapSB=" + tapStatusBar);
                            }
                        } else if (vertical && gdy < -100) {
                            final android.os.Handler mh = new android.os.Handler(android.os.Looper.getMainLooper());
                            mh.postDelayed(new Runnable() { @Override public void run() { tryDirectCollapseMain(); } }, 90L);
                            System.out.println("SystemServerProbe: Gesture close-shade dy=" + gdy);
                        }
                    }
                    gInputLastType = type;
                } catch (Throwable t) {
                    System.out.println("SystemServerProbe: HostInput dispatch FAIL type=" + type + " x=" + x + " y=" + y + " :: " + t);
                    t.printStackTrace(System.out);
                    if (t.getCause() != null) { System.out.println("SystemServerProbe:   cause=" + t.getCause()); t.getCause().printStackTrace(System.out); }
                }
            }
            gMirrorBuf.putInt(0x80004, tail);
            System.out.flush();
        } catch (Throwable t) { }
    }
    static void scheduleHostInput() {
        if (gInputScheduled) return;
        gInputScheduled = true;
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        Thread t = new Thread(() -> {
            try { Thread.sleep(800L); } catch (InterruptedException ie) { return; }
            while (true) {
                try {
                    if (initMirrorBuffer() && gMirrorBuf.getInt(0x80000) != gMirrorBuf.getInt(0x80004)) {
                        h.post(() -> { try { processHostInput(); } catch (Throwable tt) {} });
                        Thread.sleep(4);
                        continue;
                    }
                } catch (Throwable ig) {}
                try { Thread.sleep(2); } catch (InterruptedException ie) { return; }
            }
        }, "silver-input-poll");
        t.setDaemon(true);
        t.start();
    }
    static volatile boolean gMirrorMainLoopScheduled = false;
    static void scheduleMirrorRenderer() {
        if (gMirrorScheduled) return;
        gMirrorScheduled = true;
        try {
            final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            h.postDelayed(new Runnable() {
                @Override public void run() { forceShadeVisible(); }
            }, 1500L);
            Thread poll = new Thread(() -> {
                try { Thread.sleep(700L); } catch (InterruptedException ie) { return; }
                while (true) {
                    try {
                        if (gGpuDirect && !gMirrorForced) {
                            gpuDirectTick();
                        } else if (!gMirrorMainLoopScheduled) {
                            gMirrorMainLoopScheduled = true;
                            h.post(new Runnable() {
                                @Override public void run() {
                                    try { mirrorPcTick(); } catch (Throwable t2) {}
                                    if (gGpuDirect && !gMirrorForced) { gMirrorMainLoopScheduled = false; return; }
                                    h.postDelayed(this, 6L);
                                }
                            });
                        }
                    } catch (Throwable t2) {}
                    try { Thread.sleep(100); } catch (InterruptedException ie) { return; }
                }
            }, "silver-gpu-poll");
            poll.setDaemon(true);
            poll.start();
            scheduleHostInput();
            scheduleHostStatus();
            System.out.println("SystemServerProbe: Mirror renderer scheduled (bg gpu poll, 6 ms cpu-mirror fallback)");
            System.out.flush();
        } catch (Throwable t) { System.out.println("SystemServerProbe: Mirror schedule FAIL " + t); }
    }
    static void tryHostLayerRedirect(String label) {
        try {
            Class<?> txCls = android.view.SurfaceControl.Transaction.class;
            java.lang.reflect.Method mSetLayerStack = null;
            for (java.lang.reflect.Method mm : txCls.getMethods()) {
                if (mm.getName().equals("setLayerStack") && mm.getParameterCount() == 2) mSetLayerStack = mm;
            }
            android.view.SurfaceControl.Transaction tx = new android.view.SurfaceControl.Transaction();
            int applied = 0;
            Class<?> smc = Class.forName("android.os.ServiceManager");
            Object wms = smc.getMethod("getService", String.class).invoke(null, "window");
            java.lang.reflect.Field mf = findFieldRecursive(wms, "mWindowMap");
            if (mf != null) {
                java.util.Map map = (java.util.Map) mf.get(wms);
                if (map != null) for (Object o : map.values()) {
                    try {
                        java.lang.reflect.Field af = findFieldRecursive(o, "mAttrs");
                        android.view.WindowManager.LayoutParams lp = (android.view.WindowManager.LayoutParams) af.get(o);
                        String title = String.valueOf(lp.getTitle());
                        if (!(title.contains("StatusBar") || title.contains("NotificationShade") || title.contains("ScreenDecorOverlay"))) continue;
                        java.lang.reflect.Field scf = findFieldRecursive(o, "mSurfaceControl");
                        android.view.SurfaceControl sc = (android.view.SurfaceControl) scf.get(o);
                        if (sc == null || !sc.isValid()) continue;
                        if (mSetLayerStack != null) mSetLayerStack.invoke(tx, sc, 0);
                        tx.setLayer(sc, 0x7fffffff);
                        tx.setPosition(sc, 0f, 0f);
                        applied++;
                        System.out.println("SystemServerProbe: HostRedirect " + label + " queued stack=0 z=max pos=0,0 WS " + title + " sc=" + sc);
                    } catch (Throwable tt) {
                        Throwable c = (tt instanceof java.lang.reflect.InvocationTargetException && tt.getCause() != null) ? tt.getCause() : tt;
                        System.out.println("SystemServerProbe: HostRedirect " + label + " WS FAIL " + c);
                    }
                }
            }
            // Also target ViewRootImpl SurfaceControls (the actual BLAST layers)
            try {
                Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
                java.lang.reflect.Field sf = wmg.getDeclaredField("sDefaultWindowManager");
                sf.setAccessible(true);
                Object inst = sf.get(null);
                java.lang.reflect.Field rf = wmg.getDeclaredField("mRoots");
                rf.setAccessible(true);
                java.util.List roots = inst == null ? null : (java.util.List) rf.get(inst);
                if (roots != null) for (Object vr : roots) {
                    try {
                        java.lang.reflect.Field af = findFieldRecursive(vr, "mWindowAttributes");
                        android.view.WindowManager.LayoutParams lp = (android.view.WindowManager.LayoutParams) af.get(vr);
                        String title = String.valueOf(lp.getTitle());
                        if (!(title.contains("StatusBar") || title.contains("NotificationShade") || title.contains("ScreenDecorOverlay"))) continue;
                        java.lang.reflect.Field scf = findFieldRecursive(vr, "mSurfaceControl");
                        android.view.SurfaceControl sc = (android.view.SurfaceControl) scf.get(vr);
                        if (sc == null || !sc.isValid()) continue;
                        if (mSetLayerStack != null) mSetLayerStack.invoke(tx, sc, 0);
                        tx.setLayer(sc, 0x7fffffff);
                        tx.setPosition(sc, 0f, 0f);
                        applied++;
                        System.out.println("SystemServerProbe: HostRedirect " + label + " queued stack=0 z=max pos=0,0 VRI " + title + " sc=" + sc);
                    } catch (Throwable tt) {
                        Throwable c = (tt instanceof java.lang.reflect.InvocationTargetException && tt.getCause() != null) ? tt.getCause() : tt;
                        System.out.println("SystemServerProbe: HostRedirect " + label + " VRI FAIL " + c);
                    }
                }
            } catch (Throwable t2) { System.out.println("SystemServerProbe: HostRedirect VRI outer FAIL " + t2); }
            tx.apply();
            try { java.lang.reflect.Method close = txCls.getMethod("close"); close.invoke(tx); } catch (Throwable ig) {}
            System.out.println("SystemServerProbe: HostRedirect " + label + " apply done applied=" + applied);
        } catch (Throwable t) { System.out.println("SystemServerProbe: HostRedirect " + label + " FAIL " + t); }
        System.out.flush();
    }
    static void dumpWindowState(String label) {
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            java.lang.reflect.Field sf = wmg.getDeclaredField("sDefaultWindowManager");
            sf.setAccessible(true);
            Object inst = sf.get(null);
            java.lang.reflect.Field vf = wmg.getDeclaredField("mViews");
            vf.setAccessible(true);
            java.util.List views = inst == null ? null : (java.util.List) vf.get(inst);
            java.lang.reflect.Field rf = wmg.getDeclaredField("mRoots");
            rf.setAccessible(true);
            java.util.List roots = inst == null ? null : (java.util.List) rf.get(inst);
            int nv = views == null ? -1 : views.size();
            int nr = roots == null ? -1 : roots.size();
            System.out.println("SystemServerProbe: WindowDiag " + label + " views=" + nv + " roots=" + nr);
            if (views != null) {
                for (int i = 0; i < views.size(); i++) {
                    Object v = views.get(i);
                    String desc = "?";
                    try {
                        android.view.View vv = (android.view.View) v;
                        desc = v.getClass().getName() + " " + vv.getWidth() + "x" + vv.getHeight() + " vis=" + vv.getVisibility() + " attached=" + vv.isAttachedToWindow();
                    } catch (Throwable tt) { desc = String.valueOf(v); }
                    System.out.println("SystemServerProbe: WindowDiag view[" + i + "] " + desc);
                }
            }
            if (roots != null) {
                for (int i = 0; i < roots.size(); i++) {
                    Object vr = roots.get(i);
                    Class<?> vrc = vr.getClass();
                    String err = ""; String cls = "?"; int w = -1, h = -1; boolean added = false, surfValid = false, hasSC = false; String title = "";
                    try { java.lang.reflect.Field f = findFieldRecursive(vr, "mView"); Object v = f == null ? null : f.get(vr); if (v != null) cls = v.getClass().getName(); } catch (Throwable tt) { err += " mView:" + tt; }
                    try { java.lang.reflect.Field f = findFieldRecursive(vr, "mAdded"); if (f == null) throw new Exception("no mAdded"); added = f.getBoolean(vr); } catch (Throwable tt) { err += " mAdded:" + tt; }
                    try { java.lang.reflect.Field f = findFieldRecursive(vr, "mWidth"); if (f == null) throw new Exception("no mWidth"); w = f.getInt(vr); } catch (Throwable tt) { err += " mWidth:" + tt; }
                    try { java.lang.reflect.Field f = findFieldRecursive(vr, "mHeight"); if (f == null) throw new Exception("no mHeight"); h = f.getInt(vr); } catch (Throwable tt) { err += " mHeight:" + tt; }
                    try { java.lang.reflect.Field f = findFieldRecursive(vr, "mSurface"); if (f == null) throw new Exception("no mSurface"); android.view.Surface sf2 = (android.view.Surface) f.get(vr); surfValid = sf2 != null && sf2.isValid(); } catch (Throwable tt) { err += " mSurface:" + tt; }
                    try { java.lang.reflect.Field f = findFieldRecursive(vr, "mSurfaceControl"); if (f != null) { Object sc = f.get(vr); hasSC = sc != null; } } catch (Throwable tt) { err += " mSC:" + tt; }
                    try { java.lang.reflect.Field f = findFieldRecursive(vr, "mWindowAttributes"); if (f == null) throw new Exception("no attrs"); android.view.WindowManager.LayoutParams lp = (android.view.WindowManager.LayoutParams) f.get(vr); title = " type=" + lp.type + " title=" + lp.getTitle() + " fmt=" + lp.format + " flags=0x" + Integer.toHexString(lp.flags); } catch (Throwable tt) { err += " attrs:" + tt; }
                    String scValid = "";
                    try { java.lang.reflect.Field f = findFieldRecursive(vr, "mSurfaceControl"); if (f != null) { android.view.SurfaceControl sc = (android.view.SurfaceControl) f.get(vr); scValid = " scValid=" + (sc != null && sc.isValid()); } } catch (Throwable tt) {}
                    String flags = scValid;
                    String[] fn = {"mFirst", "mFirstFrameDrawn", "mDrawnThisFrame", "mReportNextDraw", "mTraversalScheduled", "mLayoutRequested", "mStopped", "mAppVisible", "mSurfaceReplaced"};
                    for (String nm : fn) { try { java.lang.reflect.Field f = findFieldRecursive(vr, nm); if (f != null) flags += " " + nm + "=" + f.get(vr); } catch (Throwable tt) {} }
                    try { java.lang.reflect.Field f = findFieldRecursive(vr, "mFirstFramePresentedTimeNs"); if (f != null) flags += " firstPresented=" + f.getLong(vr); } catch (Throwable tt) {}
                    try { java.lang.reflect.Field f = findFieldRecursive(vr, "mViewVisibility"); if (f != null) flags += " viewVis=" + f.getInt(vr); } catch (Throwable tt) {}
                    try { java.lang.reflect.Field f = findFieldRecursive(vr, "mLastPerformTraversalsSkipDrawReason"); if (f != null) flags += " skipDraw=" + f.get(vr); } catch (Throwable tt) {}
                    System.out.println("SystemServerProbe: WindowDiag root[" + i + "] view=" + cls + " " + w + "x" + h + " added=" + added + " surfValid=" + surfValid + " hasSC=" + hasSC + title + flags + err);
                }
            }
            if (label.startsWith("t+5")) { try { android.util.Log.i("SystemServerProbe", "WINDOW_DIAG_READY"); } catch (Throwable ig) {} }
            try {
                Class<?> smc = Class.forName("android.os.ServiceManager");
                Object wms = smc.getMethod("getService", String.class).invoke(null, "window");
                System.out.println("SystemServerProbe: WindowDiag WMS=" + wms + " cls=" + (wms == null ? null : wms.getClass().getName()));
                java.lang.reflect.Field mf = findFieldRecursive(wms, "mWindowMap");
                if (mf != null) {
                    java.util.Map map = (java.util.Map) mf.get(wms);
                    System.out.println("SystemServerProbe: WindowDiag wms windows=" + (map == null ? -1 : map.size()));
                    if (map != null) {
                        for (Object o : map.values()) {
                            Object ws = o;
                            String type = "?", title = "", info = "";
                            try { java.lang.reflect.Field f = findFieldRecursive(ws, "mAttrs"); android.view.WindowManager.LayoutParams lp = (android.view.WindowManager.LayoutParams) f.get(ws); type = String.valueOf(lp.type); title = String.valueOf(lp.getTitle()); } catch (Throwable tt) { info += " attrs:" + tt; }
                            String fs = "";
                            for (String nm : new String[]{"mHasSurface", "mHidden", "mViewVisibility", "mShownAlpha", "mDrawState", "mSurfaceControl", "mWinAnimator", "mClient", "mSession"}) {
                                try { java.lang.reflect.Field f = findFieldRecursive(ws, nm); if (f != null) { Object v = f.get(ws); if (nm.equals("mSurfaceControl")) { android.view.SurfaceControl sc = (android.view.SurfaceControl) v; fs += " mSurfaceControl=" + sc + " valid=" + (sc != null && sc.isValid()); } else if (nm.equals("mWinAnimator")) { fs += " mWinAnimator=" + v; if (v != null) { java.lang.reflect.Field mscF = findFieldRecursive(v, "mSurfaceController"); Object msc = mscF == null ? null : mscF.get(v); java.lang.reflect.Field escF = msc == null ? null : findFieldRecursive(msc, "mSurfaceControl"); Object esc = escF == null ? null : escF.get(msc); fs += " msc=" + msc + " mscSC=" + esc + " scValid=" + (esc instanceof android.view.SurfaceControl && ((android.view.SurfaceControl) esc).isValid()); } } else { fs += " " + nm + "=" + v; } } } catch (Throwable tt) { fs += " " + nm + ":ERR " + tt; } }
                            System.out.println("SystemServerProbe: WindowDiag WS type=" + type + " title=" + title + fs + info);
                        }
                    }
                } else System.out.println("SystemServerProbe: WindowDiag WMS mWindowMap field not found");
            } catch (Throwable tw) { System.out.println("SystemServerProbe: WindowDiag WMS FAIL " + tw); }
        } catch (Throwable t) { System.out.println("SystemServerProbe: WindowDiag " + label + " FAIL " + t); }
        System.out.flush();
    }
    static void startSystemUiStartables(Object app) {
        try {
            Class<?> appCls = app.getClass();
            ClassLoader cl = appCls.getClassLoader();
            Object comp = appCls.getField("mSysUIComponent").get(app);
            Class<?> compIface = Class.forName("com.android.systemui.dagger.SysUIComponent", true, cl);
            Map startables = (Map) compIface.getMethod("getStartables").invoke(comp);
            Map perUser = (Map) compIface.getMethod("getPerUserStartables").invoke(comp);
            Map deps = (Map) compIface.getMethod("getStartableDependencies").invoke(comp);
            Map all = new java.util.HashMap();
            if (startables != null) all.putAll(startables);
            if (perUser != null) all.putAll(perUser);
            System.out.println("SystemServerProbe: SUI startables=" + all.size() + " perUser=" + (perUser == null ? 0 : perUser.size()) + " deps=" + (deps == null ? 0 : deps.size()));
            System.out.flush();
            java.util.List<Map.Entry> sorted = new java.util.ArrayList<>(all.entrySet());
            try {
                Class<?> fnCls = Class.forName("com.android.app.viewcapture.ViewCapture$$ExternalSyntheticLambda5", true, cl);
                final java.util.function.Function fn = (java.util.function.Function) fnCls.getDeclaredConstructor().newInstance();
                sorted.sort(java.util.Comparator.comparing(fn));
            } catch (Throwable tc) {
                sorted.sort((a, b) -> String.valueOf(((Map.Entry) a).getKey()).compareTo(String.valueOf(((Map.Entry) b).getKey())));
            }
            java.util.HashSet done = new java.util.HashSet();
            java.util.List started = new java.util.ArrayList();
            int pass = 0;
            boolean progress = true;
            while (progress) {
                progress = false;
                pass++;
                for (Object o : sorted) {
                    Map.Entry e = (Map.Entry) o;
                    Object key = e.getKey();
                    if (done.contains(key)) continue;
                    boolean ready = true;
                    if (deps != null) {
                        Object d = ((Map) deps).get(key);
                        if (d instanceof java.util.Collection) {
                            for (Object dep : (java.util.Collection) d) {
                                if (!done.contains(dep)) { ready = false; break; }
                            }
                        }
                    }
                    if (!ready) continue;
                    done.add(key);
                    progress = true;
                    try {
                        System.out.println("SystemServerProbe: SUI-cs TRY " + key);
                        System.out.flush();
                        Object prov = e.getValue();
                        Object st = prov.getClass().getMethod("get").invoke(prov);
                        started.add(st);
                        try {
                            String scn = st.getClass().getName();
                            if (scn.contains("StatusBarStateControllerImpl")) gStateController = st;
                            if (scn.startsWith("com.android.systemui.shade.ShadeController") && !scn.contains("Scene")) gShadeController = st;
                            if (scn.contains("CentralSurfacesImpl")) gCentralSurfaces = st;
                        } catch (Throwable ig) {}
                        try {
                            st.getClass().getMethod("start").invoke(st);
                            System.out.println("SystemServerProbe: SUI-cs STARTED " + key);
                        } catch (Throwable te) {
                            Throwable c = (te instanceof java.lang.reflect.InvocationTargetException && te.getCause() != null) ? te.getCause() : te;
                            System.out.println("SystemServerProbe: SUI-cs FAILED " + key + " :: " + c);
                            java.lang.reflect.Method gm = null;
                            try { gm = c.getClass().getMethod("getMessage"); } catch (Throwable ig) {}
                            StackTraceElement[] stt = c.getStackTrace();
                            for (int i = 0; i < stt.length && i < 6; i++) System.out.println("SystemServerProbe:     cs at " + stt[i]);
                        }
                    } catch (Throwable te) {
                        Throwable c = (te instanceof java.lang.reflect.InvocationTargetException && te.getCause() != null) ? te.getCause() : te;
                        System.out.println("SystemServerProbe: SUI-cs PROVIDER FAILED " + key + " :: " + c);
                    }
                    System.out.flush();
                }
            }
            int rem = 0;
            for (Object o : sorted) { Map.Entry e = (Map.Entry) o; if (!done.contains(e.getKey())) { rem++; System.out.println("SystemServerProbe: SUI-cs UNSATISFIED " + e.getKey()); } }
            System.out.println("SystemServerProbe: SUI-cs done started=" + started.size() + " remaining=" + rem + " passes=" + pass);
            try {
                Object cache = appCls.getField("mBootCompleteCache").get(app);
                cache.getClass().getMethod("setBootComplete").invoke(cache);
            } catch (Throwable ig) {}
            try {
                Object init = compIface.getMethod("getInitController").invoke(comp);
                java.lang.reflect.Field tf = findFieldRecursive(init, "mTasks");
                if (tf != null) {
                    java.util.List tasks = (java.util.List) tf.get(init);
                    int n = 0;
                    while (tasks != null && !tasks.isEmpty()) {
                        Object task = tasks.remove(0);
                        try { ((Runnable) task).run(); } catch (Throwable tt) { System.out.println("SystemServerProbe: SUI init task FAIL " + tt); }
                        n++;
                    }
                    System.out.println("SystemServerProbe: SUI init tasks run=" + n);
                }
            } catch (Throwable ti) { System.out.println("SystemServerProbe: SUI init tasks FAIL " + ti); }
            try {
                Class<?> coreCls = Class.forName("com.android.systemui.CoreStartable", true, cl);
                Object arr = Array.newInstance(coreCls, started.size());
                for (int i = 0; i < started.size(); i++) Array.set(arr, i, started.get(i));
                appCls.getField("mServices").set(app, arr);
                appCls.getField("mServicesStarted").setBoolean(app, true);
            } catch (Throwable ts) { System.out.println("SystemServerProbe: SUI set mServices FAIL " + ts); }
            System.out.flush();
        } catch (Throwable t) {
            printThrowableChain("SUI-cs", t);
        }
    }
    static Object getField(Object obj, String name) {
        try { java.lang.reflect.Field f = findFieldRecursive(obj, name); return f.get(obj); } catch (Throwable t) { return "ERR:" + t; }
    }
    static int getFieldInt(Object obj, String name) {
        try { java.lang.reflect.Field f = findFieldRecursive(obj, name); return f.getInt(obj); } catch (Throwable t) { return -999; }
    }
    static void doBootCompletion(IBinder act) {
        try {
            java.lang.reflect.Method m = findMethodRecursive(act.getClass(), "bootAnimationComplete");
            if (m != null) {
                System.out.println("SystemServerProbe: calling bootAnimationComplete on " + act.getClass().getName());
                System.out.flush();
                m.invoke(act);
                System.out.println("SystemServerProbe: bootAnimationComplete called OK");
                System.out.flush();
            }
            java.lang.reflect.Method fb = findMethodRecursive(act.getClass(), "finishBooting");
            if (fb == null) { System.out.println("SystemServerProbe: finishBooting method NOT FOUND on " + act.getClass().getName()); System.out.flush(); return; }
            System.out.println("SystemServerProbe: calling AMS.finishBooting()");
            System.out.flush();
            try {
                fb.invoke(act);
                System.out.println("SystemServerProbe: AMS.finishBooting() returned OK");
                System.out.flush();
                scheduleSystemUiInProcess();
                return;
            } catch (Throwable fe) {
                Throwable c = fe.getCause() != null ? fe.getCause() : fe;
                System.out.println("SystemServerProbe: AMS.finishBooting() FAIL " + c);
                for (StackTraceElement e : c.getStackTrace()) System.out.println("SystemServerProbe:   fb at " + e);
            }
            try {
                java.lang.reflect.Field ssmF = findFieldRecursive(act, "mSystemServiceManager");
                Object ssm = ssmF == null ? null : ssmF.get(act);
                if (ssm != null) {
                    Class<?> ttsCls = Class.forName("com.android.server.utils.TimingsTraceAndSlog");
                    Object tts = ttsCls.getConstructor(String.class, long.class).newInstance("ActivityManagerTiming", 64L);
                    java.lang.reflect.Method sbp = null;
                    for (java.lang.reflect.Method mm : ssm.getClass().getMethods()) {
                        if (mm.getName().equals("startBootPhase") && mm.getParameterTypes().length == 2) { sbp = mm; break; }
                    }
                    if (sbp != null) {
                        System.out.println("SystemServerProbe: manually calling SystemServiceManager.startBootPhase(1000) on main thread");
                        System.out.flush();
                        sbp.invoke(ssm, tts, 1000);
                        System.out.println("SystemServerProbe: manual startBootPhase(1000) returned OK");
                        System.out.flush();
                    } else {
                        System.out.println("SystemServerProbe: startBootPhase method NOT FOUND");
                    }
                } else {
                    System.out.println("SystemServerProbe: mSystemServiceManager NOT FOUND");
                }
            } catch (Throwable pe) {
                Throwable pc = pe.getCause() != null ? pe.getCause() : pe;
                System.out.println("SystemServerProbe: manual phase 1000 FAIL " + pc);
                for (StackTraceElement e : pc.getStackTrace()) System.out.println("SystemServerProbe:   ph at " + e);
                Throwable pc2 = pc.getCause(); int plvl = 1;
                while (pc2 != null && plvl < 5) {
                    System.out.println("SystemServerProbe:   phcause" + plvl + "=" + pc2);
                    StackTraceElement[] pst = pc2.getStackTrace();
                    for (int pi = 0; pi < pst.length && pi < 8; pi++) System.out.println("SystemServerProbe:     phat " + pst[pi]);
                    pc2 = pc2.getCause(); plvl++;
                }
            }
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: doBootCompletion outer FAIL " + t);
        }
        System.out.flush();
    }
    static void startBootCompleter() {
        Thread t = new Thread(() -> {
            for (int i = 0; i < 600; i++) {
                try {
                    Thread.sleep(250L);
                    Thread mt = android.os.Looper.getMainLooper().getThread();
                    boolean inLoop = false;
                    boolean inSysSrv = false;
                    for (StackTraceElement ste : mt.getStackTrace()) {
                        String cn = ste.getClassName();
                        String mn = ste.getMethodName();
                        if (cn.equals("android.os.Looper") && mn.equals("loop")) inLoop = true;
                        if (cn.equals("com.android.server.SystemServer") && mn.equals("run")) inSysSrv = true;
                    }
                    if (!(inLoop && inSysSrv)) continue;
                    final IBinder act = gRealActivity != null ? gRealActivity : (gLocal == null ? null : gLocal.get("activity"));
                    if (act == null) continue;
                    Thread.sleep(500L);
                    System.out.println("SystemServerProbe: posting doBootCompletion to main thread");
                    System.out.flush();
                    new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                        @Override public void run() { doBootCompletion(act); }
                    });
                    return;
                } catch (Throwable e) {
                    if (i % 20 == 0) System.out.println("SystemServerProbe: bootCompleter err " + e);
                }
            }
        }, "BootCompleter");
        t.setDaemon(true);
        t.start();
    }
    static void setField(Object obj, String name, Object val) {
        try {
            java.lang.reflect.Field f = obj.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(obj, val);
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: setField " + obj.getClass().getSimpleName() + "." + name + " FAIL " + t);
        }
    }
    static void setFieldInt(Object obj, String name, int val) {
        try {
            java.lang.reflect.Field f = obj.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.setInt(obj, val);
        } catch (Throwable t) {}
    }
    static void setFieldBool(Object obj, String name, boolean val) {
        try {
            java.lang.reflect.Field f = obj.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.setBoolean(obj, val);
        } catch (Throwable t) {}
    }
    static void setFieldFloat(Object obj, String name, float val) {
        try {
            java.lang.reflect.Field f = obj.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.setFloat(obj, val);
        } catch (Throwable t) {}
    }
    static void setFieldLong(Object obj, String name, long val) {
        try {
            java.lang.reflect.Field f = obj.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.setLong(obj, val);
        } catch (Throwable t) {}
    }
    static void preloadApexServiceClassLoaders() {
        try {
            Class<?> fac = Class.forName("com.android.internal.os.SystemServerClassLoaderFactory");
            java.lang.reflect.Field f = fac.getDeclaredField("sLoadedPaths");
            f.setAccessible(true);
            java.util.Map map = (java.util.Map) f.get(null);
            java.lang.reflect.Method create = fac.getDeclaredMethod("createClassLoader", String.class, ClassLoader.class);
            create.setAccessible(true);
            ClassLoader parent = SystemServerProbe.class.getClassLoader();
            java.io.File[] files = new java.io.File("/system/apex").listFiles();
            int added = 0, failed = 0;
            if (files != null) {
                for (java.io.File tf : files) {
                    String n = tf.getName();
                    String module;
                    if (n.endsWith(".capex")) module = n.substring(0, n.length() - 6);
                    else if (n.endsWith(".apex")) module = n.substring(0, n.length() - 5);
                    else continue;
                    java.io.File[] jars = new java.io.File("/apex/" + module + "/javalib").listFiles();
                    if (jars == null) continue;
                    for (java.io.File jf : jars) {
                        String jn = jf.getName();
                        if (!jn.startsWith("service-") || !jn.endsWith(".jar")) continue;
                        String path = jf.getAbsolutePath();
                        if (map.containsKey(path)) continue;
                        try {
                            Object cl = create.invoke(null, path, parent);
                            map.put(path, cl);
                            if (cl instanceof ClassLoader) gApexLoaders.put(path, (ClassLoader) cl);
                            added++;
                        } catch (Throwable t) {
                            Throwable c = t.getCause() != null ? t.getCause() : t;
                            failed++;
                            System.out.println("SystemServerProbe: preload loader FAIL " + path + " " + c);
                        }
                    }
                }
            }
            System.out.println("SystemServerProbe: preloaded apex service classloaders added=" + added + " failed=" + failed + " total=" + map.size());
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: preloadApexServiceClassLoaders FAIL " + c);
        }
    }
    static Object makeApexInfos() throws Exception {
        Class<?> aiCls = Class.forName("android.apex.ApexInfo");
        java.util.List<Object> list = new java.util.ArrayList<>();
        java.io.File[] files = new java.io.File("/system/apex").listFiles();
        if (files != null) {
            for (java.io.File f : files) {
                String n = f.getName();
                String module;
                if (n.endsWith(".capex")) module = n.substring(0, n.length() - 6);
                else if (n.endsWith(".apex")) module = n.substring(0, n.length() - 5);
                else continue;
                if (!new java.io.File("/apex/" + module).exists()) continue;
                Object ai = aiCls.getConstructor().newInstance();
                aiCls.getField("moduleName").set(ai, module);
                aiCls.getField("modulePath").set(ai, "/system/apex/" + n);
                aiCls.getField("preinstalledModulePath").set(ai, "/system/apex/" + n);
                aiCls.getField("isActive").setBoolean(ai, true);
                aiCls.getField("isFactory").setBoolean(ai, true);
                aiCls.getField("activeApexChanged").setBoolean(ai, false);
                aiCls.getField("versionCode").setLong(ai, 1L);
                list.add(ai);
            }
        }
        Object arr = Array.newInstance(aiCls, list.size());
        for (int i = 0; i < list.size(); i++) Array.set(arr, i, list.get(i));
        System.out.println("SystemServerProbe: fake apex active packages=" + list.size());
        return arr;
    }
    static Object makeFakeHealthInfo(Class<?> hi) throws Exception {
        Object o = hi.getConstructor().newInstance();
        int level = gHostBattLevel;
        int status = gHostBattStatus;
        int plugged = gHostBattPlugged;
        int temp = gHostBattTemp;
        int volt = gHostBattVolt;
        if (level < 0 || level > 100) level = 80;
        if (status < 1 || status > 5) status = plugged != 0 ? 2 : 3;
        for (String fn : new String[]{"batteryLevel","batteryStatus","batteryCapacityLevel","batteryTemperatureTenthsCelsius","batteryVoltageMillivolts","batteryChargeCounterUah","batteryCurrentMicroamps"}) {
            int val = 0;
            if (fn.equals("batteryLevel")) val = level;
            else if (fn.equals("batteryStatus")) val = status;
            else if (fn.equals("batteryCapacityLevel")) val = 5;
            else if (fn.equals("batteryTemperatureTenthsCelsius")) val = temp;
            else if (fn.equals("batteryVoltageMillivolts")) val = volt;
            try { hi.getField(fn).setInt(o, val); } catch (Throwable ignore) {}
        }
        boolean ac = (plugged & 1) != 0;
        boolean usb = (plugged & 2) != 0;
        boolean wireless = (plugged & 4) != 0;
        for (String fn : new String[]{"batteryPresent","chargerAcOnline","chargerUsbOnline","chargerWirelessOnline"}) {
            try {
                boolean v = fn.equals("batteryPresent") || (fn.equals("chargerAcOnline") && ac) || (fn.equals("chargerUsbOnline") && usb) || (fn.equals("chargerWirelessOnline") && wireless);
                hi.getField(fn).setBoolean(o, v);
            } catch (Throwable ignore) {}
        }
        return o;
    }
    static IBinder makeLocalDual(String ifaceName) throws Exception {
        return makeLocalDual(Class.forName(ifaceName), ifaceName);
    }
    static IBinder makeLocalDual(Class<?> iface, String ifaceName) throws Exception {
        final Object proxy = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface, IBinder.class},
            (p, m, a) -> {
                String n = m.getName();
                if (m.getDeclaringClass() == Object.class) {
                    if (n.equals("equals")) return p == a[0];
                    if (n.equals("hashCode")) return System.identityHashCode(p);
                    if (n.equals("toString")) return "LocalFake(" + ifaceName + ")@" + Integer.toHexString(System.identityHashCode(p));
                }
                if (ifaceName.equals("android.apex.IApexService") && (n.equals("getActivePackages") || n.equals("getAllPackages"))) {
                    try { return makeApexInfos(); } catch (Throwable t) { System.out.println("SystemServerProbe: makeApexInfos FAIL " + t); return null; }
                }
                if (ifaceName.equals("android.hardware.health.IHealth") && m.getReturnType().getName().equals("android.hardware.health.HealthInfo")) {
                    try { return makeFakeHealthInfo(m.getReturnType()); } catch (Throwable t) { System.out.println("SystemServerProbe: makeFakeHealthInfo FAIL " + t); return null; }
                }
                if (ifaceName.equals("android.hardware.health.IHealth") && n.equals("registerCallback") && a != null && a.length > 0 && a[0] != null) {
                    final Object cb = a[0];
                    final Class<?> cbIface = m.getParameterTypes()[0];
                    final Class<?> hiCls = Class.forName("android.hardware.health.HealthInfo");
                    gHealthCb = cb; gHealthInfoCls = hiCls;
                    try { gHealthCbOn = cbIface.getMethod("healthInfoChanged", hiCls); } catch (Throwable ig) {}
                    Thread t = new Thread(() -> {
                        int lastSent = -999;
                        try {
                            Thread.sleep(100L);
                            Method on = cbIface.getMethod("healthInfoChanged", hiCls);
                            while (true) {
                                Object hi = makeFakeHealthInfo(hiCls);
                                on.invoke(cb, hi);
                                if (lastSent == -999) System.out.println("SystemServerProbe: delivered fake HealthInfo callback");
                                lastSent = gHostBattLevel;
                                Thread.sleep(1000L);
                            }
                        } catch (Throwable e) {
                            System.out.println("SystemServerProbe: HealthInfo callback FAIL " + e);
                        }
                    }, "FakeHealthCallback");
                    t.setDaemon(true); t.start();
                    return null;
                }
                if (ifaceName.equals("android.os.IIdmap2")) {
                    if (n.equals("getIdmapPath")) return "/data/local/tmp/silver-no-idmap";
                    if (java.util.List.class.isAssignableFrom(m.getReturnType())) return new java.util.ArrayList<>();
                }
                if (ifaceName.equals("android.net.ITetheringConnector") && n.equals("isTetheringSupported")) {
                    // This guest has host-network forwarding but no hotspot/USB tether interfaces.
                    // Return the ordinary unsupported code instead of letting the host UID's
                    // TETHER_PRIVILEGED check escape as an exception into Settings/SystemUI.
                    if (a != null && a.length > 0) {
                        Object listener = a[a.length - 1];
                        try {
                            Method result = m.getParameterTypes()[m.getParameterCount() - 1]
                                    .getMethod("onResult", int.class);
                            result.invoke(listener, Integer.valueOf(3)); // TETHER_ERROR_UNSUPPORTED
                        } catch (Throwable t) {
                            System.out.println("SystemServerProbe: fake tethering result callback FAIL " + t);
                        }
                    }
                    return null;
                }
                if (ifaceName.equals("com.android.internal.telephony.ICarrierConfigLoader") && m.getReturnType().getName().equals("android.os.PersistableBundle")) {
                    return new android.os.PersistableBundle();
                }
                if (m.getDeclaringClass().getName().equals("android.os.IBinder")) {
                    if (n.equals("asBinder")) return p;
                    if (n.equals("queryLocalInterface")) return ifaceName.equals(a[0]) ? p : null;
                    if (n.equals("getInterfaceDescriptor")) return ifaceName;
                    if (n.equals("isBinderAlive") || n.equals("pingBinder")) return Boolean.TRUE;
                    if (n.equals("transact")) return Boolean.FALSE;
                    if (n.equals("unlinkToDeath")) return Boolean.TRUE;
                    return null;
                }
                Class<?> rt = m.getReturnType();
                if (rt == void.class) return null;
                if (rt == boolean.class) return false;
                if (rt == byte.class) return (byte) 0;
                if (rt == short.class) return (short) 0;
                if (rt == char.class) return (char) 0;
                if (rt == int.class) return 0;
                if (rt == long.class) return 0L;
                if (rt == float.class) return 0f;
                if (rt == double.class) return 0d;
                if (rt.isArray()) return Array.newInstance(rt.getComponentType(), 0);
                return null;
            });
        System.out.println("SystemServerProbe: local dual proxy " + ifaceName + " -> " + proxy);
        return (IBinder) proxy;
    }
    static void markUserUnlocked(IBinder userBinder) {
        try {
            java.lang.reflect.Field usF = findFieldRecursive(userBinder, "mUserStates");
            if (usF == null) { System.out.println("SystemServerProbe: markUserUnlocked mUserStates not found on " + userBinder.getClass().getName()); return; }
            usF.setAccessible(true);
            Object watcher = usF.get(userBinder);
            if (watcher == null) { System.out.println("SystemServerProbe: markUserUnlocked mUserStates null"); return; }
            System.out.println("SystemServerProbe: markUserUnlocked watcher=" + watcher.getClass().getName());
            // WatchedUserStates.put(int userHandle, int state) updates SparseIntArray and invalidates UserManager caches.
            java.lang.reflect.Method put = null;
            for (java.lang.reflect.Method mm : watcher.getClass().getDeclaredMethods()) {
                if (mm.getName().equals("put") && mm.getParameterCount() == 2 && mm.getParameterTypes()[0] == int.class && mm.getParameterTypes()[1] == int.class) { put = mm; break; }
            }
            if (put != null) {
                put.setAccessible(true);
                put.invoke(watcher, Integer.valueOf(0), Integer.valueOf(3));
                System.out.println("SystemServerProbe: markUserUnlocked user0 state -> 3 via WatchedUserStates.put");
            } else {
                java.lang.reflect.Field stF = findFieldRecursive(watcher, "states");
                if (stF == null) { System.out.println("SystemServerProbe: markUserUnlocked states field missing"); return; }
                stF.setAccessible(true);
                Object sp = stF.get(watcher);
                System.out.println("SystemServerProbe: markUserUnlocked states=" + sp);
                if (sp instanceof android.util.SparseIntArray) {
                    ((android.util.SparseIntArray) sp).put(0, 3);
                    System.out.println("SystemServerProbe: markUserUnlocked user0 SparseIntArray -> 3");
                }
            }
            // Invalidate the IpcDataCache-backed UserManagerCache entries, otherwise
            // UserManager.isUserUnlocked()/isUserUnlockingOrUnlocked() keep the old false value.
            try {
                Class<?> umc = Class.forName("android.os.UserManagerCache");
                for (String mn : new String[]{"invalidateUserUnlocked", "invalidateUserUnlockingOrUnlocked"}) {
                    try {
                        java.lang.reflect.Method inv = umc.getDeclaredMethod(mn);
                        inv.setAccessible(true);
                        inv.invoke(null);
                        System.out.println("SystemServerProbe: markUserUnlocked " + mn + " OK");
                    } catch (Throwable t3) { System.out.println("SystemServerProbe: markUserUnlocked " + mn + " FAIL " + t3); }
                }
            } catch (Throwable t2) { System.out.println("SystemServerProbe: markUserUnlocked UserManagerCache FAIL " + t2); }
            System.out.flush();
        } catch (Throwable t) { System.out.println("SystemServerProbe: markUserUnlocked FAIL " + t); t.printStackTrace(System.out); }
    }
    // Guest services reject calls whose Binder uid does not match the package uid and return null
    // ParceledListSlice (Calendar crashes in NotificationManager.getNotificationChannels). Wrap the
    // registered service so null list results become empty lists.
    static final java.util.Set<String> gNullSafeWrapped = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    static void installNullSafeWrapper(String svcName, String ifaceName) {
        if (!gNullSafeWrapped.add(svcName)) return;
        try {
            ClassLoader cl = Class.forName(ifaceName, true, ClassLoader.getSystemClassLoader()).getClassLoader();
            Class<?> iface = Class.forName(ifaceName, true, cl);
            Class<?> stub = Class.forName(ifaceName + "$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            IBinder realBinder = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, svcName);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{IBinder.class, iface}, (p, m, a) -> {
                if (m.getDeclaringClass() == IBinder.class) {
                    String mn = m.getName();
                    if (mn.equals("queryLocalInterface")) return (a != null && a.length == 1 && desc.equals(a[0])) ? p : null;
                    if (mn.equals("getInterfaceDescriptor")) return desc;
                    if (mn.equals("isBinderAlive") || mn.equals("pingBinder")) return Boolean.TRUE;
                    if (mn.equals("linkToDeath") || mn.equals("unlinkToDeath")) return null;
                    if (mn.equals("getExtension")) return null;
                    try { return m.invoke(realBinder, a); } catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause(); }
                }
                try {
                    Object r = m.invoke(real, a);
                    if (r == null && m.getReturnType() == Class.forName("android.content.pm.ParceledListSlice", true, cl)) {
                        Class<?> pls = m.getReturnType();
                        try { r = pls.getConstructor(java.util.List.class).newInstance(java.util.Collections.emptyList()); }
                        catch (Throwable ig) { r = pls.getConstructor(java.util.List.class).newInstance(new java.util.ArrayList<>()); }
                        System.out.println("SystemServerProbe: null-safe " + svcName + "." + m.getName() + " -> empty list");
                    }
                    return r;
                } catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause(); }
                catch (Throwable t) { throw new java.lang.reflect.UndeclaredThrowableException(t); }
            });
            java.lang.reflect.Method add = Class.forName("android.os.ServiceManager").getMethod("addService", String.class, IBinder.class);
            add.setAccessible(true);
            add.invoke(null, svcName, proxy);
            System.out.println("SystemServerProbe: null-safe wrapper installed for " + svcName);
            if ("notification".equals(svcName)) {
                try { java.lang.reflect.Field sf0 = Class.forName("android.app.NotificationManager").getDeclaredField("sService"); sf0.setAccessible(true); sf0.set(null, null); System.out.println("SystemServerProbe: NotificationManager.sService cache cleared"); } catch (Throwable ig) {}
            }
        } catch (Throwable t) { gNullSafeWrapped.remove(svcName); System.out.println("SystemServerProbe: null-safe wrapper " + svcName + " FAIL " + t); }
    }
    // Block guest lookups of hardware HALs that cannot exist in-process (they make host hwservicemanager
    // try to start the lazy service thousands of times per second).
    static volatile boolean gHwFiltered = false;
    static void installHwServiceFilter() {
        if (gHwFiltered) return;
        gHwFiltered = true;
        try {
            String svcName = "hwservicemanager", ifaceName = "android.os.IServiceManager";
            ClassLoader cl = Class.forName(ifaceName, true, ClassLoader.getSystemClassLoader()).getClassLoader();
            Class<?> iface = Class.forName(ifaceName, true, cl);
            Class<?> stub = Class.forName(ifaceName + "$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            IBinder realBinder = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, svcName);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            int[] blocked = {0};
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{IBinder.class, iface}, (p, m, a) -> {
                if (m.getDeclaringClass() == IBinder.class) {
                    String mn = m.getName();
                    if (mn.equals("queryLocalInterface")) return (a != null && a.length == 1 && desc.equals(a[0])) ? p : null;
                    if (mn.equals("getInterfaceDescriptor")) return desc;
                    if (mn.equals("isBinderAlive") || mn.equals("pingBinder")) return Boolean.TRUE;
                    if (mn.equals("linkToDeath") || mn.equals("unlinkToDeath")) return null;
                    if (mn.equals("getExtension")) return null;
                    try { return m.invoke(realBinder, a); } catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause(); }
                }
                String n0 = a != null && a.length > 0 && a[0] instanceof String ? (String) a[0] : "";
                if (n0.contains("biometrics") || n0.contains("gnss") || n0.contains("radio")) {
                    if (blocked[0]++ < 5) System.out.println("SystemServerProbe: hw filter blocked " + m.getName() + " " + n0);
                    return m.getReturnType() == boolean.class ? Boolean.FALSE : null;
                }
                try { return m.invoke(real, a); } catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause(); }
                catch (Throwable t) { throw new java.lang.reflect.UndeclaredThrowableException(t); }
            });
            java.lang.reflect.Method add = Class.forName("android.os.ServiceManager").getMethod("addService", String.class, IBinder.class);
            add.setAccessible(true);
            add.invoke(null, svcName, proxy);
            System.out.println("SystemServerProbe: hw service filter installed");
        } catch (Throwable t) { gHwFiltered = false; System.out.println("SystemServerProbe: hw service filter FAIL " + t); }
    }
    static IBinder wrapUserService(IBinder realBinder) {
        try {
            ClassLoader cl = Class.forName("android.os.UserManager").getClassLoader();
            Class<?> iface = Class.forName("android.os.IUserManager", true, cl);
            Class<?> stub = Class.forName("android.os.IUserManager$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            final Object[] holder = new Object[1];
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{IBinder.class, iface}, (p, m, a) -> {
                if (m.getDeclaringClass() == IBinder.class) {
                    String mn = m.getName();
                    if (mn.equals("queryLocalInterface")) return (a != null && a.length == 1 && desc.equals(a[0])) ? p : null;
                    if (mn.equals("getInterfaceDescriptor")) return desc;
                    if (mn.equals("isBinderAlive") || mn.equals("pingBinder")) return Boolean.TRUE;
                    if (mn.equals("linkToDeath") || mn.equals("unlinkToDeath")) return null;
                    if (mn.equals("transact")) return Boolean.FALSE;
                    if (mn.equals("getExtension")) return null;
                    return null;
                }
                String name = m.getName();
                if (name.equals("isUserUnlockingOrUnlocked") || name.equals("isUserUnlocked") || name.equals("isUserRunning")) {
                    int uid = (a != null && a.length >= 1 && a[0] instanceof Integer) ? ((Integer) a[0]).intValue() : 0;
                    if (uid == 0) return Boolean.TRUE;
                }
                if (name.equals("asBinder")) return holder[0];
                try {
                    return m.invoke(real, a);
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    throw ite.getCause();
                }
            });
            holder[0] = proxy;
            System.out.println("SystemServerProbe: wrapped user service (user0 unlocking/unlocked/running -> true)");
            System.out.flush();
            return (IBinder) proxy;
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: wrap user FAIL " + t);
            t.printStackTrace(System.out);
            return realBinder;
        }
    }
    static Object invokeHostPm(java.lang.reflect.Method m, Object[] a) {
        try {
            Object hpm = hostPackageManager();
            if (hpm == null) return null;
            java.lang.reflect.Method hm = hpm.getClass().getMethod(m.getName(), m.getParameterTypes());
            return hm.invoke(hpm, a);
        } catch (Throwable t) { return null; }
    }
    static Object invokePackageManager(Object packageManager, java.lang.reflect.Method method,
            Object[] args) throws Throwable {
        try { return method.invoke(packageManager, args); }
        catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause(); }
    }
    static IBinder wrapPackageService(IBinder realBinder) {
        try {
            ClassLoader cl = Class.forName("android.content.pm.PackageManager").getClassLoader();
            Class<?> iface = Class.forName("android.content.pm.IPackageManager", true, cl);
            Class<?> stub = Class.forName("android.content.pm.IPackageManager$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            final Object[] holder = new Object[1];
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{IBinder.class, iface}, (p, m, a) -> {
                String name = m.getName();
                if (m.getDeclaringClass() == IBinder.class) {
                    if (name.equals("queryLocalInterface")) {
                        if (a != null && a.length == 1 && desc.equals(a[0])) return p;
                        return null;
                    }
                    if (name.equals("getInterfaceDescriptor")) return desc;
                    if (name.equals("isBinderAlive") || name.equals("pingBinder")) return Boolean.TRUE;
                    if (name.equals("linkToDeath") || name.equals("unlinkToDeath")) return null;
                    if (name.equals("transact")) return Boolean.FALSE;
                    if (name.equals("getExtension")) return null;
                    if (name.equals("dump") || name.equals("dumpAsync")) return null;
                    return null;
                }
                if (name.equals("getPackagesForUid") && a != null && a.length == 1 && a[0] instanceof Integer) {
                    int uid = ((Integer) a[0]).intValue();
                    String[] base;
                    try { base = (String[]) m.invoke(real, a); }
                    catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause(); }
                    if (uid == 1000) {
                        java.util.ArrayList<String> list = new java.util.ArrayList<>();
                        if (base != null) for (String s : base) list.add(s);
                        if (!list.contains("com.android.systemui")) list.add("com.android.systemui");
                        if (!list.contains("com.android.launcher3")) list.add("com.android.launcher3");
                        return list.toArray(new String[0]);
                    }
                    return base;
                }
                if (name.equals("getPackageUid") && a != null && a.length >= 1 && ("com.android.systemui".equals(a[0]) || "com.android.launcher3".equals(a[0]))) {
                    return Integer.valueOf(1000);
                }
                if (name.equals("getInstalledPackages") || name.equals("getInstalledApplications")) {
                    Object base;
                    try { base = invokePackageManager(real, m, a); }
                    catch (Throwable failure) { base = invokeHostPm(m, a); }
                    return addGuestPackagesToSlice(base, name.equals("getInstalledApplications"));
                }
                if (name.equals("queryIntentActivities") || name.equals("queryIntentActivityOptions"))
                    return overlayGuestResolveSlice(invokePackageManager(real, m, a), "activity", a);
                if (name.equals("queryIntentReceivers"))
                    return overlayGuestResolveSlice(invokePackageManager(real, m, a), "receiver", a);
                if (name.equals("queryIntentServices"))
                    return overlayGuestResolveSlice(invokePackageManager(real, m, a), "service", a);
                if (name.equals("queryIntentContentProviders"))
                    return overlayGuestResolveSlice(invokePackageManager(real, m, a), "provider", a);
                if (name.equals("queryContentProviders"))
                    return overlayGuestResolveSlice(invokePackageManager(real, m, a), "provider", null);
                if (name.equals("resolveIntent") || name.equals("resolveActivity"))
                    return overlayGuestResolve((android.content.pm.ResolveInfo) invokePackageManager(real, m, a), "activity", a);
                if (name.equals("resolveService"))
                    return overlayGuestResolve((android.content.pm.ResolveInfo) invokePackageManager(real, m, a), "service", a);
                if (name.equals("getServiceInfo") && a != null && a.length > 0
                        && a[0] instanceof android.content.ComponentName
                        && guestPackages.containsKey(((android.content.ComponentName) a[0]).getPackageName())) {
                    try { return guestServiceInfo((android.content.ComponentName) a[0]); }
                    catch (android.content.pm.PackageManager.NameNotFoundException missing) { return null; }
                }
                if (name.equals("getReceiverInfo") && a != null && a.length > 0
                        && a[0] instanceof android.content.ComponentName
                        && guestPackages.containsKey(((android.content.ComponentName) a[0]).getPackageName())) {
                    try { return guestReceiverInfo((android.content.ComponentName) a[0]); }
                    catch (android.content.pm.PackageManager.NameNotFoundException missing) { return null; }
                }
                if (name.equals("getProviderInfo") && a != null && a.length > 0
                        && a[0] instanceof android.content.ComponentName
                        && guestPackages.containsKey(((android.content.ComponentName) a[0]).getPackageName())) {
                    try { return guestProviderInfo((android.content.ComponentName) a[0]); }
                    catch (android.content.pm.PackageManager.NameNotFoundException missing) { return null; }
                }
                if (a != null && a.length > 0 && a[0] instanceof String
                        && guestPackages.containsKey((String) a[0])) {
                    String packageName = (String) a[0];
                    if (name.equals("getPackageInfo")) {
                        Object hostInfo = invokeHostPm(m, a);
                        return guestPackageInfo(packageName,
                                hostInfo instanceof android.content.pm.PackageInfo
                                        ? (android.content.pm.PackageInfo) hostInfo : null);
                    }
                    if (name.equals("getApplicationInfo"))
                        return guestApplicationInfo(packageName, hostApplicationInfo(packageName));
                    if (name.equals("getPackageUid")) {
                        android.content.pm.ApplicationInfo ai = hostApplicationInfo(packageName);
                        return Integer.valueOf(ai == null ? android.os.Process.myUid() : ai.uid);
                    }
                }
                if (name.equals("getActivityInfo") && a != null && a.length > 0
                        && a[0] instanceof android.content.ComponentName
                        && guestPackages.containsKey(((android.content.ComponentName) a[0]).getPackageName())) {
                    try { return guestActivityInfo((android.content.ComponentName) a[0]); }
                    catch (android.content.pm.PackageManager.NameNotFoundException missing) { return null; }
                }
                if (name.equals("asBinder")) return holder[0];
                try {
                    Object r = m.invoke(real, a);
                    if (r == null && (name.equals("getPackageInfo") || name.equals("getApplicationInfo") || name.equals("getActivityInfo") || name.equals("getPackageUid") || name.equals("getInstallerPackageName") || name.equals("getInstallSourceInfo"))) {
                        Object hr = invokeHostPm(m, a);
                        if (hr != null) return hr;
                    }
                    return r;
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    Throwable c = ite.getCause();
                    if ((c instanceof android.content.pm.PackageManager.NameNotFoundException || c instanceof IllegalArgumentException)
                            && (name.equals("getPackageInfo") || name.equals("getApplicationInfo") || name.equals("getActivityInfo") || name.equals("getInstallerPackageName") || name.equals("getInstallSourceInfo"))) {
                        Object hr = invokeHostPm(m, a);
                        try {
                            return hr;
                        } catch (Throwable ig) {}
                    }
                    throw c;
                }
            });
            holder[0] = proxy;
            System.out.println("SystemServerProbe: wrapped package service (dual IBinder+IPackageManager, systemui/launcher3 uid 1000 view)");
            System.out.flush();
            return (IBinder) proxy;
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: wrap package FAIL " + t);
            t.printStackTrace(System.out);
            return realBinder;
        }
    }
    static Object gFakeNetwork = null, gFakeCaps = null, gFakeLinkProps = null;
    static Object fakeNetworkObject() {
        if (gFakeNetwork != null) return gFakeNetwork;
        try {
            Class<?> nc = Class.forName("android.net.Network");
            try {
                java.lang.reflect.Constructor<?> c = nc.getConstructor(long.class); c.setAccessible(true);
                gFakeNetwork = c.newInstance(Long.valueOf(100L));
            } catch (Throwable t1) {
                try {
                    java.lang.reflect.Constructor<?> c = nc.getDeclaredConstructor(int.class); c.setAccessible(true);
                    gFakeNetwork = c.newInstance(Integer.valueOf(100));
                } catch (Throwable t2) {
                    java.lang.reflect.Field uf = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe"); uf.setAccessible(true);
                    Object u = uf.get(null);
                    Object net = u.getClass().getMethod("allocateInstance", Class.class).invoke(u, nc);
                    try { java.lang.reflect.Field f = nc.getDeclaredField("netId"); f.setAccessible(true); f.setInt(net, 100); } catch (Throwable ig) {}
                    try { java.lang.reflect.Field f = nc.getDeclaredField("mNetworkHandle"); f.setAccessible(true); f.setLong(net, 100L); } catch (Throwable ig) {}
                    gFakeNetwork = net;
                }
            }
            System.out.println("SystemServerProbe: fake Network=" + gFakeNetwork);
            return gFakeNetwork;
        } catch (Throwable t) { System.out.println("SystemServerProbe: fake Network FAIL " + t); return null; }
    }
    static Object fakeNetworkCapabilities() {
        if (gFakeCaps != null) return gFakeCaps;
        try {
            Class<?> nc = Class.forName("android.net.NetworkCapabilities");
            Object caps = nc.getConstructor().newInstance();
            nc.getMethod("addTransportType", int.class).invoke(caps, Integer.valueOf(nc.getField("TRANSPORT_WIFI").getInt(null)));
            for (String cf : new String[]{"NET_CAPABILITY_INTERNET", "NET_CAPABILITY_VALIDATED", "NET_CAPABILITY_NOT_RESTRICTED", "NET_CAPABILITY_TRUSTED", "NET_CAPABILITY_NOT_VPN", "NET_CAPABILITY_NOT_ROAMING"}) {
                try { nc.getMethod("addCapability", int.class).invoke(caps, Integer.valueOf(nc.getField(cf).getInt(null))); } catch (Throwable ig) {}
            }
            try { nc.getMethod("setLinkUpstreamBandwidthKbps", int.class).invoke(caps, Integer.valueOf(100000)); } catch (Throwable ig) {}
            try { nc.getMethod("setLinkDownstreamBandwidthKbps", int.class).invoke(caps, Integer.valueOf(100000)); } catch (Throwable ig) {}
            gFakeCaps = caps;
            return caps;
        } catch (Throwable t) { System.out.println("SystemServerProbe: fake NetworkCapabilities FAIL " + t); return null; }
    }
    static Object fakeLinkProperties() {
        if (gFakeLinkProps != null) return gFakeLinkProps;
        try {
            Class<?> lc = Class.forName("android.net.LinkProperties");
            Object lp = lc.getConstructor().newInstance();
            lc.getMethod("setInterfaceName", String.class).invoke(lp, "wlan0");
            try { lc.getMethod("addDnsServer", java.net.InetAddress.class).invoke(lp, java.net.InetAddress.getByName("8.8.8.8")); } catch (Throwable ig) {}
            try { lc.getMethod("addDnsServer", java.net.InetAddress.class).invoke(lp, java.net.InetAddress.getByName("1.1.1.1")); } catch (Throwable ig) {}
            gFakeLinkProps = lp;
            return lp;
        } catch (Throwable t) { System.out.println("SystemServerProbe: fake LinkProperties FAIL " + t); return null; }
    }
    static Object fakeNetworkInfo(boolean connected) {
        try {
            Class<?> type = Class.forName("android.net.NetworkInfo");
            Object info = type.getConstructor(int.class, int.class, String.class, String.class)
                    .newInstance(Integer.valueOf(1), Integer.valueOf(0), "WIFI", "");
            type.getMethod("setIsAvailable", boolean.class).invoke(info, Boolean.valueOf(connected));
            Class<?> detailed = Class.forName("android.net.NetworkInfo$DetailedState");
            Object state = detailed.getField(connected ? "CONNECTED" : "DISCONNECTED").get(null);
            type.getMethod("setDetailedState", detailed, String.class, String.class)
                    .invoke(info, state, null, connected ? "SilverAPK host network" : null);
            return info;
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: fake NetworkInfo FAIL " + t);
            return null;
        }
    }
    static volatile int gConnectivityLogs = 0;
    // Guest ConnectivityService has no real network (fake netd), so apps/WebView see "offline".
    // Report a validated Wi-Fi network when the host internet toggle is on (raw sockets/DNS work then).
    static IBinder wrapConnectivityService(IBinder realBinder) {
        try {
            ClassLoader cl = android.net.ConnectivityManager.class.getClassLoader();
            Class<?> iface = Class.forName("android.net.IConnectivityManager", true, cl);
            Class<?> stub = Class.forName("android.net.IConnectivityManager$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            final Object[] holder = new Object[1];
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{IBinder.class, iface}, (p, m, a) -> {
                if (m.getDeclaringClass() == IBinder.class) {
                    String mn = m.getName();
                    if (mn.equals("queryLocalInterface")) return (a != null && a.length == 1 && desc.equals(a[0])) ? p : null;
                    if (mn.equals("getInterfaceDescriptor")) return desc;
                    if (mn.equals("isBinderAlive") || mn.equals("pingBinder")) return Boolean.TRUE;
                    if (mn.equals("linkToDeath") || mn.equals("unlinkToDeath")) return null;
                    if (mn.equals("getExtension")) return null;
                    try { return m.invoke(realBinder, a); } catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause(); }
                }
                String n = m.getName();
                boolean online = gGuestInternetEnabled;
                if (gConnectivityLogs < 40 && (n.startsWith("getActiveNetwork") || n.equals("getNetworkCapabilities") || n.equals("getLinkProperties") || n.startsWith("request") || n.startsWith("register"))) {
                    gConnectivityLogs++;
                    System.out.println("SystemServerProbe: Connectivity." + n + " online=" + online + " ret=" + m.getReturnType().getSimpleName());
                }
                if (n.equals("getActiveNetworkForUid") || n.equals("getActiveNetwork")) {
                    return online ? fakeNetworkObject() : null;
                }
                if (n.equals("getNetworkCapabilities")) {
                    return online ? fakeNetworkCapabilities() : null;
                }
                if (n.equals("getLinkProperties")) {
                    return online ? fakeLinkProperties() : null;
                }
                if (n.equals("getNetworkInfo") || n.equals("getNetworkInfoForUid")) {
                    int type = -1;
                    if (a != null) for (Object arg : a)
                        if (arg instanceof Integer) { type = ((Integer) arg).intValue(); break; }
                    return type == 1 ? fakeNetworkInfo(online) : null;
                }
                if (n.equals("getAllNetworkInfo")) {
                    Class<?> networkInfo = Class.forName("android.net.NetworkInfo");
                    Object wifi = fakeNetworkInfo(online);
                    Object values = java.lang.reflect.Array.newInstance(networkInfo, wifi == null ? 0 : 1);
                    if (wifi != null) java.lang.reflect.Array.set(values, 0, wifi);
                    return values;
                }
                if (n.equals("isActiveNetworkMetered")) return Boolean.FALSE;
                if (n.equals("getRestrictBackgroundStatus")) return Integer.valueOf(1);
                if (n.equals("checkIfNetworkAvailableForUid")) return Boolean.valueOf(online);
                try { return m.invoke(real, a); }
                catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause(); }
                catch (Throwable t) { return null; }
            });
            holder[0] = proxy;
            System.out.println("SystemServerProbe: wrapped connectivity service (fake validated wifi when internet toggle on)");
            return (IBinder) proxy;
        } catch (Throwable t) { System.out.println("SystemServerProbe: wrap connectivity FAIL " + t); return realBinder; }
    }
    static Object makeWebViewProviderResponse() {
        try {
            android.content.pm.PackageManager pm = null;
            try {
                Object at = Class.forName("android.app.ActivityThread").getMethod("currentActivityThread").invoke(null);
                Object sysCtx = at.getClass().getMethod("getSystemContext").invoke(at);
                pm = ((android.content.Context) sysCtx).getPackageManager();
            } catch (Throwable t) {
                Object ipm = Class.forName("android.app.AppGlobals").getMethod("getPackageManager").invoke(null);
                pm = (android.content.pm.PackageManager) Class.forName("android.app.ApplicationPackageManager")
                        .getConstructor(android.content.Context.class, Class.forName("android.content.pm.IPackageManager"))
                        .newInstance(null, ipm);
            }
            int prevVUid = 1000;
            try { prevVUid = android.os.Binder.getCallingUid(); } catch (Throwable ig) {}
            android.content.pm.PackageInfo pi = null;
            try {
                VirtualUid.setUid(1000);
                pi = pm.getPackageInfo("com.android.webview", 0x24c0);
            } finally {
                VirtualUid.setUid(prevVUid);
            }
            Class<?> respCls = Class.forName("android.webkit.WebViewProviderResponse");
            try {
                java.lang.reflect.Constructor<?> ctor = respCls.getDeclaredConstructor(android.content.pm.PackageInfo.class, int.class);
                ctor.setAccessible(true);
                return ctor.newInstance(pi, Integer.valueOf(0));
            } catch (Throwable tc) {
                java.lang.reflect.Field uf = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe"); uf.setAccessible(true);
                Object unsafe = uf.get(null);
                Object resp = unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, respCls);
                respCls.getField("packageInfo").set(resp, pi);
                respCls.getField("status").setInt(resp, 0);
                return resp;
            }
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: makeWebViewProviderResponse FAIL " + (t.getCause() != null ? t.getCause() : t));
            return null;
        }
    }
    static volatile Object gFakeWebViewResponse = null;
    // Our in-process guest WebViewUpdateService refuses waitForAndGetProvider() when called from the same pid
    // ("Cannot create a WebView from the SystemServer"). Serve the response ourselves.
    static IBinder wrapWebViewUpdateService(IBinder realBinder) {
        try {
            ClassLoader cl = Class.forName("android.webkit.IWebViewUpdateService").getClassLoader();
            if (cl == null) cl = ClassLoader.getSystemClassLoader();
            Class<?> iface = Class.forName("android.webkit.IWebViewUpdateService", true, cl);
            Class<?> stub = Class.forName("android.webkit.IWebViewUpdateService$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{IBinder.class, iface}, (p, m, a) -> {
                if (m.getDeclaringClass() == IBinder.class) {
                    String mn = m.getName();
                    if (mn.equals("queryLocalInterface")) return (a != null && a.length == 1 && desc.equals(a[0])) ? p : null;
                    if (mn.equals("getInterfaceDescriptor")) return desc;
                    if (mn.equals("isBinderAlive") || mn.equals("pingBinder")) return Boolean.TRUE;
                    if (mn.equals("linkToDeath") || mn.equals("unlinkToDeath")) return null;
                    if (mn.equals("getExtension")) return null;
                    try { return m.invoke(realBinder, a); } catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause(); }
                }
                String n = m.getName();
                if (n.equals("waitForAndGetProvider")) {
                    Object cached = gFakeWebViewResponse;
                    if (cached == null) {
                        cached = makeWebViewProviderResponse();
                        if (cached != null) gFakeWebViewResponse = cached;
                    }
                    System.out.println("SystemServerProbe: fake WebViewUpdateService.waitForAndGetProvider -> " + cached);
                    return cached;
                }
                try { return m.invoke(real, a); } catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause(); }
                catch (Throwable t) { throw new java.lang.reflect.UndeclaredThrowableException(t); }
            });
            System.out.println("SystemServerProbe: wrapped webviewupdate service (in-process provider response)");
            return (IBinder) proxy;
        } catch (Throwable t) { System.out.println("SystemServerProbe: wrap webviewupdate FAIL " + t); return realBinder; }
    }
    // Guest ClipboardService denies READ_CLIPBOARD for synthetic in-process apps (uid 1000 vs app pkg),
    // which threw inside View.onAttachedToWindow (Calculator) and aborted its first traversal
    // (window never got a surface). Serve a permissive in-memory clipboard instead.
    static IBinder wrapClipboardService(IBinder realBinder) {
        try {
            ClassLoader cl = android.content.ClipboardManager.class.getClassLoader();
            Class<?> iface = Class.forName("android.content.IClipboard", true, cl);
            Class<?> stub = Class.forName("android.content.IClipboard$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            final Object[] clip = new Object[1];
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{IBinder.class, iface}, (p, m, a) -> {
                if (m.getDeclaringClass() == IBinder.class) {
                    String mn = m.getName();
                    if (mn.equals("queryLocalInterface")) return (a != null && a.length == 1 && desc.equals(a[0])) ? p : null;
                    if (mn.equals("getInterfaceDescriptor")) return desc;
                    if (mn.equals("isBinderAlive") || mn.equals("pingBinder")) return Boolean.TRUE;
                    if (mn.equals("linkToDeath") || mn.equals("unlinkToDeath")) return null;
                    if (mn.equals("getExtension")) return null;
                    try { return m.invoke(realBinder, a); } catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause(); }
                }
                String n = m.getName();
                if (n.equals("setPrimaryClip")) {
                    if (a != null) for (Object o : a) if (o instanceof android.content.ClipData) { clip[0] = o; break; }
                    return null;
                }
                if (n.equals("getPrimaryClip")) return clip[0];
                if (n.equals("getPrimaryClipDescription")) {
                    android.content.ClipData c = (android.content.ClipData) clip[0];
                    return c != null ? c.getDescription() : null;
                }
                if (n.equals("hasPrimaryClip") || n.equals("hasClipboardText")) return clip[0] != null;
                if (n.equals("clearPrimaryClip")) { clip[0] = null; return null; }
                if (n.equals("addPrimaryClipChangedListener") || n.equals("removePrimaryClipChangedListener")) return null;
                Class<?> rt = m.getReturnType();
                if (rt == void.class) return null;
                if (rt == boolean.class) return Boolean.FALSE;
                if (rt == int.class) return 0;
                if (rt == long.class) return 0L;
                return null;
            });
            System.out.println("SystemServerProbe: wrapped clipboard service (permissive in-memory)");
            return (IBinder) proxy;
        } catch (Throwable t) { System.out.println("SystemServerProbe: wrap clipboard FAIL " + t); return realBinder; }
    }
    static IBinder wrapNotificationService(IBinder realBinder) {
        try {
            ClassLoader cl = Class.forName("android.app.NotificationManager").getClassLoader();
            Class<?> iface = Class.forName("android.app.INotificationManager", true, cl);
            Class<?> stub = Class.forName("android.app.INotificationManager$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            final Object[] holder = new Object[1];
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{iface}, (p, m, a) -> {
                String name = m.getName();
                if (name.equals("shouldHideSilentStatusIcons") || name.equals("getPrivateNotificationsAllowed")) return Boolean.FALSE;
                if (name.equals("asBinder")) return holder[0];
                Object[] callArgs = a;
                int previousUid = -1;
                boolean systemGuestNotification = false;
                if (a != null && calledFromGuestApk() && gGuestPkg != null && !gGuestPkg.isEmpty()) {
                    callArgs = a.clone();
                    for (int i = 0; i < callArgs.length; i++) {
                        if (gGuestPkg.equals(callArgs[i])) {
                            // Guest APKs execute inside app_process and are not registered with
                            // the real PackageManagerService backing NotificationManagerService.
                            // Attribute their notification to the existing system package so the
                            // framework can validate it; preserve channel, payload, and user.
                            callArgs[i] = "android";
                            systemGuestNotification = true;
                        }
                    }
                }
                if (systemGuestNotification) {
                    previousUid = android.os.Binder.getCallingUid();
                    VirtualUid.setUid(1000);
                }
                try {
                    return m.invoke(real, callArgs);
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    Throwable c = ite.getCause();
                    String msg = c == null ? "" : String.valueOf(c.getMessage());
                    if (systemGuestNotification)
                        System.out.println("SystemServerProbe: notification " + name + " guest=" + gGuestPkg + " FAIL " + c);
                    if (c instanceof SecurityException && (msg.contains("com.android.systemui") || msg.contains("is not owned by uid") || msg.contains("does not match caller"))) {
                        Class<?> rt = m.getReturnType();
                        if (rt == void.class) return null;
                        if (rt == boolean.class) return Boolean.FALSE;
                        if (rt == int.class) return Integer.valueOf(0);
                        if (rt == long.class) return Long.valueOf(0L);
                        if (rt == float.class) return Float.valueOf(0f);
                        return null;
                    }
                    throw c;
                } finally {
                    if (systemGuestNotification && previousUid >= 0) VirtualUid.setUid(previousUid);
                }
            });
            IBinder wrapper = new IBinderWrapper((android.os.IInterface) proxy, desc);
            holder[0] = wrapper;
            System.out.println("SystemServerProbe: wrapped notification service");
            System.out.flush();
            return wrapper;
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: wrap notification FAIL " + t);
            t.printStackTrace(System.out);
            return realBinder;
        }
    }
    static IBinder wrapInputService(IBinder realBinder) {
        try {
            installSysfsNodeMonitorPathGuard(realBinder);
            ClassLoader cl = Class.forName("android.hardware.input.InputManager").getClassLoader();
            Class<?> iface = Class.forName("android.hardware.input.IInputManager", true, cl);
            Class<?> stub = Class.forName("android.hardware.input.IInputManager$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            final Object[] holder = new Object[1];
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{iface}, (p, m, a) -> {
                String name = m.getName();
                if (name.equals("asBinder")) return holder[0];
                // Host input devices are mirrored into the guest without their physical lights.
                // InputDevice.getLightsManager().getLights() must therefore see an empty list,
                // not the null returned by the host-backed bridge for unsupported light HALs.
                if (name.equals("getLights")) return java.util.Collections.emptyList();
                try { return m.invoke(real, a); }
                catch (java.lang.reflect.InvocationTargetException ite) {
                    Throwable c = ite.getCause();
                    if (c instanceof SecurityException && name.toLowerCase().contains("keygesture")) {
                        System.out.println("SystemServerProbe: input " + name + " unavailable to guest host uid; allow SystemUI startup");
                        Class<?> rt = m.getReturnType();
                        if (rt == void.class) return null;
                        if (rt == boolean.class) return Boolean.FALSE;
                        if (rt == int.class) return Integer.valueOf(0);
                        if (rt == long.class) return Long.valueOf(0L);
                        return null;
                    }
                    throw c;
                }
            });
            IBinder wrapper = new IBinderWrapper((android.os.IInterface) proxy, desc);
            holder[0] = wrapper;
            try {
                Class<?> imgCls = Class.forName("android.hardware.input.InputManagerGlobal");
                java.lang.reflect.Field sf = imgCls.getDeclaredField("sInstance");
                sf.setAccessible(true);
                Object img = sf.get(null);
                if (img != null) {
                    java.lang.reflect.Field imf = findFieldRecursive(img, "mIm");
                    if (imf != null) { imf.setAccessible(true); imf.set(img, proxy); }
                }
            } catch (Throwable t) { System.out.println("SystemServerProbe: InputManagerGlobal wrapper install FAIL " + t); }
            System.out.println("SystemServerProbe: wrapped input service and redirected InputManagerGlobal.mIm");
            System.out.flush();
            return wrapper;
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: wrap input service FAIL " + t);
            return realBinder;
        }
    }
    static volatile boolean gSysfsPathGuardLogged = false;
    static void installSysfsNodeMonitorPathGuard(Object inputService) {
        try {
            Object monitor = getFieldRecursive(inputService, "mSysfsNodeMonitor");
            if (monitor == null) return;
            java.lang.reflect.Field nativeField = findFieldRecursive(monitor, "mNative");
            if (nativeField == null) return;
            nativeField.setAccessible(true);
            Object realNative = nativeField.get(monitor);
            if (realNative == null) return;
            Class<?> nativeIface = Class.forName("com.android.server.input.NativeInputManagerService");
            Object guardedNative = Proxy.newProxyInstance(nativeIface.getClassLoader(), new Class<?>[]{nativeIface}, (p, m, a) -> {
                try {
                    Object value = m.invoke(realNative, a);
                    if (m.getName().equals("getSysfsRootPath") && value instanceof String && ((String) value).isEmpty()) {
                        if (!gSysfsPathGuardLogged) {
                            gSysfsPathGuardLogged = true;
                            System.out.println("SystemServerProbe: empty input sysfs path treated as absent for guest device "
                                    + (a != null && a.length > 0 ? a[0] : "?"));
                        }
                        return null;
                    }
                    return value;
                } catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause(); }
            });
            nativeField.set(monitor, guardedNative);
            System.out.println("SystemServerProbe: guarded SysfsNodeMonitor against empty guest sysfs paths");
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: SysfsNodeMonitor guard unavailable " + t);
        }
    }
    static IBinder wrapWifiService(IBinder realBinder) {
        try {
            ClassLoader cl = Class.forName("android.net.wifi.WifiManager").getClassLoader();
            Class<?> iface = Class.forName("android.net.wifi.IWifiManager", true, cl);
            Class<?> stub = Class.forName("android.net.wifi.IWifiManager$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            final Object[] holder = new Object[1];
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{iface}, (p, m, a) -> {
                String name = m.getName();
                if (name.equals("asBinder")) return holder[0];
                if (name.equals("isWifiEnabled") || name.equals("getWifiEnabledState"))
                    return name.equals("isWifiEnabled") ? Boolean.valueOf(gGuestInternetEnabled) : Integer.valueOf(gGuestInternetEnabled ? 3 : 1);
                if (name.equals("setWifiEnabled")) {
                    boolean enabled = false;
                    if (a != null) for (Object arg : a) if (arg instanceof Boolean) { enabled = ((Boolean) arg).booleanValue(); break; }
                    gGuestInternetEnabled = enabled;
                    gFakeSettings.put("wifi_on", enabled ? "1" : "0");
                    gFakeSettings.put("mobile_data", enabled ? "1" : "0");
                    gFakeSettings.put("airplane_mode_on", enabled ? "0" : "1");
                    System.out.println("SystemServerProbe: guest Wi-Fi " + (enabled ? "enabled (host network bridge)" : "disabled"));
                    Class<?> rt = m.getReturnType();
                    if (rt == boolean.class || rt == Boolean.class) return Boolean.TRUE;
                    if (rt == int.class) return Integer.valueOf(0);
                    return null;
                }
                try { return m.invoke(real, a); }
                catch (java.lang.reflect.InvocationTargetException ite) {
                    Throwable c = ite.getCause();
                    if (c instanceof SecurityException && name.startsWith("setWifi")) {
                        System.out.println("SystemServerProbe: guest Wi-Fi setting accepted despite host privileged permission boundary: " + name);
                        return m.getReturnType() == boolean.class ? Boolean.TRUE : null;
                    }
                    throw c;
                }
            });
            IBinder wrapper = new IBinderWrapper((android.os.IInterface) proxy, desc);
            holder[0] = wrapper;
            System.out.println("SystemServerProbe: wrapped Wi-Fi service for host-network guest toggle");
            return wrapper;
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: wrap Wi-Fi service FAIL " + t);
            return realBinder;
        }
    }
    static IBinder wrapAccessibilityService(IBinder realBinder) {
        try {
            ClassLoader cl = Class.forName("android.view.accessibility.AccessibilityManager").getClassLoader();
            Class<?> iface = Class.forName("android.view.accessibility.IAccessibilityManager", true, cl);
            Class<?> stub = Class.forName("android.view.accessibility.IAccessibilityManager$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            final Object[] holder = new Object[1];
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{iface}, (p, m, a) -> {
                String name = m.getName();
                if (name.equals("setPictureInPictureActionReplacingConnection")) return null;
                if (name.equals("asBinder")) return holder[0];
                try {
                    return m.invoke(real, a);
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    Throwable c = ite.getCause();
                    String msg = c == null ? "" : String.valueOf(c.getMessage());
                    if (c instanceof SecurityException && (msg.contains("MODIFY_ACCESSIBILITY_DATA") || msg.contains("com.android.systemui"))) {
                        Class<?> rt = m.getReturnType();
                        if (rt == void.class) return null;
                        if (rt == boolean.class) return Boolean.FALSE;
                        if (rt == int.class) return Integer.valueOf(0);
                        if (rt == long.class) return Long.valueOf(0L);
                        return null;
                    }
                    throw c;
                }
            });
            IBinder wrapper = new IBinderWrapper((android.os.IInterface) proxy, desc);
            holder[0] = wrapper;
            // reset AccessibilityManager singleton so it picks up the wrapped local service
            try {
                Class<?> amCls = Class.forName("android.view.accessibility.AccessibilityManager");
                java.lang.reflect.Field si = amCls.getDeclaredField("sInstance");
                si.setAccessible(true);
                si.set(null, null);
            } catch (Throwable ig) { System.out.println("SystemServerProbe: accessibility sInstance reset skip " + ig); }
            System.out.println("SystemServerProbe: wrapped accessibility service");
            System.out.flush();
            return wrapper;
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: wrap accessibility FAIL " + t);
            t.printStackTrace(System.out);
            return realBinder;
        }
    }
    static IBinder wrapMediaSessionService(IBinder realBinder) {
        try {
            ClassLoader cl = Class.forName("android.media.session.MediaSessionManager").getClassLoader();
            Class<?> iface = Class.forName("android.media.session.ISessionManager", true, cl);
            Class<?> stub = Class.forName("android.media.session.ISessionManager$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            final Object[] holder = new Object[1];
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{iface}, (p, m, a) -> {
                String name = m.getName();
                if (name.equals("asBinder")) return holder[0];
                try {
                    return m.invoke(real, a);
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    Throwable c = ite.getCause();
                    String msg = c == null ? "" : String.valueOf(c.getMessage());
                    if ((c instanceof IllegalArgumentException || c instanceof SecurityException) &&
                        (msg.contains("packageName does not belong") || msg.contains("com.android.systemui") || msg.contains("does not match caller") || msg.contains("calling uid"))) {
                        Class<?> rt = m.getReturnType();
                        if (rt == void.class) return null;
                        if (rt == boolean.class) return Boolean.FALSE;
                        if (rt == int.class) return Integer.valueOf(0);
                        if (rt == long.class) return Long.valueOf(0L);
                        if (java.util.List.class.isAssignableFrom(rt)) return new java.util.ArrayList<>();
                        if (java.util.Map.class.isAssignableFrom(rt)) return new java.util.HashMap<>();
                        return null;
                    }
                    throw c;
                }
            });
            IBinder wrapper = new IBinderWrapper((android.os.IInterface) proxy, desc);
            holder[0] = wrapper;
            System.out.println("SystemServerProbe: wrapped media_session service");
            System.out.flush();
            return wrapper;
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: wrap media_session FAIL " + t);
            t.printStackTrace(System.out);
            return realBinder;
        }
    }
    static IBinder wrapColorDisplayService(IBinder realBinder) {
        try {
            ClassLoader cl = Class.forName("android.hardware.display.ColorDisplayManager").getClassLoader();
            Class<?> iface = Class.forName("android.hardware.display.IColorDisplayManager", true, cl);
            Class<?> stub = Class.forName("android.hardware.display.IColorDisplayManager$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            final Object[] holder = new Object[1];
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{iface}, (p, m, a) -> {
                if (m.getName().equals("asBinder")) return holder[0];
                try {
                    return m.invoke(real, a);
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    Throwable c = ite.getCause();
                    if (m.getName().equals("isDeviceColorManaged") && c instanceof SecurityException) {
                        System.out.println("SystemServerProbe: color_display isDeviceColorManaged denied; report unsupported display gamut to guest");
                        return Boolean.FALSE;
                    }
                    throw c;
                }
            });
            IBinder wrapper = new IBinderWrapper((android.os.IInterface) proxy, desc);
            holder[0] = wrapper;
            System.out.println("SystemServerProbe: wrapped color_display service");
            return wrapper;
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: wrap color_display FAIL " + t);
            return realBinder;
        }
    }
    static IBinder wrapShortcutService(IBinder realBinder) {
        try {
            ClassLoader cl = Class.forName("android.content.pm.ShortcutManager").getClassLoader();
            Class<?> iface = Class.forName("android.content.pm.IShortcutService", true, cl);
            Class<?> stub = Class.forName("android.content.pm.IShortcutService$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            final Object[] holder = new Object[1];
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{iface}, (p, m, a) -> {
                String name = m.getName();
                if (name.equals("asBinder")) return holder[0];
                if (name.equals("setDynamicShortcuts") || name.equals("addDynamicShortcuts")
                        || name.equals("updateShortcuts")) {
                    System.out.println("SystemServerProbe: ShortcutService " + name + " accepted for guest package");
                    return Boolean.TRUE;
                }
                try { return m.invoke(real, a); }
                catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause(); }
            });
            IBinder wrapper = new IBinderWrapper((android.os.IInterface) proxy, desc);
            holder[0] = wrapper;
            System.out.println("SystemServerProbe: wrapped shortcut service for guest package catalog");
            return wrapper;
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: wrap shortcut service FAIL " + t);
            return realBinder;
        }
    }
    static IBinder wrapMediaProjectionService(IBinder realBinder) {
        try {
            ClassLoader cl = Class.forName("android.media.projection.MediaProjectionManager").getClassLoader();
            Class<?> iface = Class.forName("android.media.projection.IMediaProjectionManager", true, cl);
            Class<?> stub = Class.forName("android.media.projection.IMediaProjectionManager$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            final Object[] holder = new Object[1];
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{iface}, (p, m, a) -> {
                String name = m.getName();
                if (name.equals("getActiveProjectionInfo")) return null;
                if (name.equals("hasProjectionPermission") && m.getReturnType() == boolean.class) return Boolean.TRUE;
                if (name.equals("addCallback")) return null;
                if (name.equals("asBinder")) return holder[0];
                try { return m.invoke(real, a); }
                catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause(); }
            });
            IBinder wrapper = new IBinderWrapper((android.os.IInterface) proxy, desc);
            holder[0] = wrapper;
            System.out.println("SystemServerProbe: wrapped media_projection service");
            System.out.flush();
            return wrapper;
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: wrap media_projection FAIL " + t);
            t.printStackTrace(System.out);
            return realBinder;
        }
    }
    static Object gWrappedActivityClientController;
    static Object wrapActivityClientController(Object real) {
        if (gWrappedActivityClientController != null) return gWrappedActivityClientController;
        try {
            Class<?> iface = Class.forName("android.app.IActivityClientController");
            ClassLoader cl = iface.getClassLoader();
            if (cl == null) cl = ClassLoader.getSystemClassLoader();
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{iface}, (p, m, a) -> {
                String n = m.getName();
                if (n.startsWith("activity") || n.startsWith("finish") || n.equals("moveActivityTaskToBack")
                        || n.equals("navigateUpTo") || n.equals("dismissKeyguard") || n.equals("enterPictureInPictureMode")
                        || n.equals("setPictureInPictureParams") || n.equals("overridePendingTransition")
                        || n.equals("overrideActivityTransition") || n.equals("convertToTranslucent")
                        || n.equals("convertFromTranslucent") || n.equals("setImmersive") || n.equals("isImmersive")
                        || n.equals("isTopOfTask") || n.equals("setRequestedOrientation") || n.equals("getRequestedOrientation")
                        || n.equals("setInheritShowWhenLocked") || n.equals("setAllowCrossUidActivitySwitchFromBelow")
                        || n.equals("reportActivityFullyDrawn") || n.equals("reportSizeConfigurations")
                        || n.equals("reportSplashScreenAttached") || n.equals("setActivityRecordInputSinkEnabled")
                        || n.equals("setForceSendResultForMediaProjection") || n.equals("setHandoffEnabled")
                        || n.equals("registerRemoteAnimations") || n.equals("releaseActivityInstance")) {
                    if (n.equals("finishActivity") || n.equals("finishActivityAffinity") || n.equals("finishSubActivity"))
                        requestGuestFinish("ActivityClient", n, a);
                    Class<?> rt = m.getReturnType();
                    if (rt == boolean.class) return Boolean.FALSE;
                    if (rt == int.class) return Integer.valueOf(0);
                    if (rt == long.class) return Long.valueOf(0L);
                    return null;
                }
                try { return m.invoke(real, a); }
                catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause(); }
                catch (Throwable t) { throw new java.lang.reflect.UndeclaredThrowableException(t); }
            });
            gWrappedActivityClientController = proxy;
            System.out.println("SystemServerProbe: wrapped IActivityClientController");
            return proxy;
        } catch (Throwable t) { System.out.println("SystemServerProbe: wrap IActivityClientController FAIL " + t); return real; }
    }
    static IBinder wrapActivityTaskService(IBinder realBinder) {
        try {
            ClassLoader cl = Class.forName("android.app.ActivityTaskManager").getClassLoader();
            Class<?> iface = Class.forName("android.app.IActivityTaskManager", true, cl);
            Class<?> stub = Class.forName("android.app.IActivityTaskManager$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            final Object[] holder = new Object[1];
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{iface}, (p, m, a) -> {
                String name = m.getName();
                if (name.startsWith("startActivit") && a != null) {
                    android.content.Intent in = null;
                    for (Object o : a) {
                        if (o instanceof android.content.Intent) { in = (android.content.Intent) o; break; }
                        if (o instanceof android.content.Intent[]) {
                            android.content.Intent[] arr = (android.content.Intent[]) o;
                            if (arr != null && arr.length > 0 && arr[0] != null) { in = arr[0]; break; }
                        }
                    }
                    if (in != null) {
                        System.out.println("SystemServerProbe: ATMS intercept " + name + " intent=" + in + " comp=" + in.getComponent());
                        boolean ok = launchGuestActivity(in.getComponent() != null ? in.getComponent().flattenToShortString() : null, in);
                        if (m.getReturnType() == int.class) return Integer.valueOf(ok ? 0 : -1);
                        if (m.getReturnType() == boolean.class) return Boolean.valueOf(ok);
                        if (m.getReturnType() == void.class) return null;
                    } else {
                        System.out.println("SystemServerProbe: ATMS intercept " + name + " (no intent)");
                        if (m.getReturnType() == int.class) return Integer.valueOf(0);
                        if (m.getReturnType() == boolean.class) return Boolean.FALSE;
                        if (m.getReturnType() == void.class) return null;
                    }
                }
                if (name.equals("getActivityClientController")) {
                    try {
                        Object r = m.invoke(real, a);
                        return r == null ? null : wrapActivityClientController(r);
                    } catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause(); }
                    catch (Throwable t) { throw new java.lang.reflect.UndeclaredThrowableException(t); }
                }
                if (name.equals("finishActivity") || name.equals("finishActivityAffinity")) {
                    System.out.println("SystemServerProbe: ATMS " + name + " (delegated)");
                }
                boolean log = name.contains("startActivity") || name.contains("startTask") || name.contains("attachApplication");
                if (log) {
                    String args = "";
                    try {
                        if (a != null) for (Object o : a) {
                            if (o instanceof android.content.Intent) { android.content.Intent in = (android.content.Intent) o; args += " intent=" + in.getComponent() + "/" + in.getAction(); }
                            else if (o instanceof String) args += " s=" + o;
                            else if (o instanceof Integer) args += " i=" + o;
                        }
                    } catch (Throwable ig) {}
                    System.out.println("SystemServerProbe: ATMS call " + name + args);
                }
                if (m.getReturnType() == int.class && name.contains("Permission") && (name.startsWith("check") || name.startsWith("Check"))) {
                    return Integer.valueOf(0);
                }
                if (name.equals("asBinder")) return holder[0];
                try {
                    Object r = m.invoke(real, a);
                    if (log) System.out.println("SystemServerProbe: ATMS " + name + " -> " + r);
                    return r;
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    Throwable c = ite.getCause();
                    if (log) { System.out.println("SystemServerProbe: ATMS " + name + " FAIL " + c); if (c != null) c.printStackTrace(System.out); }
                    throw c;
                }
            });
            IBinder wrapper = new IBinderWrapper((android.os.IInterface) proxy, desc);
            holder[0] = wrapper;
            System.out.println("SystemServerProbe: wrapped activity_task service with logging proxy");
            System.out.flush();
            return wrapper;
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: wrap activity_task FAIL " + t);
            t.printStackTrace(System.out);
            return realBinder;
        }
    }
    static IBinder wrapActivityService(IBinder realBinder) {
        try {
            ClassLoader cl = Class.forName("android.app.ActivityManager").getClassLoader();
            Class<?> iface = Class.forName("android.app.IActivityManager", true, cl);
            Class<?> stub = Class.forName("android.app.IActivityManager$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            final Object[] holder = new Object[1];
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{iface}, (p, m, a) -> {
                String name = m.getName();
                if (name.startsWith("startActivit") && a != null) {
                    android.content.Intent in = null;
                    for (Object o : a) {
                        if (o instanceof android.content.Intent) { in = (android.content.Intent) o; break; }
                        if (o instanceof android.content.Intent[]) {
                            android.content.Intent[] arr = (android.content.Intent[]) o;
                            if (arr != null && arr.length > 0 && arr[0] != null) { in = arr[0]; break; }
                        }
                    }
                    if (in != null) {
                        System.out.println("SystemServerProbe: AMS intercept " + name + " intent=" + in + " comp=" + in.getComponent());
                        boolean ok = launchGuestActivity(in.getComponent() != null ? in.getComponent().flattenToShortString() : null, in);
                        if (m.getReturnType() == int.class) return Integer.valueOf(ok ? 0 : -1);
                        if (m.getReturnType() == boolean.class) return Boolean.valueOf(ok);
                        if (m.getReturnType() == void.class) return null;
                    } else {
                        if (m.getReturnType() == int.class) return Integer.valueOf(0);
                        if (m.getReturnType() == boolean.class) return Boolean.FALSE;
                        if (m.getReturnType() == void.class) return null;
                    }
                }
                if (name.equals("finishActivity") || name.equals("finishActivityAffinity")) {
                    requestGuestFinish("AMS", name, a);
                    if (m.getReturnType() == boolean.class) return Boolean.TRUE;
                    if (m.getReturnType() == int.class) return Integer.valueOf(0);
                    if (m.getReturnType() == void.class) return null;
                }
                if (name.equals("startService") || name.equals("startForegroundService")
                        || name.equals("stopService") || name.equals("bindService")
                        || name.equals("bindServiceInstance") || name.equals("bindIsolatedService")) {
                    android.content.Intent serviceIntent = null;
                    if (a != null) for (Object arg : a)
                        if (arg instanceof android.content.Intent) { serviceIntent = (android.content.Intent) arg; break; }
                    if (isGuestWebViewRendererBind(name, a))
                        return bindGuestWebViewRendererOnHost(m, a);
                    boolean fromGuest = calledFromGuestApk();
                    android.content.ComponentName serviceComponent = guestServiceComponent(serviceIntent);
                    if (serviceComponent != null && fromGuest)
                        return dispatchGuestService(name, a, m.getReturnType());
                }
                if (name.equals("unbindService")) {
                    IBinder hostConnection = null;
                    Class<?>[] types = m.getParameterTypes();
                    if (a != null) for (int i = 0; i < Math.min(a.length, types.length); i++) {
                        if ("android.app.IServiceConnection".equals(types[i].getName())
                                && a[i] instanceof android.os.IInterface) {
                            hostConnection = ((android.os.IInterface) a[i]).asBinder();
                            break;
                        }
                    }
                    if (hostConnection != null && gHostWebViewConnections.remove(hostConnection)) {
                        try {
                            Object hostIam = hostActivityManager();
                            Object result = m.invoke(hostIam, a);
                            System.out.println("SystemServerProbe: WebView renderer unbound through host AMS result=" + result);
                            return result;
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            throw e.getCause() == null ? e : e.getCause();
                        }
                    }
                    Object unbound = dispatchGuestService(name, a, m.getReturnType());
                    if (unbound != null) return unbound;
                }
                if (m.getReturnType() == int.class && name.contains("Permission") && (name.startsWith("check") || name.startsWith("Check"))) {
                    return Integer.valueOf(0);
                }
                if (name.equals("asBinder")) return holder[0];
                if (name.equals("setActivityLocusContext")) return null;
                if (name.equals("refContentProvider")) {
                    System.out.println("SystemServerProbe: AMS refContentProvider(null connection) -> true");
                    return m.getReturnType() == boolean.class ? Boolean.TRUE : null;
                }
                if (name.equals("decContentProvider")) {
                    return m.getReturnType() == boolean.class ? Boolean.FALSE : null;
                }
                if (name.equals("getContentProvider")) {
                    String auth = "unknown";
                    if (a != null) {
                        if (a.length > 2 && a[2] instanceof String) auth = (String) a[2];
                        else for (Object o : a) { if (o instanceof String && !"android".equals(o)) { auth = (String) o; break; } }
                    }
                    Object h = makeGuestProviderHolder(auth);
                    if (h == null) {
                        synchronized (gFakeProviderLogged) {
                            if (gFakeProviderLogged.add(auth)) System.out.println("SystemServerProbe: fake provider fallback for " + auth);
                        }
                        h = makeFakeProviderHolder(auth);
                    }
                    if (h != null) return h;
                }
                try {
                    return m.invoke(real, a);
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    Throwable c = ite.getCause();
                    String msg = c == null ? "" : String.valueOf(c.getMessage());
                    if (name.equals("bindServiceInstance") && c instanceof SecurityException) {
                        int callingPackageIndex = -1;
                        String callerPackage = null;
                        if (a != null) {
                            for (int ai = a.length - 1; ai >= 0; ai--) {
                                if (a[ai] instanceof String) { callingPackageIndex = ai; callerPackage = (String) a[ai]; break; }
                            }
                        }
                        System.out.println("SystemServerProbe: AMS bindServiceInstance denied msg=" + msg + " callingPackage=" + callerPackage + " argCount=" + (a == null ? 0 : a.length));
                        if (!msg.contains("calling package not owned by calling UID") || callingPackageIndex < 0) throw c;
                        // Guest APKs are synthetic LoadedApks inside this app_process. Their
                        // declared package is not the package that owns the real Linux UID,
                        // so host AMS must see the actual broker app identity for an external
                        // service bind (not an invented guest package/UID pair).
                        boolean guestCaller = gGuestPkg != null && !gGuestPkg.isEmpty()
                                && gGuestPkg.equals(callerPackage);
                        String retryPackage = guestCaller ? "dev.silver.shell" : callerPackage;
                        int callerUid = hostPackageUid(retryPackage);
                        if (callerUid >= 0) {
                            int previousUid = android.os.Binder.getCallingUid();
                            try {
                                Object[] retryArgs = a.clone();
                                if (guestCaller) retryArgs[callingPackageIndex] = retryPackage;
                                VirtualUid.setUid(callerUid);
                                System.out.println("SystemServerProbe: AMS bindServiceInstance retry package="
                                        + callerPackage + " asHost=" + retryPackage + " uid=" + callerUid);
                                return m.invoke(real, retryArgs);
                            } catch (java.lang.reflect.InvocationTargetException retry) {
                                Throwable retryCause = retry.getCause();
                                throw retryCause != null ? retryCause : retry;
                            } finally {
                                VirtualUid.setUid(previousUid);
                            }
                        }
                    }
                    if (c instanceof SecurityException && name.equals("getContentProvider") && msg.contains("does not match caller")) {
                        try {
                            Object[] a2 = (Object[]) a.clone();
                            // getContentProvider(caller, callingPackage, name, userId, stable): caller uid is 1000 (system),
                            // so the framework uid check requires callingPackage "android" instead of the guest app package.
                            boolean replaced = false;
                            if (a2.length > 1 && a2[1] instanceof String) { a2[1] = "android"; replaced = true; }
                            if (!replaced) {
                                for (int ai = 0; ai < a2.length; ai++) {
                                    if (a2[ai] instanceof String && !"android".equals(a2[ai])) { a2[ai] = "android"; break; }
                                }
                            }
                            return m.invoke(real, a2);
                        } catch (java.lang.reflect.InvocationTargetException ite2) {
                            throw ite2.getCause();
                        }
                    }
                    throw c;
                }
            });
            IBinder wrapper = new IBinderWrapper((android.os.IInterface) proxy, desc);
            holder[0] = wrapper;
            System.out.println("SystemServerProbe: wrapped activity service with permissive checkPermission proxy");
            System.out.flush();
            return wrapper;
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: wrap activity FAIL " + t);
            t.printStackTrace(System.out);
            return realBinder;
        }
    }
    static IBinder wrapAppOpsService(IBinder realBinder) {
        try {
            ClassLoader cl = Class.forName("android.app.AppOpsManager").getClassLoader();
            Class<?> iface = Class.forName("com.android.internal.app.IAppOpsService", true, cl);
            Class<?> stub = Class.forName("com.android.internal.app.IAppOpsService$Stub", true, cl);
            String desc = (String) stub.getField("DESCRIPTOR").get(null);
            Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, realBinder);
            final Object[] holder = new Object[1];
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{iface}, (p, m, a) -> {
                if (m.getName().equals("checkPackage")) {
                    return Integer.valueOf(0);
                }
                if (m.getName().equals("asBinder")) {
                    return holder[0];
                }
                try {
                    return m.invoke(real, a);
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    throw ite.getCause();
                }
            });
            IBinder wrapper = new IBinderWrapper((android.os.IInterface) proxy, desc);
            holder[0] = wrapper;
            System.out.println("SystemServerProbe: wrapped appops service with checkPackage allow proxy");
            System.out.flush();
            return wrapper;
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: wrap appops FAIL " + t);
            t.printStackTrace(System.out);
            return realBinder;
        }
    }
    static int probeRssMb() {
        try {
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader("/proc/self/status"));
            String line; int kb = 0;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("VmRSS:")) {
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length >= 2) kb = Integer.parseInt(parts[1]);
                    break;
                }
            }
            br.close();
            return kb / 1024;
        } catch (Throwable t) { return 0; }
    }
    static void writeProbePid() {
        try {
            String data = System.getenv("ANDROID_DATA");
            if (data == null || data.isEmpty()) data = "/data/user/0/dev.silver.shell/files";
            java.io.File sfs = new java.io.File(data, "root/sfs");
            sfs.mkdirs();
            new java.io.File(sfs, "guest-ready").delete();
            java.io.FileOutputStream fos = new java.io.FileOutputStream(new java.io.File(sfs, "probe.pid"));
            fos.write(String.valueOf(android.os.Process.myPid()).getBytes());
            fos.close();
        } catch (Throwable t) {}
    }
    // Real system apps (Settings first of all) exit immediately unless the guest SettingsProvider
    // says the device/user is provisioned. Write the flags through the guest provider until they stick.
    static int gProvisionTries = 0;
    static boolean isProvisionKey(String k) {
        return "device_provisioned".equals(k) || "user_setup_complete".equals(k) || "user_provisioned".equals(k);
    }
    static void ensureProvisioned() {
        if (gProvisionTries > 20) return;
        gProvisionTries++;
        try {
            Object at = Class.forName("android.app.ActivityThread").getMethod("currentActivityThread").invoke(null);
            Object sysCtx = at == null ? null : at.getClass().getMethod("getSystemContext").invoke(at);
            android.content.ContentResolver cr = sysCtx == null ? null : ((android.content.Context) sysCtx).getContentResolver();
            if (cr == null) return;
            String[][] kv = {
                {"Global", "device_provisioned", "1"}, {"Secure", "device_provisioned", "1"},
                {"Secure", "user_setup_complete", "1"}, {"Global", "user_setup_complete", "1"},
                {"Secure", "user_provisioned", "1"},
            };
            StringBuilder sb = new StringBuilder();
            boolean ok = true;
            for (String[] e : kv) {
                Class<?> cls = Class.forName("android.provider.Settings$" + e[0]);
                boolean put = ((Boolean) cls.getMethod("putInt", android.content.ContentResolver.class, String.class, int.class)
                        .invoke(null, cr, e[1], Integer.valueOf(e[2]))).booleanValue();
                int v = ((Integer) cls.getMethod("getInt", android.content.ContentResolver.class, String.class, int.class)
                        .invoke(null, cr, e[1], Integer.valueOf(-1))).intValue();
                sb.append(e[0]).append('.').append(e[1]).append('=').append(v).append(put ? "" : "(putFAIL) ").append(' ');
                if (v != 1) ok = false;
            }
            // App-identity contexts may be routed to a different provider instance than the system
            // context: write the flags through a per-app context as well and read back what apps see.
            for (String pk : new String[]{"com.android.settings", "android"}) {
                try {
                    android.content.Context ac = ((android.content.Context) sysCtx).createPackageContext(pk, 0);
                    android.content.ContentResolver acr = ac.getContentResolver();
                    StringBuilder ab = new StringBuilder();
                    boolean aok = true;
                    for (String[] e : kv) {
                        Class<?> cls = Class.forName("android.provider.Settings$" + e[0]);
                        cls.getMethod("putInt", android.content.ContentResolver.class, String.class, int.class).invoke(null, acr, e[1], Integer.valueOf(1));
                        int v = ((Integer) cls.getMethod("getInt", android.content.ContentResolver.class, String.class, int.class).invoke(null, acr, e[1], Integer.valueOf(-1))).intValue();
                        ab.append(e[0].charAt(0)).append(e[0].charAt(1)).append('.').append(e[1].replace("_provisioned", "p").replace("_complete", "c")).append('=').append(v).append(' ');
                        if (v != 1) aok = false;
                    }
                    if (!aok) ok = false;
                    sb.append(" [").append(pk).append(": ").append(ab).append(']');
                } catch (Throwable tp) { sb.append(" [").append(pk).append(" FAIL ").append(tp).append(']'); }
            }
            // App contexts resolve settings through the fake provider map: force the flags there too
            // (SetupWizard in the guest writes 0 into them) and keep them at 1.
            for (String[] e : kv) if (isProvisionKey(e[1])) gFakeSettings.put(e[1], "1");
            if (ok) gProvisionTries = 100;
            System.out.println("SystemServerProbe: provision try=" + gProvisionTries + " ok=" + ok + " " + sb);
        } catch (Throwable t) { System.out.println("SystemServerProbe: provision FAIL " + t); }
    }
    static void markGuestReady() {
        try {
            String data = System.getenv("ANDROID_DATA");
            if (data == null || data.isEmpty()) data = "/data/user/0/dev.silver.shell/files";
            java.io.File sfs = new java.io.File(data, "root/sfs");
            sfs.mkdirs();
            java.io.FileOutputStream fos = new java.io.FileOutputStream(new java.io.File(sfs, "guest-ready"));
            fos.write("1".getBytes());
            fos.close();
            System.out.println("SystemServerProbe: guest-ready marker written");
            System.out.flush();
        } catch (Throwable t) {}
    }
    public static void main(String[] args) throws Exception {
        String libDir = System.getenv("NATIVE_LIB_DIR");
        System.out.println("SystemServerProbe: libDir=" + libDir);
        writeProbePid();
        try {
            Class<?> lc = Class.forName("libcore.io.Linux");
            java.lang.reflect.Method[] ms = lc.getDeclaredMethods();
            java.util.List<String> names = new java.util.ArrayList<>();
            for (java.lang.reflect.Method mm : ms) { if (mm.getName().toLowerCase().contains("pid")) names.add(mm.toString()); }
            System.out.println("SystemServerProbe: Linux pid methods=" + names);
        } catch (Throwable t) { System.out.println("SystemServerProbe: Linux methods probe FAIL " + t); }
        try {
            Class<?> oc = Class.forName("android.system.Os");
            java.lang.reflect.Method[] ms = oc.getDeclaredMethods();
            java.util.List<String> names = new java.util.ArrayList<>();
            for (java.lang.reflect.Method mm : ms) { if (mm.getName().toLowerCase().contains("pid")) names.add(mm.toString()); }
            System.out.println("SystemServerProbe: Os pid methods=" + names);
        } catch (Throwable t) { System.out.println("SystemServerProbe: Os methods probe FAIL " + t); }
        Thread.setDefaultUncaughtExceptionHandler((th, ex) -> {
            System.out.println("SystemServerProbe: UNCAUGHT in " + th.getName() + ": " + ex);
            StackTraceElement[] st = ex.getStackTrace();
            System.out.println("SystemServerProbe:   exStackLen=" + st.length + " thStackTop=" + (th.getStackTrace().length > 0 ? th.getStackTrace()[0] : "?"));
            StackTraceElement[] tst = th.getStackTrace();
            for (int ii = 0; ii < tst.length && ii < 25; ii++) System.out.println("SystemServerProbe:   th at " + tst[ii]);
            Throwable ccx = ex.getCause();
            for (int ci = 0; ccx != null && ci < 12; ci++) {
                System.out.println("SystemServerProbe:   uncaught cause" + ci + "=" + ccx);
                if (ccx.getCause() == null) {
                    StackTraceElement[] cst = ccx.getStackTrace();
                    for (int cj = 0; cj < cst.length && cj < 14; cj++) System.out.println("SystemServerProbe:     deep at " + cst[cj]);
                }
                ccx = ccx.getCause();
            }
            for (int ii = 0; ii < st.length && ii < 8; ii++) System.out.println("SystemServerProbe:   uncaught at " + st[ii]);
        });
        preloadApexServiceClassLoaders();
        Thread diag = new Thread(() -> {
            try { Thread.sleep(45000L); } catch (InterruptedException ie) { return; }
            System.out.println("SystemServerProbe: DIAG thread dump");
            System.out.flush();
            for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
                Thread th = e.getKey();
                if (th == Thread.currentThread()) continue;
                System.out.println("DIAG THREAD " + th.getName() + " state=" + th.getState());
                for (StackTraceElement ste : e.getValue()) System.out.println("DIAG     at " + ste);
            }
            System.out.flush();
        }, "ProbeDiag");
        diag.setDaemon(true);
        diag.start();
        if (libDir == null || libDir.isEmpty()) throw new RuntimeException("NATIVE_LIB_DIR missing");
        Class<?> sc = Class.forName("silver.stub.ActivityTaskManagerInternalStub");
        String stubLib = System.getenv("PROBE_STUB_LIB");
        if (stubLib == null || stubLib.isEmpty()) stubLib = libDir + "/libsilver_aosp_stubs.so";
        System.out.println("SystemServerProbe: stubLib=" + stubLib);
        sc.getMethod("loadLibrary", String.class).invoke(null, stubLib);
        sc.getMethod("nativeInstallSystemPropertiesHook").invoke(null);
        System.out.println("SystemServerProbe: installed SystemProperties.native_set hook");
        String[] libs = {
            "libdl_android.so",
            "libnativehelper.so",
            "libstatssocket.so",
            "libstatspull.so",
            "libadb_pairing_auth.so",
            "libadb_pairing_connection.so",
            "libadb_pairing_server.so",
            "libicuuc.so",
            "libicui18n.so",
            "libicu.so",
            "libandroidicu.so",
        };
        for (String lib : libs) System.load(libDir + "/" + lib);
        Class<?> nimsCls = Class.forName("com.android.server.input.NativeInputManagerService$NativeImpl");
        System.out.println("SystemServerProbe: preloaded NativeInputManagerService$NativeImpl fields=" + java.util.Arrays.toString(nimsCls.getDeclaredFields()));
        System.load("/system/lib64/libandroid_servers.so");
        System.out.println("SystemServerProbe: libandroid_servers loaded");
        try {
            sc.getMethod("nativeInstallSystemServerHooks").invoke(null);
            System.out.println("SystemServerProbe: installed SystemServer.startMemtrackProxyService noop hook after libandroid_servers");
            sc.getMethod("nativeInstallPowerManagerHooks").invoke(null);
            System.out.println("SystemServerProbe: installed PowerManagerService native hooks after libandroid_servers");
            sc.getMethod("nativeInstallBatteryStatsHooks").invoke(null);
            System.out.println("SystemServerProbe: installed BatteryStatsService native hooks after libandroid_servers");
            sc.getMethod("nativeInstallBinderHooks").invoke(null);
            System.out.println("SystemServerProbe: installed Binder.getCallingUid hook -> thread-local uid");
            System.out.println("SystemServerProbe: ids myUid=" + android.os.Process.myUid() + " callingUid=" + android.os.Binder.getCallingUid() + " myPid=" + android.os.Process.myPid() + " callingPid=" + android.os.Binder.getCallingPid());
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: install SystemServer hooks FAIL " + c);
        }

        Class<?> sm = Class.forName("android.os.ServiceManager");
        final Map<String, IBinder> local = new HashMap<>();
        gLocal = local;
        final Map<String, Object> localSvcs = new HashMap<>();
        Class<?> svcCls = Class.forName("android.os.Service");
        Class<?> metaCls = Class.forName("android.os.ServiceWithMetadata");
        Class<?> iface = Class.forName("android.os.IServiceManager");
        Method getService0 = sm.getMethod("getService", String.class);
        getService0.setAccessible(true);
        getService0.invoke(null, "activity");
        Field f = sm.getDeclaredField("sServiceManager");
        f.setAccessible(true);
        final Object hostSm = f.get(null);
        gHostServiceManager = hostSm;
        Object proxy = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, (p, m, a) -> {
            String n = m.getName();
            String key = (a != null && a.length > 0 && a[0] instanceof String) ? (String) a[0] : "";
            if (n.equals("addService")) {
                IBinder realB = (IBinder) a[1];
                if (key.equals("jobscheduler") && local.containsKey("jobscheduler")) {
                    System.out.println("SystemServerProbe: ignoring real addService(jobscheduler) (keep fake for in-process apps)");
                    try {
                        Field cacheF0 = sm.getDeclaredField("sCache");
                        cacheF0.setAccessible(true);
                        ((Map<?, ?>) cacheF0.get(null)).remove(key);
                    } catch (Throwable ignore) {}
                    return null;
                }
                IBinder b = realB;
                if (key.equals("activity")) gRealActivity = realB;
                if (key.equals("appops")) b = wrapAppOpsService(b);
                if (key.equals("user")) { markUserUnlocked(realB); }
                if (key.equals("activity")) b = wrapActivityService(b);
                if (key.equals("activity_task")) b = wrapActivityTaskService(b);
                if (key.equals("media_projection")) b = wrapMediaProjectionService(b);
                if (key.equals("accessibility")) b = wrapAccessibilityService(b);
                if (key.equals("notification")) b = wrapNotificationService(b);
                if (key.equals("color_display")) b = wrapColorDisplayService(b);
                if (key.equals("shortcut")) b = wrapShortcutService(b);
                if (key.equals("clipboard")) b = wrapClipboardService(b);
                if (key.equals("webviewupdate")) b = wrapWebViewUpdateService(b);
                if (key.equals("connectivity")) b = wrapConnectivityService(b);
                if (key.equals("input")) b = wrapInputService(b);
                if (key.equals("wifi")) b = wrapWifiService(b);
                if (key.equals("input")) {
                    // Install the virtual -1 keyboard device as early as possible (before the guest
                    // android.display thread tries KeyCharacterMap.load(-1) during boot).
                    final android.os.Handler kh0 = new android.os.Handler(android.os.Looper.getMainLooper());
                    kh0.postDelayed(new Runnable() {
                        int tries = 0;
                        @Override public void run() {
                            try { installVirtualKeyboardFix(); } catch (Throwable ig) {}
                            if (!gVirtualKeyboardFixed && tries++ < 40) kh0.postDelayed(this, 250L);
                        }
                    }, 100L);
                }
                if (key.equals("media_session")) b = wrapMediaSessionService(b);
                if (key.equals("package")) {
                    clearStaticField("android.app.ActivityThread", "sPackageManager");
                    patchCeDataInodes(realB);
                    b = wrapPackageService(realB);
                    refreshSystemPackageManager(b);
                    try {
                        Class<?> atCls = Class.forName("android.app.ActivityThread");
                        Object at = atCls.getMethod("currentActivityThread").invoke(null);
                        Object ctx = atCls.getMethod("getSystemContext").invoke(at);
                        indexGuestPackages((android.content.Context) ctx);
                        System.out.println("SystemServerProbe: guest package index loaded before package queries");
                    } catch (Throwable t) {
                        System.out.println("SystemServerProbe: early guest package index FAIL " + t);
                    }
                }
                local.put(key, b);
                try {
                    Field cacheF0 = sm.getDeclaredField("sCache");
                    cacheF0.setAccessible(true);
                    ((Map<?, ?>) cacheF0.get(null)).remove(key);
                } catch (Throwable ignore) {}
                Object svc = svcCls.getConstructor().newInstance();
                Object meta = metaCls.getConstructor().newInstance();
                metaCls.getField("service").set(meta, b);
                svcCls.getMethod("setAccessor", IBinder.class).invoke(svc, b);
                svcCls.getMethod("setServiceWithMetadata", metaCls).invoke(svc, meta);
                localSvcs.put(key, svc);
                System.out.println("SystemServerProbe: local addService(" + key + ") OK");
                if (key.equals("activity") || key.equals("activity_task")) {
                    resetServiceSingleton("android.app.ActivityManager", "IActivityManagerSingleton");
                    resetServiceSingleton("android.app.ActivityTaskManager", "IActivityTaskManagerSingleton");
                    resetServiceSingleton("android.app.ActivityClient", "INTERFACE_SINGLETON");
                }
                if (key.equals("package")) {
                    clearStaticField("android.app.ActivityThread", "sPackageManager");
                }
                if (key.equals("clipboard")) {
                    clearStaticField("android.content.ClipboardManager", "sService");
                }
                return null;
            }
            if (n.equals("isDeclared")) return Boolean.TRUE;
            if (n.equals("registerForNotifications") || n.equals("unregisterForNotifications")) return null;
            if (n.equals("getDeclaredInstances")) return new String[0];
            if (n.equals("getService2") || n.equals("checkService2")) {
                if (localSvcs.containsKey(key)) return localSvcs.get(key);
                if (key.equals("permissionmgr") || key.equals("permission_checker")) {
                    Object emptySvc = svcCls.getConstructor().newInstance();
                    Object emptyMeta = metaCls.getConstructor().newInstance();
                    metaCls.getField("service").set(emptyMeta, null);
                    svcCls.getMethod("setServiceWithMetadata", metaCls).invoke(emptySvc, emptyMeta);
                    return emptySvc;
                }
                return m.invoke(hostSm, a);
            }
            if (n.equals("getService") || n.equals("checkService")) {
                if (local.containsKey(key)) return local.get(key);
                if (key.equals("permissionmgr") || key.equals("permission_checker")) return null;
                return m.invoke(hostSm, a);
            }
            if (n.equals("listServices")) {
                String[] host = (String[]) m.invoke(hostSm, a);
                java.util.Set<String> merged = new java.util.TreeSet<>();
                if (host != null) merged.addAll(java.util.Arrays.asList(host));
                merged.addAll(local.keySet());
                return merged.toArray(new String[0]);
            }
            return m.invoke(hostSm, a);
        });
        f.set(null, proxy);
        Field cache = sm.getDeclaredField("sCache");
        cache.setAccessible(true);
        ((Map<?, ?>) cache.get(null)).clear();
        System.out.println("SystemServerProbe: local IServiceManager proxy installed");
        try {
            IBinder apexBinder = makeLocalDual("android.apex.IApexService");
            Method addSvc = sm.getMethod("addService", String.class, IBinder.class);
            addSvc.setAccessible(true);
            addSvc.invoke(null, "apexservice", apexBinder);
            sc.getMethod("nativeSetApexBinder", IBinder.class).invoke(null, apexBinder);
            sc.getMethod("nativeInstallHooks").invoke(null);
            System.out.println("SystemServerProbe: published fake apexservice + installed waitForServiceNative hook");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: fake apexservice FAIL " + c);
        }
        try {
            Class<?> lth = Class.forName("android.util.Log$TerribleFailureHandler");
            Object handler = Proxy.newProxyInstance(lth.getClassLoader(), new Class<?>[]{lth}, (p, m, a) -> {
                System.out.println("SystemServerProbe: WTF handler called: " + (a != null && a.length > 0 ? a[0] : "?") + (a != null && a.length > 1 ? " : " + a[1] : ""));
                if (a != null && a.length > 1 && a[1] instanceof Throwable) {
                    Throwable wt = (Throwable) a[1];
                    Throwable wc = wt.getCause();
                    int wl = 0;
                    while (wt != null && wl < 5) {
                        System.out.println("SystemServerProbe:   wtf throwable" + wl + "=" + wt);
                        StackTraceElement[] ws = wt.getStackTrace();
                        for (int wi = 0; wi < ws.length && wi < (wl == 0 ? 6 : 70); wi++) System.out.println("SystemServerProbe:   wtf at " + ws[wi]);
                        wt = wt.getCause();
                        wl++;
                    }
                }
                return null;
            });
            Class<?> logCls = Class.forName("android.util.Log");
            logCls.getMethod("setWtfHandler", lth).invoke(null, handler);
            System.out.println("SystemServerProbe: installed non-fatal Log.wtf handler");
        try {
            IBinder idmapBinder = makeLocalDual("android.os.IIdmap2");
            Method addSvcIdmap = sm.getMethod("addService", String.class, IBinder.class);
            addSvcIdmap.setAccessible(true);
            addSvcIdmap.invoke(null, "idmap", idmapBinder);
            System.out.println("SystemServerProbe: published fake idmap service");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: fake idmap FAIL " + c);
        }
        try {
            IBinder healthBinder = makeLocalDual("android.hardware.health.IHealth");
            Method addSvcHealth = sm.getMethod("addService", String.class, IBinder.class);
            addSvcHealth.setAccessible(true);
            addSvcHealth.invoke(null, "android.hardware.health.IHealth/default", healthBinder);
            sc.getMethod("nativeSetHealthBinder", IBinder.class).invoke(null, healthBinder);
            System.out.println("SystemServerProbe: published fake AIDL IHealth/default + installed waitForService hook");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: fake health FAIL " + c);
        }
        try {
            IBinder netmgmtBinder = makeLocalDual("android.os.INetworkManagementService");
            Method addSvcNet = sm.getMethod("addService", String.class, IBinder.class);
            addSvcNet.setAccessible(true);
            addSvcNet.invoke(null, "network_management", netmgmtBinder);
            System.out.println("SystemServerProbe: published fake network_management service");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: fake network_management FAIL " + c);
        }
        try {
            ClassLoader connLoader = gApexLoaders.get("/apex/com.android.tethering/javalib/service-connectivity.jar");
            if (connLoader == null) connLoader = SystemServerProbe.class.getClassLoader();
            Class<?> tetherIface = Class.forName("android.net.ITetheringConnector", true, connLoader);
            IBinder tetherBinder = makeLocalDual(tetherIface, tetherIface.getName());
            Method addSvcTether = sm.getMethod("addService", String.class, IBinder.class);
            addSvcTether.setAccessible(true);
            addSvcTether.invoke(null, "tethering", tetherBinder);
            System.out.println("SystemServerProbe: published fake tethering service (unsupported; no guest hotspot interface)");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: fake tethering FAIL " + c);
        }
        try {
            ClassLoader connLoader = gApexLoaders.get("/apex/com.android.tethering/javalib/service-connectivity.jar");
            if (connLoader == null) connLoader = SystemServerProbe.class.getClassLoader();
            Class<?> dnsIface = Class.forName("android.net.connectivity.android.net.IDnsResolver", true, connLoader);
            IBinder dnsresolverBinder = makeLocalDual(dnsIface, dnsIface.getName());
            Method addSvcDns = sm.getMethod("addService", String.class, IBinder.class);
            addSvcDns.setAccessible(true);
            addSvcDns.invoke(null, "dnsresolver", dnsresolverBinder);
            System.out.println("SystemServerProbe: published fake dnsresolver service ifaceLoader=" + dnsIface.getClassLoader());
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: fake dnsresolver FAIL " + c);
        }
        try {
            IBinder telecomBinder = makeLocalDual("com.android.internal.telecom.ITelecomService");
            Method addSvcTelecom = sm.getMethod("addService", String.class, IBinder.class);
            addSvcTelecom.setAccessible(true);
            addSvcTelecom.invoke(null, "telecom", telecomBinder);
            System.out.println("SystemServerProbe: published fake telecom service");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: fake telecom FAIL " + c);
        }
        try {
            IBinder isubBinder = makeLocalDual("com.android.internal.telephony.ISub");
            Method addSvcIsub = sm.getMethod("addService", String.class, IBinder.class);
            addSvcIsub.setAccessible(true);
            addSvcIsub.invoke(null, "isub", isubBinder);
            System.out.println("SystemServerProbe: published fake isub service");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: fake isub FAIL " + c);
        }
        try {
            IBinder netdBinder = makeLocalDual("android.net.INetd");
            Method addSvcNetd = sm.getMethod("addService", String.class, IBinder.class);
            addSvcNetd.setAccessible(true);
            addSvcNetd.invoke(null, "netd", netdBinder);
            System.out.println("SystemServerProbe: published fake netd service");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: fake netd FAIL " + c);
        }
        try {
            IBinder voldBinder = makeLocalDual("android.os.IVold");
            Method addSvcVold = sm.getMethod("addService", String.class, IBinder.class);
            addSvcVold.setAccessible(true);
            addSvcVold.invoke(null, "vold", voldBinder);
            sc.getMethod("nativeSetVoldBinder", IBinder.class).invoke(null, voldBinder);
            System.out.println("SystemServerProbe: published fake vold service + waitForService hook");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: fake vold FAIL " + c);
        }
        try {
            IBinder jobBinder = makeLocalDual("android.app.job.IJobScheduler");
            Method addSvcJob = sm.getMethod("addService", String.class, IBinder.class);
            addSvcJob.setAccessible(true);
            addSvcJob.invoke(null, "jobscheduler", jobBinder);
            System.out.println("SystemServerProbe: published fake jobscheduler service");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: fake jobscheduler FAIL " + c);
        }
        String[][] fakeTelephony = {
            {"phone", "com.android.internal.telephony.ITelephony"},
            {"telephony.registry", "com.android.internal.telephony.ITelephonyRegistry"},
            {"carrier_config", "com.android.internal.telephony.ICarrierConfigLoader"},
            {"usb", "android.hardware.usb.IUsbManager"},
            {"iphonesubinfo", "com.android.internal.telephony.IPhoneSubInfo"},
            {"simphonebook", "com.android.internal.telephony.ISimPhoneBook"},
            {"isms", "com.android.telephony.ISms"},
            {"euicc", "android.telephony.euicc.IEuiccController"},
        };
        for (String[] ft : fakeTelephony) {
            try {
                IBinder tb = makeLocalDual(ft[1]);
                Method addSvcT = sm.getMethod("addService", String.class, IBinder.class);
                addSvcT.setAccessible(true);
                addSvcT.invoke(null, ft[0], tb);
                System.out.println("SystemServerProbe: published fake " + ft[0] + " service");
            } catch (Throwable t) {
                Throwable c = t.getCause() != null ? t.getCause() : t;
                System.out.println("SystemServerProbe: fake " + ft[0] + " FAIL " + c);
            }
        }
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: install WTF handler FAIL " + t);
        }
        Thread fakeDisplayThread = new Thread(() -> {
            try {
                Class<?> lsCls = Class.forName("com.android.server.LocalServices");
                java.lang.reflect.Method getSvc = lsCls.getMethod("getService", Class.class);
                Class<?> dmiCls = Class.forName("android.hardware.display.DisplayManagerInternal");
                Class<?> dmsCls = Class.forName("com.android.server.display.DisplayManagerService");
                Class<?> ldCls = Class.forName("com.android.server.display.LogicalDisplay");
                Object unsafe = null;
                try {
                    Class<?> uCls = Class.forName("sun.misc.Unsafe");
                    java.lang.reflect.Field uf = uCls.getDeclaredField("theUnsafe");
                    uf.setAccessible(true);
                    unsafe = uf.get(null);
                } catch (Throwable t) {
                    System.out.println("SystemServerProbe: Unsafe lookup FAIL " + t);
                }
                for (int i = 0; i < 200; i++) {
                    Object dmi = getSvc.invoke(null, dmiCls);
                    if (dmi != null) {
                        Object dms = null;
                        for (Class<?> c = dmi.getClass(); c != null && dms == null; c = c.getSuperclass()) {
                            for (java.lang.reflect.Field fld : c.getDeclaredFields()) {
                                if (fld.getType() == dmsCls) {
                                    fld.setAccessible(true);
                                    dms = fld.get(dmi);
                                    break;
                                }
                            }
                        }
                        gDms = dms;
                        System.out.println("SystemServerProbe: FakeDisplay thread DMI=" + dmi + " DMS=" + dms);
                        if (dms != null && unsafe != null) {
                            Object mapper = null;
                            try {
                                java.lang.reflect.Field mf = dmsCls.getDeclaredField("mLogicalDisplayMapper");
                                mf.setAccessible(true);
                                mapper = mf.get(dms);
                            } catch (Throwable t) { System.out.println("SystemServerProbe: mapper field FAIL " + t); }
                            Object ld = null;
                            try {
                                ld = unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, ldCls);
                                java.lang.reflect.Field ef = ldCls.getDeclaredField("mIsEnabled");
                                ef.setAccessible(true);
                                ef.setBoolean(ld, true);
                                java.lang.reflect.Field dif = ldCls.getDeclaredField("mDisplayId");
                                dif.setAccessible(true);
                                dif.setInt(ld, 0);
                                Class<?> diCls = Class.forName("android.view.DisplayInfo");
                                Object info = diCls.getConstructor().newInstance();
                                Class<?> modeCls = Class.forName("android.view.Display$Mode");
                                java.lang.reflect.Constructor<?> modeCtor = modeCls.getDeclaredConstructor(int.class, int.class, int.class, float.class);
                                modeCtor.setAccessible(true);
                                Object mode = modeCtor.newInstance(1, 1240, 2772, 60.0f);
                                Object modes = Array.newInstance(modeCls, 1);
                                Array.set(modes, 0, mode);
                                setFieldInt(info, "displayId", 0);
                                setFieldInt(info, "logicalWidth", 1240);
                                setFieldInt(info, "logicalHeight", 2772);
                                setFieldInt(info, "appWidth", 1240);
                                setFieldInt(info, "appHeight", 2772);
                                setFieldInt(info, "smallestNominalAppWidth", 1240);
                                setFieldInt(info, "smallestNominalAppHeight", 2772);
                                setFieldInt(info, "largestNominalAppWidth", 1240);
                                setFieldInt(info, "largestNominalAppHeight", 2772);
                                setFieldInt(info, "logicalDensityDpi", 480);
                                setFieldFloat(info, "physicalXDpi", 440.0f);
                                setFieldFloat(info, "physicalYDpi", 440.0f);
                                setFieldInt(info, "rotation", 0);
                                setFieldInt(info, "modeId", 1);
                                setFieldInt(info, "defaultModeId", 1);
                                setFieldInt(info, "colorMode", 0);
                                setFieldInt(info, "supportedColorModes", 0);
                                setFieldInt(info, "layerStack", 0);
                                setFieldInt(info, "flags", 0);
                                setFieldInt(info, "type", 1);
                                setFieldInt(info, "state", 2);
                                setFieldInt(info, "ownerUid", 1000);
                                setFieldInt(info, "displayGroupId", 0);
                                setFieldInt(info, "removeMode", 0);
                                setFieldInt(info, "installOrientation", 0);
                                setFieldBool(info, "canHostTasks", true);
                                setFieldBool(info, "minimalPostProcessingSupported", false);
                                setFieldFloat(info, "hdrSdrRatio", 1.0f);
                                setFieldFloat(info, "brightnessDefault", 0.5f);
                                setFieldFloat(info, "brightnessMinimum", 0.0f);
                                setFieldFloat(info, "brightnessMaximum", 1.0f);
                                java.lang.reflect.Field sf = diCls.getDeclaredField("supportedModes");
                                sf.setAccessible(true); sf.set(info, modes);
                                java.lang.reflect.Field asf = diCls.getDeclaredField("appsSupportedModes");
                                asf.setAccessible(true); asf.set(info, modes);
                                java.lang.reflect.Field scf = diCls.getDeclaredField("supportedColorModes");
                                scf.setAccessible(true); scf.set(info, new int[]{0});
                                try {
                                    Class<?> daCls = Class.forName("android.view.DisplayAddress$Physical");
                                    java.lang.reflect.Constructor<?> daCtor = daCls.getDeclaredConstructor(long.class);
                                    daCtor.setAccessible(true);
                                    Object addr = daCtor.newInstance(1L);
                                    setField(info, "address", addr);
                                } catch (Throwable ta) { System.out.println("SystemServerProbe: fake display address FAIL " + ta); }
                                setField(info, "name", "Built-in Screen");
                                setField(info, "uniqueId", "local:0");
                                setField(info, "ownerPackageName", "android");
                                Class<?> dipCls = Class.forName("com.android.server.display.DisplayInfoProxy");
                                java.lang.reflect.Constructor<?> dipCtor = dipCls.getDeclaredConstructor(diCls);
                                dipCtor.setAccessible(true);
                                System.out.println("SystemServerProbe: fake display info before proxy=" + info);
                                gFakeInfo = info;
                                try {
                                    Object good = diCls.getConstructor().newInstance();
                                    diCls.getMethod("copyFrom", diCls).invoke(good, info);
                                    gGoodInfo = good;
                                } catch (Throwable tg) { System.out.println("SystemServerProbe: good info copy FAIL " + tg); }
                                Object dip = dipCtor.newInstance(info);
                                setField(ld, "mInfo", dip);
                                System.out.println("SystemServerProbe: fake display proxy.get=" + dipCls.getMethod("get").invoke(dip));
                                setField(ld, "mBaseDisplayInfo", info);
                                setField(ld, "mOverrideDisplayInfo", info);
                                setFieldInt(ld, "mDisplayOffsetX", 0);
                                setFieldInt(ld, "mDisplayOffsetY", 0);
                                Class<?> froCls = Class.forName("android.view.DisplayEventReceiver$FrameRateOverride");
                                setField(ld, "mFrameRateOverrides", Array.newInstance(froCls, 0));
                                setField(ld, "mUserDisabledHdrTypes", new int[0]);
                                setField(ld, "mPendingFrameRateOverrideUids", new android.util.ArraySet<Object>());
                                setField(ld, "mTempFrameRateOverride", new android.util.SparseArray<Object>());
                                setField(ld, "mThermalRefreshRateThrottling", new android.util.SparseArray<Object>());
                                setField(ld, "mDisplayPosition", new android.graphics.Point(0, 0));
                                setField(ld, "mTempLayerStackRect", new android.graphics.Rect(0, 0, 1240, 2772));
                                setField(ld, "mTempDisplayRect", new android.graphics.Rect(0, 0, 1240, 2772));
                                setFieldInt(ld, "mLayerStack", 0);
                                setFieldBool(ld, "mHasContent", true);
                                setFieldBool(ld, "mCanHostTasks", true);
                                setFieldInt(ld, "mDevicePosition", 0);
                                setFieldInt(ld, "mLeadDisplayId", -1);
                                gFakeLd = ld;
                                try {
                                    Class<?> ddiCls = Class.forName("com.android.server.display.DisplayDeviceInfo");
                                    Object ddi = ddiCls.getConstructor().newInstance();
                                    setField(ddi, "name", "Built-in Screen");
                                    setField(ddi, "uniqueId", "local:0");
                                    setFieldInt(ddi, "width", 1240); setFieldInt(ddi, "height", 2772);
                                    setFieldInt(ddi, "densityDpi", 480);
                                    setFieldFloat(ddi, "xDpi", 440.0f); setFieldFloat(ddi, "yDpi", 440.0f);
                                    setFieldInt(ddi, "modeId", 1); setFieldInt(ddi, "defaultModeId", 1);
                                    setFieldFloat(ddi, "renderFrameRate", 60.0f);
                                    setFieldInt(ddi, "type", 1); setFieldInt(ddi, "state", 2);
                                    setFieldInt(ddi, "colorMode", 0);
                                    setField(ddi, "supportedColorModes", new int[]{0});
                                    setField(ddi, "supportedModes", modes);
                                    setField(ddi, "address", Class.forName("android.view.DisplayAddress").getMethod("fromPhysicalDisplayId", long.class).invoke(null, 1L));
                                    setFieldLong(ddi, "presentationDeadlineNanos", 16666666L);
                                    Class<?> atCls = Class.forName("android.app.ActivityThread");
                                    Object at = atCls.getMethod("currentActivityThread").invoke(null);
                                    Object ctx = atCls.getMethod("getSystemContext").invoke(at);
                                    Class<?> flagsCls = Class.forName("com.android.server.display.feature.DisplayManagerFlags");
                                    Object flags = flagsCls.getConstructor().newInstance();
                                    Class<?> ddcCls = Class.forName("com.android.server.display.DisplayDeviceConfig");
                                    Object cfg = ddcCls.getMethod("create", android.content.Context.class, boolean.class, flagsCls).invoke(null, ctx, false, flags);
                                    Class<?> fddCls = Class.forName("silver.stub.FakeDisplayDevice");
                                    java.lang.reflect.Constructor<?> fddCtor = fddCls.getConstructor(android.content.Context.class, IBinder.class, ddiCls, ddcCls);
                                    Object dev = fddCtor.newInstance(ctx, new android.os.Binder(), ddi, cfg);
                                    setField(ld, "mPrimaryDisplayDevice", dev);
                                    setField(ld, "mPrimaryDisplayDeviceInfo", ddi);
                                    gFakeDev = dev;
                                    gFakeDdi = ddi;
                                    System.out.println("SystemServerProbe: injected fake DisplayDevice into LogicalDisplay");
                                } catch (Throwable td) { System.out.println("SystemServerProbe: fake DisplayDevice FAIL " + td); }
                            } catch (Throwable t) { System.out.println("SystemServerProbe: allocate LogicalDisplay FAIL " + t); }
                            if (mapper != null && ld != null) {
                                try {
                                    java.lang.reflect.Field sf = mapper.getClass().getDeclaredField("mLogicalDisplays");
                                    sf.setAccessible(true);
                                    android.util.SparseArray<Object> displays = (android.util.SparseArray<Object>) sf.get(mapper);
                                    synchronized (dms) { }
                                    java.lang.reflect.Field syncF = dmsCls.getDeclaredField("mSyncRoot");
                                    syncF.setAccessible(true);
                                    Object sync = syncF.get(dms);
                                    synchronized (sync) {
                                        displays.put(0, ld);
                                        sync.notifyAll();
                                    }
                                    System.out.println("SystemServerProbe: injected fake LogicalDisplay id0 into mapper, displays.size=" + displays.size());
                                } catch (Throwable t) { System.out.println("SystemServerProbe: inject display FAIL " + t); }
                            }
                        }
                        return;
                    }
                    Thread.sleep(50);
                }
                System.out.println("SystemServerProbe: FakeDisplay thread timed out waiting for DMI");
            } catch (Throwable t) {
                System.out.println("SystemServerProbe: FakeDisplay thread FAIL " + t);
            }
        }, "FakeDisplayInjector");
        fakeDisplayThread.setDaemon(true);
        fakeDisplayThread.start();
        Thread fontFixer = new Thread(() -> {
            try {
                for (int i = 0; i < 800; i++) {
                    Thread.sleep(100L);
                    try {
                        Class<?> fmiCls = Class.forName("com.android.server.graphics.fonts.FontManagerInternal");
                        Class<?> lsCls = Class.forName("com.android.server.LocalServices");
                        Object fmi = lsCls.getMethod("getService", Class.class).invoke(null, fmiCls);
                        if (fmi != null) {
                            java.lang.reflect.Field outer = fmi.getClass().getDeclaredField("this$0");
                            outer.setAccessible(true);
                            Object lc = outer.get(fmi);
                            java.lang.reflect.Field futF = lc.getClass().getDeclaredField("mServiceStarted");
                            futF.setAccessible(true);
                            java.util.concurrent.CompletableFuture fut = (java.util.concurrent.CompletableFuture) futF.get(lc);
                            if (fut != null && !fut.isDone()) {
                                Thread.sleep(1500L);
                                if (!fut.isDone()) {
                                    fut.complete(null);
                                    System.out.println("SystemServerProbe: completed FontManagerService mServiceStarted future");
                                }
                            }
                            return;
                        }
                    } catch (Throwable ignore) { }
                }
            } catch (Throwable t) { System.out.println("SystemServerProbe: fontFixer FAIL " + t); }
        }, "FontFutureFixer");
        fontFixer.setDaemon(true);
        fontFixer.start();
        try {
            java.io.File dbDir = new java.io.File(System.getenv("ANDROID_DATA") + "/system_databases");
            dbDir.mkdirs();
            Class<?> atCls2 = Class.forName("android.app.ActivityThread");
            Object at2 = atCls2.getMethod("currentActivityThread").invoke(null);
            Object sysCtx2 = atCls2.getMethod("getSystemContext").invoke(at2);
            java.lang.reflect.Field dbDirF = Class.forName("android.app.ContextImpl").getDeclaredField("mDatabasesDir");
            dbDirF.setAccessible(true);
            dbDirF.set(sysCtx2, dbDir);
            System.out.println("SystemServerProbe: redirected systemContext databases dir to " + dbDir);
        } catch (Throwable td) { System.out.println("SystemServerProbe: redirect databases dir FAIL " + td); }
        try {
            java.io.File fakeFrp = new java.io.File(System.getenv("ANDROID_DATA") + "/fake_frp");
            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(fakeFrp, "rw");
            if (raf.length() < 102400L) raf.setLength(102400L);
            raf.close();
            System.out.println("SystemServerProbe: prepared fake_frp size=" + fakeFrp.length() + " path=" + fakeFrp.getAbsolutePath());
        } catch (Throwable tf) { System.out.println("SystemServerProbe: prepare fake_frp FAIL " + tf); }
        try {
            Class<?> tfCls = Class.forName("android.graphics.Typeface");
            try { tfCls.getMethod("init").invoke(null); } catch (Throwable ig) {}
            Class<?> sfCls = Class.forName("android.graphics.fonts.SystemFonts");
            Object cfg = sfCls.getMethod("getSystemPreinstalledFontConfigFromLegacyXml").invoke(null);
            java.util.List fams = (java.util.List) cfg.getClass().getMethod("getFontFamilies").invoke(cfg);
            Object fb = sfCls.getMethod("buildSystemFallback", cfg.getClass()).invoke(null, cfg);
            Object tfm = sfCls.getMethod("buildSystemTypefaces", cfg.getClass(), java.util.Map.class).invoke(null, cfg, fb);
            System.out.println("SystemServerProbe: legacy fontCfg fams=" + (fams == null ? -1 : fams.size()) + " fb=" + (fb instanceof java.util.Map ? ((java.util.Map) fb).size() : fb) + " tfm=" + (tfm instanceof java.util.Map ? ((java.util.Map) tfm).size() : tfm));
            if (tfm instanceof java.util.Map && ((java.util.Map) tfm).size() > 0) {
                java.lang.reflect.Method setMap = tfCls.getMethod("setSystemFontMap", java.util.Map.class);
                setMap.invoke(null, tfm);
                java.lang.reflect.Field mapF = tfCls.getDeclaredField("sSystemFontMap");
                mapF.setAccessible(true);
                Object fmap = mapF.get(null);
                System.out.println("SystemServerProbe: loaded legacy system font map size=" + (fmap instanceof java.util.Map ? ((java.util.Map) fmap).size() : fmap));
            }
        } catch (Throwable tf) {
            Throwable c = (tf instanceof java.lang.reflect.InvocationTargetException && tf.getCause() != null) ? tf.getCause() : tf;
            System.out.println("SystemServerProbe: legacy font map FAIL " + c);
            StackTraceElement[] fst = c.getStackTrace();
            for (int fi = 0; fi < fst.length && fi < 8; fi++) System.out.println("SystemServerProbe:   font at " + fst[fi]);
        }
        System.out.flush();
        replaceZygoteProcess();
        try {
            Class.forName("silver.stub.FakeDisplayDevice");
            System.out.println("SystemServerProbe: local_bootstrap FakeDisplayDevice present");
        } catch (Throwable tb) {
            System.out.println("SystemServerProbe: local_bootstrap FakeDisplayDevice MISSING " + tb);
        }
        startAlarmMonitor();
        startBootCompleter();
        try {
            // SystemServer in-process did not go through ActivityThread.systemMain(), so
            // ActivityThread.sMainThreadHandler is null. SharedPreferences commit listeners
            // (LauncherPrefs/ModelDbController on launcher-loader) dereference it.
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            java.lang.reflect.Field hf = atCls.getDeclaredField("sMainThreadHandler");
            hf.setAccessible(true);
            if (hf.get(null) == null) {
                hf.set(null, new android.os.Handler(android.os.Looper.getMainLooper()));
                System.out.println("SystemServerProbe: installed ActivityThread.sMainThreadHandler");
            } else {
                System.out.println("SystemServerProbe: ActivityThread.sMainThreadHandler already set");
            }
        } catch (Throwable th) {
            System.out.println("SystemServerProbe: install ActivityThread.sMainThreadHandler FAIL " + th);
        }
        scheduleFrameworkApplicationFixer();
        scheduleVirtualKeyboardFixer();
        System.out.println("SystemServerProbe: invoking real SystemServer.main");
        System.out.flush();
        Class<?> ss = Class.forName("com.android.server.SystemServer");
        try {
            ss.getMethod("main", String[].class).invoke(null, (Object) new String[0]);
            System.out.println("SystemServerProbe: SystemServer.main returned");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: SystemServer.main FAIL " + c);
            for (StackTraceElement e : c.getStackTrace()) System.out.println("SystemServerProbe:   at " + e);
            Throwable cc = c.getCause(); int lvl = 1;
            while (cc != null && lvl < 5) {
                System.out.println("SystemServerProbe:   cause" + lvl + "=" + cc);
                for (Throwable sup : cc.getSuppressed()) System.out.println("SystemServerProbe:     suppressed=" + sup);
                StackTraceElement[] st = cc.getStackTrace();
                for (int i = 0; i < st.length && i < 6; i++) System.out.println("SystemServerProbe:     at " + st[i]);
                cc = cc.getCause(); lvl++;
            }
            System.out.println("SystemServerProbe: resuming main looper to keep guest OS alive");
            System.out.flush();
            try {
                android.os.Looper mainL = android.os.Looper.getMainLooper();
                if (mainL != null) {
                    for (int resume = 0; resume < 100000; resume++) {
                        try {
                            android.os.Looper.loop();
                            System.out.println("SystemServerProbe: resumed main looper returned");
                            break;
                        } catch (Throwable t2) {
                            System.out.println("SystemServerProbe: resumed main looper caught " + t2);
                            StackTraceElement[] st2 = t2.getStackTrace();
                            for (int i = 0; i < st2.length && i < 8; i++) System.out.println("SystemServerProbe:   at " + st2[i]);
                            System.out.flush();
                        }
                    }
                }
            } catch (Throwable tr) { System.out.println("SystemServerProbe: resume main looper FAIL " + tr); }
        }
        System.out.flush();
        while (true) { try { Thread.sleep(60000L); } catch (Throwable ig) {} }
    }
}
