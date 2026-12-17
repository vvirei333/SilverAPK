import android.content.Context;
import android.os.Binder;
import android.os.IBinder;
import android.os.Looper;
import java.lang.reflect.*;
import java.util.HashMap;
import java.util.Map;

public class LocalBootstrapProbe {
    static Object makeFakeContentProviderHolder(String providerName) throws Exception {
        final Binder binder = new Binder();
        Class<?> icpCls = Class.forName("android.content.IContentProvider");
        Object fakeProvider = Proxy.newProxyInstance(icpCls.getClassLoader(), new Class<?>[]{icpCls}, (p, m, a) -> {
            String n = m.getName();
            if (m.getDeclaringClass() == Object.class) {
                if (n.equals("toString")) return "LocalFakeContentProvider";
                if (n.equals("hashCode")) return System.identityHashCode(p);
                if (n.equals("equals")) return p == a[0];
            }
            if (n.equals("asBinder")) return binder;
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
            return null;
        });
        Class<?> piCls = Class.forName("android.content.pm.ProviderInfo");
        Object pi = piCls.getConstructor().newInstance();
        piCls.getField("authority").set(pi, providerName);
        piCls.getField("name").set(pi, "silver.local.FakeProvider");
        piCls.getField("packageName").set(pi, "dev.silver.shell");
        Class<?> aiCls = Class.forName("android.content.pm.ApplicationInfo");
        Object ai = aiCls.getConstructor().newInstance();
        aiCls.getField("packageName").set(ai, "dev.silver.shell");
        aiCls.getField("uid").setInt(ai, android.os.Process.myUid());
        piCls.getField("applicationInfo").set(pi, ai);
        Class<?> holderCls = Class.forName("android.app.ContentProviderHolder");
        Object holder = holderCls.getConstructor(piCls).newInstance(pi);
        holderCls.getField("provider").set(holder, fakeProvider);
        try { holderCls.getField("noReleaseNeeded").setBoolean(holder, true); } catch (Throwable t) { }
        try { holderCls.getField("mLocal").setBoolean(holder, false); } catch (Throwable t) { }
        return holder;
    }

