package com.android.wm.shell.common;
public interface ShellExecutor extends java.util.concurrent.Executor {
    default void executeBlocking(Runnable runnable) { }
}
