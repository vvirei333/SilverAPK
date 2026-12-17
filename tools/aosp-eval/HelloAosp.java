public class HelloAosp {
    public static void main(String[] args) throws Exception {
        System.out.println("HelloAosp: vm=" + System.getProperty("java.vm.version") +
            " runtime=" + System.getProperty("java.runtime.name"));
        System.out.println("HelloAosp: sdk=" + android.os.Build.VERSION.SDK_INT +
            " release=" + android.os.Build.VERSION.RELEASE +
            " fingerprint=" + android.os.Build.FINGERPRINT);
        String[] core = {
            "android.app.ActivityThread",
            "android.app.ApplicationPackageManager",
            "android.view.WindowManager",
            "android.hardware.input.InputManager"
        };
        for (String name : core) {
            try {
                Class<?> cls = Class.forName(name);
                System.out.println("HelloAosp: framework " + name + " OK methods=" + cls.getDeclaredMethods().length);
            } catch (Throwable t) {
                System.out.println("HelloAosp: framework " + name + " FAIL " + t);
            }
        }
        try {
            ClassLoader cl = new dalvik.system.PathClassLoader(
                "/system/framework/services.jar:/system/framework/org.lineageos.platform.jar", ClassLoader.getSystemClassLoader());
            String[] server = {
                "com.android.server.SystemServer",
                "com.android.server.automotive.CarServiceHelperService",
                "com.android.server.wm.WindowManagerService",
                "com.android.server.am.ActivityManagerService",
                "com.android.server.power.PowerManagerService",
                "com.android.server.policy.PhoneWindowManager",
                "com.android.server.pm.PackageManagerService"
            };
            for (String name : server) {
                try {
                    Class<?> cls = Class.forName(name, false, cl);
                    System.out.println("HelloAosp: services " + name + " OK methods=" + cls.getDeclaredMethods().length);
                } catch (Throwable t) {
                    System.out.println("HelloAosp: services " + name + " FAIL " + t);
                }
            }
        } catch (Throwable t) {
            System.out.println("HelloAosp: services loader FAIL " + t);
        }
    }
}