    static IBinder makeLocalDualProxy(String ifaceName, ClassLoader loader) throws Exception {
        Class<?> iface = Class.forName(ifaceName, true, loader);
        final Object proxy = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface, IBinder.class},
            (p, m, a) -> {
                String n = m.getName();
                if (m.getDeclaringClass() == Object.class) {
                    if (n.equals("equals")) return p == a[0];
                    if (n.equals("hashCode")) return System.identityHashCode(p);
                    if (n.equals("toString")) return "LocalFakeBinder(" + ifaceName + ")@" + Integer.toHexString(System.identityHashCode(p));
                }
                if (m.getDeclaringClass().getName().equals("android.os.IBinder")) {
                    if (n.equals("asBinder")) return p;
                    if (n.equals("queryLocalInterface")) return ifaceName.equals(a[0]) ? p : null;
                    if (n.equals("getInterfaceDescriptor")) return ifaceName;
                    if (n.equals("isBinderAlive") || n.equals("pingBinder")) return Boolean.TRUE;
                    if (n.equals("transact")) return Boolean.FALSE;
                    if (n.equals("linkToDeath") || n.equals("dump") || n.equals("dumpAsync") || n.equals("getExtension")) return null;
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
                return null;
            });
        System.out.println("LocalBootstrapProbe: local dual proxy for " + ifaceName + " -> " + proxy);
        return (IBinder) proxy;
    }

    static IBinder wrapInterface(String ifaceName, IBinder hostBinder) throws Exception {
        Class<?> iface = Class.forName(ifaceName);
        Class<?> stub = Class.forName(ifaceName + "$Stub");
        final Object real = stub.getMethod("asInterface", IBinder.class).invoke(null, hostBinder);
        final Object proxy = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface, IBinder.class},
            (p, m, a) -> {
                String n = m.getName();
                if (m.getDeclaringClass() == Object.class) {
                    if (n.equals("equals")) return p == a[0];
                    if (n.equals("hashCode")) return System.identityHashCode(p);
                    if (n.equals("toString")) return "LocalDualProxy(" + ifaceName + ")@" + Integer.toHexString(System.identityHashCode(p));
                }
                if (m.getDeclaringClass().getName().equals("android.os.IBinder")) {
                    if (n.equals("asBinder")) return p;
                    if (n.equals("queryLocalInterface")) {
                        String desc = (String) a[0];
                        if (ifaceName.equals(desc)) return p;
                        return null;
                    }
                    try {
                        return m.invoke(hostBinder, a);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                }
                if (ifaceName.equals("android.app.IActivityManager")) {
                    if (n.equals("getContentProvider")) {
                        String providerName = (a != null && a.length > 2 && a[2] instanceof String) ? (String) a[2] : "unknown";
                        try {
                            Object holder = makeFakeContentProviderHolder(providerName);
                            System.out.println("LocalBootstrapProbe: getContentProvider(" + providerName + ") -> local fake holder");
                            return holder;
                        } catch (Throwable t) {
                            System.out.println("LocalBootstrapProbe: getContentProvider(" + providerName + ") fake FAIL " + t);
                            return null;
                        }
                    }
                    if (n.equals("getContentProviderExternal")) return null;
                    if (n.equals("getCurrentUserId")) return 0;
                    if (n.equals("getCurrentUser")) return null;
                }
                if (ifaceName.equals("android.content.IContentService")) {
                    if (n.equals("registerContentObserver") || n.equals("unregisterContentObserver")
                        || n.equals("notifyChange")) return null;
                }
                try {
                    return m.invoke(real, a);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
        System.out.println("LocalBootstrapProbe: wrapped host binder as dual IBinder+" + ifaceName + " -> " + proxy);
        return (IBinder) proxy;
    }

    static Object stubInternal(Class<?> iface) {
        return Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, (p, m, a) -> {
            if (m.getDeclaringClass() == Object.class) {
                if (m.getName().equals("toString")) return "LocalStub(" + iface.getName() + ")";
                if (m.getName().equals("hashCode")) return System.identityHashCode(p);
                if (m.getName().equals("equals")) return p == a[0];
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
            if (rt == IBinder.class) return new Binder();
            if (rt == String.class) return "";
            return null;
        });
    }

    static int patchPackageStrings(Object obj, String pkg, int depth, java.util.Set<Object> seen) {
        if (obj == null || depth < 0 || obj instanceof String || obj.getClass().isPrimitive()) return 0;
        if (!seen.add(obj)) return 0;
        int changed = 0;
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field fld : c.getDeclaredFields()) {
                if (Modifier.isStatic(fld.getModifiers())) continue;
                String fn = fld.getName();
                String low = fn.toLowerCase();
                try {
                    fld.setAccessible(true);
                    Object v = fld.get(obj);
                    if (v instanceof String) {
                        if ("android".equals(v) && (low.contains("package") || low.contains("pkg"))) {
                            fld.set(obj, pkg);
                            changed++;
                            System.out.println("LocalBootstrapProbe: patched " + c.getSimpleName() + "." + fn + " android -> " + pkg);
                        }
                    } else if (v != null && depth > 0) {
                        String vc = v.getClass().getName();
                        if (vc.startsWith("android.") || vc.startsWith("com.android.")) {
                            if (!(v instanceof android.content.Context) && !(v instanceof ClassLoader)) {
                                changed += patchPackageStrings(v, pkg, depth - 1, seen);
                            }
                        }
                    }
                } catch (Throwable t) { }
            }
        }
        return changed;
    }

    static void patchContextPackage(Object ctx, String pkg) {
        for (Class<?> c = ctx.getClass(); c != null; c = c.getSuperclass()) {
            for (Field fld : c.getDeclaredFields()) {
                String fn = fld.getName();
                if (fld.getType() == String.class && (fn.equals("mBasePackageName") || fn.equals("mOpPackageName") || fn.equals("mPackageName"))) {
                    try {
                        fld.setAccessible(true);
                        fld.set(ctx, pkg);
                    } catch (Throwable t) { }
                }
            }
        }
        patchPackageStrings(ctx, pkg, 3, new java.util.HashSet<>());
    }

    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        Class<?> sm = Class.forName("android.os.ServiceManager");
        final Map<String, IBinder> local = new HashMap<>();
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
        final String[] dualNames = {"user", "activity", "content"};
        final String[] dualIfaces = {"android.os.IUserManager", "android.app.IActivityManager", "android.content.IContentService"};
        Object proxy = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, (p, m, a) -> {
            String n = m.getName();
            String key = (a != null && a.length > 0 && a[0] instanceof String) ? (String) a[0] : "";
            if (n.equals("addService")) {
                IBinder b = (IBinder) a[1];
                local.put(key, b);
                Object svc = svcCls.getConstructor().newInstance();
                Object meta = metaCls.getConstructor().newInstance();
                metaCls.getField("service").set(meta, b);
                svcCls.getMethod("setAccessor", IBinder.class).invoke(svc, b);
                svcCls.getMethod("setServiceWithMetadata", metaCls).invoke(svc, meta);
                localSvcs.put(key, svc);
                System.out.println("LocalBootstrapProbe: local ServiceManager.addService(" + key + ") OK");
                return null;
            }
            if (n.equals("isDeclared")) return Boolean.TRUE;
            if (n.equals("registerForNotifications") || n.equals("unregisterForNotifications")) return null;
            if (n.equals("getService2") || n.equals("checkService2")) {
                if (localSvcs.containsKey(key)) return localSvcs.get(key);
                Object svc = m.invoke(hostSm, a);
                if (svc != null) {
                    for (int i = 0; i < dualNames.length; i++) {
                        if (key.equals(dualNames[i])) {
                            Object meta = svcCls.getMethod("getServiceWithMetadata").invoke(svc);
                            IBinder hostBinder = (IBinder) metaCls.getField("service").get(meta);
                            if (hostBinder != null) {
                                IBinder wrapped = wrapInterface(dualIfaces[i], hostBinder);
                                metaCls.getField("service").set(meta, wrapped);
                            }
                        }
                    }
                }
                return svc;
            }
            if (n.equals("getService") || n.equals("checkService")) {
                if (local.containsKey(key)) return local.get(key);
                Object res = m.invoke(hostSm, a);
                if (res instanceof IBinder) {
                    for (int i = 0; i < dualNames.length; i++) {
                        if (key.equals(dualNames[i])) return wrapInterface(dualIfaces[i], (IBinder) res);
                    }
                }
                return res;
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
        System.out.println("LocalBootstrapProbe: injected local IServiceManager proxy");

        Class<?> at = Class.forName("android.app.ActivityThread");
        Method smth = at.getMethod("systemMain");
        smth.setAccessible(true);
        Object thread = smth.invoke(null);
        Method gc = at.getMethod("getSystemContext");
        gc.setAccessible(true);
        Context ctx = (Context) gc.invoke(thread);
        String appPkg = "dev.silver.shell";
        patchContextPackage(ctx, appPkg);
        Object app = at.getMethod("currentApplication").invoke(null);
        if (app != null) {
            Object appBase = null;
            for (Class<?> c = app.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    Field bf = c.getDeclaredField("mBase");
                    bf.setAccessible(true);
                    appBase = bf.get(app);
                    break;
                } catch (NoSuchFieldException e) { }
            }
            if (appBase != null) patchContextPackage(appBase, appPkg);
        }
        System.out.println("LocalBootstrapProbe: systemContext=" + ctx + " opPkg=" + ctx.getOpPackageName() + " app=" + app);

        IBinder healthBinder = null;
        String dataDir = System.getenv("ANDROID_DATA");
        if (dataDir == null || dataDir.isEmpty()) dataDir = "/data/user/0/dev.silver.shell/files";
        String stubsDex = dataDir + "/local_bootstrap_stubs.dex";
        ClassLoader servicesCl = new dalvik.system.PathClassLoader(
            "/system/framework/services.jar:/system/framework/org.lineageos.platform.jar:" + stubsDex,
            ClassLoader.getSystemClassLoader());
        try {
            healthBinder = makeLocalDualProxy("android.hardware.health.IHealth", servicesCl);
            Method addSvc = sm.getMethod("addService", String.class, IBinder.class);
            addSvc.setAccessible(true);
            addSvc.invoke(null, "android.hardware.health.IHealth/default", healthBinder);
            System.out.println("LocalBootstrapProbe: published local AIDL IHealth/default");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("LocalBootstrapProbe: publish local IHealth FAIL " + c);
        }
        Class<?> ssm = Class.forName("com.android.server.SystemServiceManager", true, servicesCl);
        Object mgr = ssm.getConstructor(Context.class).newInstance(ctx);
        System.out.println("LocalBootstrapProbe: SystemServiceManager=" + mgr);

        Class<?> lsCls = Class.forName("com.android.server.LocalServices", true, servicesCl);
        Method addLocal = lsCls.getMethod("addService", Class.class, Object.class);
        String[] localNames = {
            "com.android.server.AlarmManagerInternal",
            "com.android.server.SoundTriggerInternal",
            "com.android.server.backup.WearBackupInternal",
                        "com.android.server.companion.CompanionDeviceManagerServiceInternal",
            "com.android.server.graphics.fonts.FontManagerInternal",
                        "com.android.server.om.OverlayManagerInternal",
            "com.android.server.pdb.PersistentDataBlockManagerInternal",
            "com.android.server.pm.permission.LegacyPermissionManagerInternal",
            "com.android.server.pm.permission.PermissionManagerServiceInternal",
            "com.android.server.pm.verify.domain.DomainVerificationManagerInternal",
            "com.android.server.policy.WindowWakeUpPolicyInternal",
            "com.android.server.rollback.RollbackManagerInternal",
            "com.android.server.security.authenticationpolicy.WatchRangingServiceInternal",
            "com.android.server.soundtrigger_middleware.ISoundTriggerMiddlewareInternal",
            "com.android.server.statusbar.StatusBarManagerInternal",
            "com.android.server.storage.DeviceStorageMonitorInternal",
            "com.android.server.timedetector.TimeDetectorInternal",
            "com.android.server.timezonedetector.TimeZoneDetectorInternal",
            "com.android.server.uri.UriGrantsManagerInternal",
            "com.android.server.policy.WindowManagerPolicy",
        };
        for (String ln : localNames) {
            try {
                Class<?> lc = Class.forName(ln, false, servicesCl);
                if (lc.isInterface()) {
                    addLocal.invoke(null, lc, stubInternal(lc));
                    System.out.println("LocalBootstrapProbe: LocalServices stub " + ln);
                }
            } catch (Throwable t) {
                System.out.println("LocalBootstrapProbe: LocalServices stub " + ln + " skipped " + t);
            }
        }
        String[][] concreteStubs = {
            {"com.android.server.wm.ActivityTaskManagerInternal", "silver.stub.ActivityTaskManagerInternalStub"},
        };
        for (String[] cs : concreteStubs) {
            try {
                Class<?> lc = Class.forName(cs[0], true, servicesCl);
                Class<?> sc = Class.forName(cs[1], true, servicesCl);
                Object stubObj = sc.getDeclaredConstructor().newInstance();
                addLocal.invoke(null, lc, stubObj);
                System.out.println("LocalBootstrapProbe: LocalServices concrete stub " + cs[0] + " -> " + sc.getName());
                try {
                    String nativeLib = null;
                    try {
                        String libDir = ctx.getPackageManager().getApplicationInfo("dev.silver.shell", 0).nativeLibraryDir;
                        java.io.File f0 = new java.io.File(libDir, "libsilver_aosp_stubs.so");
                        if (f0.isFile()) nativeLib = f0.getAbsolutePath();
                        System.out.println("LocalBootstrapProbe: nativeLibraryDir=" + libDir + " candidate=" + f0 + " exists=" + f0.isFile());
                    } catch (Throwable t) {
                        System.out.println("LocalBootstrapProbe: nativeLibraryDir lookup FAIL " + t);
                    }
                    if (nativeLib == null) {
                        java.io.File f1 = new java.io.File(dataDir, "libsilver_aosp_stubs.so");
                        if (f1.isFile()) nativeLib = f1.getAbsolutePath();
                    }
                    if (nativeLib != null) {
                        sc.getMethod("loadLibrary", String.class).invoke(null, nativeLib);
                        System.out.println("LocalBootstrapProbe: loaded native stub library " + nativeLib);
                        sc.getMethod("nativeSetHealthBinder", IBinder.class).invoke(null, healthBinder);
                        sc.getMethod("nativeInstallHooks").invoke(null);
                        System.out.println("LocalBootstrapProbe: installed ServiceManager.waitForServiceNative hook for IHealth");
                    } else {
                        System.out.println("LocalBootstrapProbe: native stub library not found");
                    }
                } catch (Throwable t) {
                    Throwable c = t.getCause() != null ? t.getCause() : t;
                    System.out.println("LocalBootstrapProbe: native stub library FAIL " + c);
                }
            } catch (Throwable t) {
                Throwable c = t.getCause() != null ? t.getCause() : t;
                System.out.println("LocalBootstrapProbe: LocalServices concrete stub " + cs[0] + " FAIL " + c);
            }
        }

        try {
            Class<?> initPool = Class.forName("com.android.server.SystemServerInitThreadPool", true, servicesCl);
            initPool.getMethod("start").invoke(null);
            System.out.println("LocalBootstrapProbe: SystemServerInitThreadPool.start OK");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("LocalBootstrapProbe: SystemServerInitThreadPool.start FAIL " + c);
        }
        String[] names = {
            "com.android.server.lights.LightsService",
            "com.android.server.clipboard.ClipboardService",
            "com.android.server.twilight.TwilightService",
            "com.android.server.CachedDeviceStateService",
            "com.android.server.SystemConfigService",
            "com.android.server.flags.FeatureFlagsService",
            "com.android.server.SensorNotificationService",
            "com.android.server.UiModeManagerService",
            "com.android.server.DropBoxManagerService",
            "com.android.server.BinaryTransparencyService",
            "com.android.server.TradeInModeService",
            "com.android.server.power.thermal.ThermalManagerService",
            "com.android.server.BatteryService",
            "com.android.server.notification.NotificationManagerService"
        };
        for (String name : names) {
            try {
                Class<?> cls = Class.forName(name, false, servicesCl);
                Method start = ssm.getMethod("startService", Class.class);
                start.setAccessible(true);
                Object res = start.invoke(mgr, cls);
                System.out.println("LocalBootstrapProbe: startService " + name + " -> " + res);
            } catch (Throwable t) {
                Throwable c = t.getCause() != null ? t.getCause() : t;
                System.out.println("LocalBootstrapProbe: startService " + name + " FAIL " + c);
                Throwable cc = c;
                int lvl = 0;
                while (cc != null && lvl < 6) {
                    System.out.println("LocalBootstrapProbe:   cause" + lvl + "=" + cc);
                    for (Throwable sup : cc.getSuppressed()) {
                        System.out.println("LocalBootstrapProbe:     suppressed=" + sup);
                        StackTraceElement[] sst = sup.getStackTrace();
                        for (int j = 0; j < sst.length && j < 4; j++) System.out.println("LocalBootstrapProbe:       at " + sst[j]);
                    }
                    StackTraceElement[] st = cc.getStackTrace();
                    for (int i = 0; i < st.length && i < 10; i++) System.out.println("LocalBootstrapProbe:     at " + st[i]);
                    cc = cc.getCause(); lvl++;
                }
            }
        }
        System.out.println("LocalBootstrapProbe: local services=" + local.keySet());
        System.out.println("LocalBootstrapProbe: done");
        System.out.flush();
        System.exit(0);
    }
}
