import dalvik.system.PathClassLoader;

public class SuiClassLoader extends PathClassLoader {
    public SuiClassLoader(String dexPath, ClassLoader parent) { super(dexPath, parent); }
    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (name != null && (name.startsWith("lineageos.") || name.equals("com.android.wm.shell.common.HandlerExecutor"))) {
            synchronized (this) {
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    try { c = findClass(name); } catch (ClassNotFoundException ignore) {}
                }
                if (c != null) {
                    if (resolve) resolveClass(c);
                    return c;
                }
            }
        }
        return super.loadClass(name, resolve);
    }
}
