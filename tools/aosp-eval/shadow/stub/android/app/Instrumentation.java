package android.app;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.UserHandle;

/** Compile-time stub of the hidden framework class; runtime links against the real boot class. */
public class Instrumentation {
    public static final class ActivityResult {
        public ActivityResult(int resultCode, Intent resultData) {}
    }
    public ActivityResult execStartActivity(Context who, IBinder contextThread, IBinder token, Activity target, Intent intent, int requestCode, Bundle options) { return null; }
    public ActivityResult execStartActivity(Context who, IBinder contextThread, IBinder token, Activity target, Intent intent, int requestCode, Bundle options, boolean ignoreTargetSecurity, int userId) { return null; }
    public ActivityResult execStartActivity(Context who, IBinder contextThread, IBinder token, String target, Intent intent, int requestCode, Bundle options) { return null; }
    public ActivityResult execStartActivity(Context who, IBinder contextThread, IBinder token, String target, Intent intent, int requestCode, Bundle options, UserHandle user) { return null; }
    public void execStartActivity(Context who, IBinder contextThread, IAppTask task, Intent intent, Bundle options) {}
}
