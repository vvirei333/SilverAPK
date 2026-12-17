import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.lang.reflect.Method;

public class ServiceProbe {
    static void dump(Throwable t) {
        int depth = 0;
        while (t != null && depth < 8) {
            System.out.println("ServiceProbe: cause[" + depth + "]=" + t);
            for (StackTraceElement e : t.getStackTrace()) {
                System.out.println("ServiceProbe:   at " + e);
                break;
            }
            t = t.getCause();
            depth++;
        }
    }
    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        try {
            System.loadLibrary("android_servers");
            System.out.println("ServiceProbe: libandroid_servers loaded");
        } catch (Throwable t) {
            System.out.println("ServiceProbe: libandroid_servers FAIL " + t);
        }
        Class<?> at = Class.forName("android.app.ActivityThread");
        Method sm = at.getMethod("systemMain");
        sm.setAccessible(true);
        Object thread = sm.invoke(null);
        Method gc = at.getMethod("getSystemContext");
        gc.setAccessible(true);
        Context ctx = (Context) gc.invoke(thread);
        System.out.println("ServiceProbe: ctx=" + ctx);
        ClassLoader scl = ClassLoader.getSystemClassLoader();
        ClassLoader servicesCl = new dalvik.system.PathClassLoader(
            "/system/framework/services.jar:/system/framework/org.lineageos.platform.jar", scl);
        Class<?> ssm = Class.forName("com.android.server.SystemServiceManager", true, servicesCl);
        Object mgr = ssm.getConstructor(Context.class).newInstance(ctx);
        System.out.println("ServiceProbe: SystemServiceManager=" + mgr);
        String[] names = {
            "com.android.server.lights.LightsService",
            "com.android.server.power.PowerManagerService",
            "com.android.server.BatteryService",
            "com.android.server.clipboard.ClipboardService",
            "com.android.server.vibrator.VibratorManagerService",
            "com.android.server.audio.AudioService",
            "com.android.server.notification.NotificationManagerService",
            "com.android.server.policy.PhoneWindowManager",
            "com.android.server.wm.WindowManagerService",
            "com.android.server.am.ActivityManagerService"
        };
        for (String name : names) {
            try {
                Class<?> cls = Class.forName(name, false, servicesCl);
                System.out.println("ServiceProbe: class " + name + " supers=" + cls.getSuperclass());
                Method start = ssm.getMethod("startService", Class.class);
                start.setAccessible(true);
                Object res = start.invoke(mgr, cls);
                System.out.println("ServiceProbe: startService " + name + " -> " + res);
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                System.out.println("ServiceProbe: startService " + name + " FAIL " + cause.getClass().getName() + ": " + cause.getMessage());
                dump(cause);
            }
        }
        System.out.println("ServiceProbe: done");
    }
}
