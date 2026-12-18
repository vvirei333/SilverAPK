package com.android.server;
import android.content.Context;
public abstract class SystemService {
    public SystemService(Context context) {}
    public abstract void onStart();
    public void onBootPhase(int phase) {}
}
