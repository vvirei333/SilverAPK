import android.os.Binder;
import android.os.IBinder;
import android.os.Looper;
import java.lang.reflect.Method;

public class PublishProbe {
    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder b = new Binder();
        try {
            Method add = sm.getMethod("addService", String.class, IBinder.class);
            Object r = add.invoke(null, "silver.apk.probe", b);
            System.out.println("PublishProbe: addService returned " + r);
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("PublishProbe: addService FAIL " + c.getClass().getName() + ": " + c.getMessage());
        }
        try {
            Method get = sm.getMethod("getService", String.class);
            Object got = get.invoke(null, "silver.apk.probe");
            System.out.println("PublishProbe: getService=" + got);
        } catch (Throwable t) {
            System.out.println("PublishProbe: getService FAIL " + t);
        }
        System.out.println("PublishProbe: done");
    }
}
