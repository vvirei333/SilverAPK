package com.android.server.adb;
import android.content.Context;
import com.android.server.SystemService;
public class AdbService$Lifecycle extends SystemService {
    public AdbService$Lifecycle(Context context) { super(context); }
    @Override public void onStart() {
        System.out.println("SystemServerProbe: shadow AdbService$Lifecycle onStart skipped");
    }
    @Override public void onBootPhase(int phase) {}
}
