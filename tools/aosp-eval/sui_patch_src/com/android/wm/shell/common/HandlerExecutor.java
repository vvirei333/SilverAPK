package com.android.wm.shell.common;
import android.os.Handler;
public final class HandlerExecutor implements ShellExecutor {
    public final Handler mHandler;
    private static int sDeferred;
    public HandlerExecutor(int priority, Handler handler) { this.mHandler = handler; }
    public void assertCurrentThread() {
        if (!mHandler.getLooper().isCurrentThread()) {
            throw new IllegalStateException("must be called on " + mHandler);
        }
    }
    @Override public void execute(Runnable runnable) {
        String cn = runnable == null ? "" : runnable.getClass().getName();
        if (cn.startsWith("android.window.TaskOrganizer")) {
            synchronized (HandlerExecutor.class) {
                if (sDeferred < 8) {
                    sDeferred++;
                    System.out.println("SystemServerProbe: HandlerExecutor deferred " + cn + " on " + Thread.currentThread().getName());
                    System.out.flush();
                }
            }
            if (!mHandler.post(runnable)) throw new RuntimeException(mHandler + " is probably exiting");
            return;
        }
        if (mHandler.getLooper().isCurrentThread()) { runnable.run(); return; }
        if (!mHandler.post(runnable)) throw new RuntimeException(mHandler + " is probably exiting");
    }
    public void executeDelayed(Runnable runnable, long delayMillis) {
        if (!mHandler.postDelayed(runnable, delayMillis)) throw new RuntimeException(mHandler + " is probably exiting");
    }
    public void removeCallbacks(Runnable runnable) { mHandler.removeCallbacks(runnable); }
    public void replaceSetThreadPriorityFn(java.util.function.BiConsumer<Thread, Integer> fn) { }
}
