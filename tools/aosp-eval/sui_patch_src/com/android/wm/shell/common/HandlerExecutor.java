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
        if (mHandler.getLooper().isCurrentThread()) { runGuarded(runnable); return; }
        if (!mHandler.post(runnable)) throw new RuntimeException(mHandler + " is probably exiting");
    }
    private static void runGuarded(Runnable runnable) {
        try {
            runnable.run();
        } catch (Throwable t) {
            if (recoverSyncTransaction(runnable, t)) return;
            if (t instanceof RuntimeException) throw (RuntimeException) t;
            if (t instanceof Error) throw (Error) t;
            throw new RuntimeException(t);
        }
    }
    private static boolean recoverSyncTransaction(Runnable runnable, Throwable t) {
        String cn = runnable.getClass().getName();
        if (!cn.equals("com.android.wm.shell.common.SyncTransactionQueue$SyncCallback$$ExternalSyntheticLambda0")) return false;
        System.out.println("SystemServerProbe: HandlerExecutor catching SyncTransactionQueue callback failure: " + t);
        try {
            java.lang.reflect.Field f0 = runnable.getClass().getField("f$0");
            Object cb = f0.get(runnable);
            java.lang.reflect.Field f2 = runnable.getClass().getField("f$2");
            Object tx = f2.get(runnable);
            java.lang.reflect.Field ownerF = cb.getClass().getField("this$0");
            Object q = ownerF.get(cb);
            java.lang.reflect.Field runnablesF = q.getClass().getField("mRunnables");
            Object runnables = runnablesF.get(q);
            if (runnables instanceof java.util.List) {
                ((java.util.List<?>) runnables).clear();
            }
            if (tx != null) {
                try { tx.getClass().getMethod("close").invoke(tx); } catch (Throwable ig) {}
            }
            java.lang.reflect.Field queueF = q.getClass().getField("mQueue");
            Object queue = queueF.get(q);
            if (queue instanceof java.util.List && !((java.util.List<?>) queue).isEmpty()) {
                Object next = ((java.util.List<?>) queue).get(0);
                try { next.getClass().getMethod("send").invoke(next); } catch (Throwable ig) {
                    System.out.println("SystemServerProbe: HandlerExecutor next send failed: " + ig);
                }
            }
            System.out.println("SystemServerProbe: HandlerExecutor recovered SyncTransactionQueue (queue=" + (queue instanceof java.util.List ? ((java.util.List<?>) queue).size() : -1) + ")");
        } catch (Throwable rt) {
            System.out.println("SystemServerProbe: HandlerExecutor recovery failed: " + rt);
        }
        System.out.flush();
        return true;
    }
    public void executeDelayed(Runnable runnable, long delayMillis) {
        if (!mHandler.postDelayed(runnable, delayMillis)) throw new RuntimeException(mHandler + " is probably exiting");
    }
    public void removeCallbacks(Runnable runnable) { mHandler.removeCallbacks(runnable); }
    public void replaceSetThreadPriorityFn(java.util.function.BiConsumer<Thread, Integer> fn) { }
}
