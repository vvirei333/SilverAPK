package dagger.internal;
public final class DoubleCheck<T> implements dagger.internal.Provider<T>, dagger.Lazy<T> {
    public static final Object UNINITIALIZED = new Object();
    public volatile Object instance = UNINITIALIZED;
    public volatile dagger.internal.Provider<T> provider;
    private DoubleCheck(dagger.internal.Provider<T> provider) { this.provider = provider; }
    @SuppressWarnings("unchecked")
    @Override public T get() {
        Object result = instance;
        if (result == UNINITIALIZED) {
            synchronized (this) {
                result = instance;
                if (result == UNINITIALIZED) {
                    dagger.internal.Provider<T> p = provider;
                    Object inner = null;
                    try {
                        result = p.get();
                    } catch (RuntimeException e) {
                        inner = instance;
                        if (inner != UNINITIALIZED && inner != null) {
                            System.out.println("SystemServerProbe: SUI-DC reentrant fallback " + inner.getClass().getName() + " after " + e);
                            provider = null;
                            return (T) inner;
                        }
                        throw e;
                    }
                    if (instance == UNINITIALIZED || instance == result) {
                        instance = result;
                    } else {
                        result = instance;
                    }
                    provider = null;
                }
            }
        }
        return (T) result;
    }
    public static <T> dagger.internal.Provider<T> provider(dagger.internal.Provider<T> delegate) {
        if (delegate instanceof DoubleCheck) return delegate;
        return new DoubleCheck<T>(delegate);
    }
    @SuppressWarnings("unchecked")
    public static <T> dagger.Lazy<T> lazy(dagger.internal.Provider<T> delegate) {
        if (delegate instanceof dagger.Lazy) return (dagger.Lazy<T>) delegate;
        return new DoubleCheck<T>(delegate);
    }
}
