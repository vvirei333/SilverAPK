import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
public class IBinderWrapper extends Binder {
    public IBinderWrapper(IInterface iface, String descriptor) {
        attachInterface(iface, descriptor);
    }
}
