import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class FrameworkBoot {
    static Object callStatic(String cls, String method, Class<?>[] types, Object... args) {
        try {
            Class<?> c = Class.forName(cls);
            Method m = c.getMethod(method, types);
            m.setAccessible(true);
            return m.invoke(null, args);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            System.out.println("FrameworkBoot: " + cls + "." + method + " FAIL " + cause);
            return null;
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("FrameworkBoot: start pid=" + android.os.Process.myPid() +
            " uid=" + android.os.Process.myUid() + " tid=" + android.os.Process.myTid());
        // 1. Real Android Looper/Handler/HandlerThread on ART.
        HandlerThread ht = new HandlerThread("framework-boot-probe");
        ht.start();
        Looper looper = ht.getLooper();
        System.out.println("FrameworkBoot: HandlerThread Looper OK " + looper);
        CountDownLatch latch = new CountDownLatch(1);
        Handler handler = new Handler(looper);
        boolean posted = handler.post(() -> {
            System.out.println("FrameworkBoot: Looper message handled tid=" +
                android.os.Process.myTid() + " looper=" + Looper.myLooper());
            latch.countDown();
        });
        boolean delivered = latch.await(3, TimeUnit.SECONDS);
        System.out.println("FrameworkBoot: Looper post=" + posted + " delivered=" + delivered);
        ht.quitSafely();

        // 2. Real Android ServiceManager on the host binder device (read-only view).
        Object namesObj = callStatic("android.os.ServiceManager", "listServices", new Class<?>[0]);
        String[] names = namesObj instanceof String[] ? (String[]) namesObj : new String[0];
        System.out.println("FrameworkBoot: ServiceManager list count=" + names.length);
        String[] wanted = {"activity", "activity_task", "package", "window", "display",
            "audio", "audio_flinger", "vibrator_manager", "input", "power", "mount",
            "installd", "surfaceflinger", "batterystats", "notification", "clipboard"};
        for (String w : wanted) {
            Object binder = callStatic("android.os.ServiceManager", "getService",
                new Class<?>[]{String.class}, w);
            String desc = "";
            if (binder instanceof android.os.IBinder) {
                try {
                    desc = " desc=" + ((android.os.IBinder) binder).getInterfaceDescriptor();
                } catch (Throwable t) {
                    desc = " desc=ERR:" + t.getClass().getSimpleName();
                }
            }
            System.out.println("FrameworkBoot: ServiceManager " + w + " = " + (binder != null ? binder.getClass().getSimpleName() + "@" + Integer.toHexString(System.identityHashCode(binder)) : "null") + desc);
        }

        // 3. Try ActivityThread.systemMain + SystemServiceManager in this process.
        Looper.prepareMainLooper();
        System.out.println("FrameworkBoot: main Looper prepared=" + Looper.getMainLooper());
        Object at = callStatic("android.app.ActivityThread", "systemMain", new Class<?>[0]);
        System.out.println("FrameworkBoot: ActivityThread.systemMain = " + at);
        Object ctx = null;
        if (at != null) {
            try {
                Method getCtx = at.getClass().getMethod("getSystemContext");
                getCtx.setAccessible(true);
                ctx = getCtx.invoke(at);
            } catch (Throwable t) {
                System.out.println("FrameworkBoot: getSystemContext FAIL " + t);
            }
        }
        System.out.println("FrameworkBoot: systemContext = " + ctx);
        if (ctx != null) {
            try {
                ClassLoader scl = ClassLoader.getSystemClassLoader();
                ClassLoader servicesCl = new dalvik.system.PathClassLoader(
                    "/system/framework/services.jar:/system/framework/org.lineageos.platform.jar", scl);
                Class<?> ssm = Class.forName("com.android.server.SystemServiceManager", true, servicesCl);
                Object mgr = ssm.getConstructor(android.content.Context.class).newInstance(ctx);
                System.out.println("FrameworkBoot: SystemServiceManager OK " + mgr);
                Method[] mm = ssm.getDeclaredMethods();
                StringBuilder sig = new StringBuilder();
                for (Method m : mm) {
                    if (m.getName().startsWith("start") || m.getName().startsWith("create")) {
                        if (sig.length() > 0) sig.append(",");
                        sig.append(m.getName()).append("/").append(m.getParameterCount());
                    }
                }
                System.out.println("FrameworkBoot: SystemServiceManager methods=" + sig);
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                System.out.println("FrameworkBoot: SystemServiceManager FAIL " + cause);
            }
        }
        System.out.println("FrameworkBoot: done");
    }
}
