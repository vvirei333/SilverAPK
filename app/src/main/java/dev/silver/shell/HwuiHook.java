package dev.silver.shell;

/** Makes this process (host UI and the in-process guest) use the Vulkan HWUI backend. */
public final class HwuiHook {
    private static native void nativeInstall();

    public static void install() {
        try {
            System.loadLibrary("silver_hwuihook");
            nativeInstall();
        } catch (Throwable t) {
            android.util.Log.w("SilverAPK", "HwuiHook install failed: " + t);
        }
    }
}
