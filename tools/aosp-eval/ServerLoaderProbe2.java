import android.content.Context;
import android.os.Looper;
import java.lang.reflect.Method;

public class ServerLoaderProbe2 {
    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Method sm = at.getMethod("systemMain");
        sm.setAccessible(true);
        Object thread = sm.invoke(null);
        Method gc = at.getMethod("getSystemContext");
        gc.setAccessible(true);
        Context ctx = (Context) gc.invoke(thread);
        String libDir = ctx.getPackageManager().getApplicationInfo("dev.silver.shell", 0).nativeLibraryDir;
        System.out.println("ServerLoaderProbe2: nativeLibraryDir=" + libDir);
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
        for (String lib : libs) {
            try {
                System.load(libDir + "/" + lib);
                System.out.println("ServerLoaderProbe2: load " + lib + " OK");
            } catch (Throwable t) {
                System.out.println("ServerLoaderProbe2: load " + lib + " FAIL " + t);
            }
        }
        try {
            System.load("/system/lib64/libandroid_servers.so");
            System.out.println("ServerLoaderProbe2: load /system/lib64/libandroid_servers.so OK");
            Class<?> ss = Class.forName("com.android.server.SystemServer");
            System.out.println("ServerLoaderProbe2: SystemServer class=" + ss + " loader=" + ss.getClassLoader());
        } catch (Throwable t) {
            System.out.println("ServerLoaderProbe2: load android_servers FAIL " + t);
        }
        System.out.flush();
        System.exit(0);
    }
}
