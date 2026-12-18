import android.os.IBinder;
import java.lang.reflect.*;
import java.util.HashMap;
import java.util.Map;

public class SystemServerProbe {
    static final java.util.Map<String, ClassLoader> gApexLoaders = new java.util.HashMap<>();
    static Map<String, IBinder> gLocal;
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
    static java.lang.reflect.Field findFieldRecursive(Object obj, String name) {
        for (Class<?> c = obj.getClass(); c != null; c = c.getSuperclass()) {
            try { java.lang.reflect.Field f = c.getDeclaredField(name); f.setAccessible(true); return f; } catch (Throwable ignore) {}
        }
        return null;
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
    static void startAlarmMonitor() {
        Thread t = new Thread(() -> {
            int dbg = 0;
            for (int loop = 0; loop < 4000; loop++) {
                try {
                    Thread.sleep(10L);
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
        for (; c != null; c = c.getSuperclass()) {
            try { java.lang.reflect.Method m = c.getDeclaredMethod(name, params); m.setAccessible(true); return m; } catch (Throwable ignore) {}
        }
        return null;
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
                    final IBinder act = gLocal == null ? null : gLocal.get("activity");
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
        for (String fn : new String[]{"batteryLevel","batteryStatus","batteryCapacityLevel","batteryTemperatureTenthsCelsius","batteryVoltageMillivolts","batteryChargeCounterUah","batteryCurrentMicroamps"}) {
            try { hi.getField(fn).setInt(o, fn.equals("batteryLevel") ? 80 : fn.equals("batteryStatus") ? 2 : fn.equals("batteryCapacityLevel") ? 5 : fn.equals("batteryTemperatureTenthsCelsius") ? 300 : fn.equals("batteryVoltageMillivolts") ? 4200 : 0); } catch (Throwable ignore) {}
        }
        for (String fn : new String[]{"batteryPresent","chargerAcOnline"}) {
            try { hi.getField(fn).setBoolean(o, true); } catch (Throwable ignore) {}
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
                    Thread t = new Thread(() -> {
                        try {
                            Thread.sleep(100L);
                            Object hi = makeFakeHealthInfo(hiCls);
                            Method on = cbIface.getMethod("healthInfoChanged", hiCls);
                            on.invoke(cb, hi);
                            System.out.println("SystemServerProbe: delivered fake HealthInfo callback");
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
    public static void main(String[] args) throws Exception {
        String libDir = System.getenv("NATIVE_LIB_DIR");
        System.out.println("SystemServerProbe: libDir=" + libDir);
        Thread.setDefaultUncaughtExceptionHandler((th, ex) -> {
            System.out.println("SystemServerProbe: UNCAUGHT in " + th.getName() + ": " + ex);
            StackTraceElement[] st = ex.getStackTrace();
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
            System.out.println("SystemServerProbe: installed Binder.getCallingUid hook -> 1000");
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
        Object proxy = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, (p, m, a) -> {
            String n = m.getName();
            String key = (a != null && a.length > 0 && a[0] instanceof String) ? (String) a[0] : "";
            if (n.equals("addService")) {
                IBinder b = (IBinder) a[1];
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
                }
                if (key.equals("package")) {
                    clearStaticField("android.app.ActivityThread", "sPackageManager");
                    refreshSystemPackageManager(b);
                    patchCeDataInodes(b);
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
                    StackTraceElement[] ws = wt.getStackTrace();
                    for (int wi = 0; wi < ws.length && wi < 8; wi++) System.out.println("SystemServerProbe:   wtf at " + ws[wi]);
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
                                Object dip = dipCtor.newInstance(info);
                                setField(ld, "mInfo", dip);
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
        replaceZygoteProcess();
        startAlarmMonitor();
        startBootCompleter();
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
