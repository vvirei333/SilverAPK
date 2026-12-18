package com.android.server.usb;
import android.content.Context;
import com.android.server.SystemService;
public class UsbService$Lifecycle extends SystemService {
    public UsbService$Lifecycle(Context context) { super(context); }
    @Override public void onStart() {
        System.out.println("SystemServerProbe: shadow UsbService$Lifecycle onStart skipped (fake usb service already published)");
    }
    @Override public void onBootPhase(int phase) {}
}
