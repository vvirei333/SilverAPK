import android.os.IBinder;
import java.lang.reflect.*;
import java.util.HashMap;
import java.util.Map;

public class SystemServerProbe {
    static IBinder makeLocalDual(String ifaceName) throws Exception {
        Class<?> iface = Class.forName(ifaceName);
        final Object proxy = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface, IBinder.class},
            (p, m, a) -> {
                String n = m.getName();
                if (m.getDeclaringClass() == Object.class) {
                    if (n.equals("equals")) return p == a[0];
                    if (n.equals("hashCode")) return System.identityHashCode(p);
                    if (n.equals("toString")) return "LocalFake(" + ifaceName + ")@" + Integer.toHexString(System.identityHashCode(p));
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
    public static void main(String[] args) throws Exception {
        String libDir = System.getenv("NATIVE_LIB_DIR");
        System.out.println("SystemServerProbe: libDir=" + libDir);
        if (libDir == null || libDir.isEmpty()) throw new RuntimeException("NATIVE_LIB_DIR missing");
        Class<?> sc = Class.forName("silver.stub.ActivityTaskManagerInternalStub");
        sc.getMethod("loadLibrary", String.class).invoke(null, libDir + "/libsilver_aosp_stubs.so");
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
        System.load("/system/lib64/libandroid_servers.so");
        System.out.println("SystemServerProbe: libandroid_servers loaded");
        try {
            sc.getMethod("nativeInstallSystemServerHooks").invoke(null);
            System.out.println("SystemServerProbe: installed SystemServer.startMemtrackProxyService noop hook after libandroid_servers");
            sc.getMethod("nativeInstallPowerManagerHooks").invoke(null);
            System.out.println("SystemServerProbe: installed PowerManagerService native hooks after libandroid_servers");
            sc.getMethod("nativeInstallBatteryStatsHooks").invoke(null);
            System.out.println("SystemServerProbe: installed BatteryStatsService native hooks after libandroid_servers");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("SystemServerProbe: install SystemServer hooks FAIL " + c);
        }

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
                System.out.println("SystemServerProbe: local addService(" + key + ") OK");
                return null;
            }
            if (n.equals("isDeclared")) return Boolean.TRUE;
            if (n.equals("registerForNotifications") || n.equals("unregisterForNotifications")) return null;
            if (n.equals("getService2") || n.equals("checkService2")) {
                if (localSvcs.containsKey(key)) return localSvcs.get(key);
                return m.invoke(hostSm, a);
            }
            if (n.equals("getService") || n.equals("checkService")) {
                if (local.containsKey(key)) return local.get(key);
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
                System.out.println("SystemServerProbe: WTF handler called: " + (a != null && a.length > 0 ? a[0] : "?"));
                return null;
            });
            Class<?> logCls = Class.forName("android.util.Log");
            logCls.getMethod("setWtfHandler", lth).invoke(null, handler);
            System.out.println("SystemServerProbe: installed non-fatal Log.wtf handler");
        } catch (Throwable t) {
            System.out.println("SystemServerProbe: install WTF handler FAIL " + t);
        }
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
        }
        System.out.flush();
        System.exit(0);
    }
}
