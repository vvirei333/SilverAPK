#include <jni.h>
#include <string.h>
#include <stdio.h>

static jobject g_fake_health = NULL;
static jobject g_fake_apex = NULL;

JNIEXPORT void JNICALL Java_com_android_server_lights_LightsService_setLight_1native(
    JNIEnv *env, jobject thiz, jint light, jint color, jint mode,
    jint onMs, jint offMs, jint brightnessMode, jint brightness) {
    (void)env; (void)thiz; (void)light; (void)color; (void)mode;
    (void)onMs; (void)offMs; (void)brightnessMode; (void)brightness;
}

static jobject hook_waitForServiceNative(JNIEnv *env, jclass clazz, jstring name) {
    (void)clazz;
    if (name == NULL) return NULL;
    const char *utf = (*env)->GetStringUTFChars(env, name, NULL);
    if (utf == NULL) return NULL;
    jobject result = NULL;
    if (strcmp(utf, "android.hardware.health.IHealth/default") == 0 && g_fake_health != NULL) {
        result = (*env)->NewLocalRef(env, g_fake_health);
    } else if (strcmp(utf, "apexservice") == 0 && g_fake_apex != NULL) {
        result = (*env)->NewLocalRef(env, g_fake_apex);
    }
    (*env)->ReleaseStringUTFChars(env, name, utf);
    return result;
}

JNIEXPORT void JNICALL Java_silver_stub_ActivityTaskManagerInternalStub_nativeSetHealthBinder(
    JNIEnv *env, jclass clazz, jobject binder) {
    (void)clazz;
    if (g_fake_health != NULL) (*env)->DeleteGlobalRef(env, g_fake_health);
    g_fake_health = binder == NULL ? NULL : (*env)->NewGlobalRef(env, binder);
}

JNIEXPORT void JNICALL Java_silver_stub_ActivityTaskManagerInternalStub_nativeInstallHooks(
    JNIEnv *env, jclass clazz) {
    (void)clazz;
    jclass sm = (*env)->FindClass(env, "android/os/ServiceManager");
    if (sm == NULL) return;
    JNINativeMethod m = {"waitForServiceNative", "(Ljava/lang/String;)Landroid/os/IBinder;", (void *)hook_waitForServiceNative};
    jint rc = (*env)->RegisterNatives(env, sm, &m, 1);
    if (rc != 0) {
        jclass re = (*env)->FindClass(env, "java/lang/RuntimeException");
        if (re != NULL) (*env)->ThrowNew(env, re, "RegisterNatives waitForServiceNative failed");
    }
}

static void hook_system_properties_native_set(JNIEnv *env, jclass clazz, jstring key, jstring val) {
    (void)env; (void)clazz; (void)key; (void)val;
}

JNIEXPORT void JNICALL Java_silver_stub_ActivityTaskManagerInternalStub_nativeInstallSystemPropertiesHook(
    JNIEnv *env, jclass clazz) {
    (void)clazz;
    jclass sp = (*env)->FindClass(env, "android/os/SystemProperties");
    if (sp == NULL) return;
    JNINativeMethod m = {"native_set", "(Ljava/lang/String;Ljava/lang/String;)V", (void *)hook_system_properties_native_set};
    jint rc = (*env)->RegisterNatives(env, sp, &m, 1);
    if (rc != 0) {
        jclass re = (*env)->FindClass(env, "java/lang/RuntimeException");
        if (re != NULL) (*env)->ThrowNew(env, re, "RegisterNatives SystemProperties.native_set failed");
    }
}

JNIEXPORT void JNICALL Java_silver_stub_ActivityTaskManagerInternalStub_nativeSetApexBinder(
    JNIEnv *env, jclass clazz, jobject binder) {
    (void)clazz;
    if (g_fake_apex != NULL) (*env)->DeleteGlobalRef(env, g_fake_apex);
    g_fake_apex = binder == NULL ? NULL : (*env)->NewGlobalRef(env, binder);
}

static void hook_noop_void(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    fprintf(stderr, "SYSHOOK: hook_noop_void called\n");
    fflush(stderr);
}

static jlong hook_return_zero_long(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    fprintf(stderr, "SYSHOOK: hook_return_zero_long called\n");
    fflush(stderr);
    return 0;
}

static void hook_noop_long(JNIEnv *env, jclass clazz, jlong v) {
    (void)env; (void)clazz; (void)v;
}

JNIEXPORT void JNICALL Java_silver_stub_ActivityTaskManagerInternalStub_nativeInstallSystemServerHooks(
    JNIEnv *env, jclass clazz) {
    (void)clazz;
    jclass ss = (*env)->FindClass(env, "com/android/server/SystemServer");
    if (ss == NULL) return;
    JNINativeMethod m[] = {
        {"startMemtrackProxyService", "()V", (void *)hook_noop_void},
        {"startIncrementalService", "()J", (void *)hook_return_zero_long},
        {"setIncrementalServiceSystemReady", "(J)V", (void *)hook_noop_long},
    };
    jint rc = (*env)->RegisterNatives(env, ss, m, 3);
    if (rc != 0) {
        jclass re = (*env)->FindClass(env, "java/lang/RuntimeException");
        if (re != NULL) (*env)->ThrowNew(env, re, "RegisterNatives SystemServer.startMemtrackProxyService failed");
    }
}

static void hook_pm_nativeInit(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    fprintf(stderr, "SYSHOOK: PowerManagerService.nativeInit noop\n");
    fflush(stderr);
}
static void hook_pm_nativeSetAutoSuspend(JNIEnv *env, jclass clazz, jboolean enable) {
    (void)env; (void)clazz; (void)enable;
    fprintf(stderr, "SYSHOOK: PowerManagerService.nativeSetAutoSuspend noop\n");
    fflush(stderr);
}
static jboolean hook_pm_nativeSetPowerMode(JNIEnv *env, jclass clazz, jint mode, jboolean enabled) {
    (void)env; (void)clazz; (void)mode; (void)enabled;
    fprintf(stderr, "SYSHOOK: PowerManagerService.nativeSetPowerMode noop\n");
    fflush(stderr);
    return JNI_TRUE;
}
static void hook_pm_nativeSetPowerBoost(JNIEnv *env, jclass clazz, jint boost, jint duration) {
    (void)env; (void)clazz; (void)boost; (void)duration;
    fprintf(stderr, "SYSHOOK: PowerManagerService.nativeSetPowerBoost noop\n");
    fflush(stderr);
}
static void hook_pm_nativeAcquireSuspendBlocker(JNIEnv *env, jclass clazz, jstring name) {
    (void)env; (void)clazz; (void)name;
}
static void hook_pm_nativeReleaseSuspendBlocker(JNIEnv *env, jclass clazz, jstring name) {
    (void)env; (void)clazz; (void)name;
}
static jboolean hook_pm_nativeForceSuspend(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return JNI_FALSE;
}

JNIEXPORT void JNICALL Java_silver_stub_ActivityTaskManagerInternalStub_nativeInstallPowerManagerHooks(
    JNIEnv *env, jclass clazz) {
    (void)clazz;
    jclass pm = (*env)->FindClass(env, "com/android/server/power/PowerManagerService");
    if (pm == NULL) return;
    JNINativeMethod m[] = {
        {"nativeInit", "()V", (void *)hook_pm_nativeInit},
        {"nativeSetAutoSuspend", "(Z)V", (void *)hook_pm_nativeSetAutoSuspend},
        {"nativeSetPowerMode", "(IZ)Z", (void *)hook_pm_nativeSetPowerMode},
        {"nativeSetPowerBoost", "(II)V", (void *)hook_pm_nativeSetPowerBoost},
        {"nativeAcquireSuspendBlocker", "(Ljava/lang/String;)V", (void *)hook_pm_nativeAcquireSuspendBlocker},
        {"nativeReleaseSuspendBlocker", "(Ljava/lang/String;)V", (void *)hook_pm_nativeReleaseSuspendBlocker},
        {"nativeForceSuspend", "()Z", (void *)hook_pm_nativeForceSuspend},
    };
    jint rc = (*env)->RegisterNatives(env, pm, m, 7);
    if (rc != 0) {
        jclass re = (*env)->FindClass(env, "java/lang/RuntimeException");
        if (re != NULL) (*env)->ThrowNew(env, re, "RegisterNatives PowerManagerService hooks failed");
    }
}

static jint hook_bss_nativeWaitWakeup(JNIEnv *env, jclass clazz, jobject buffer) {
    (void)env; (void)clazz; (void)buffer;
    fprintf(stderr, "SYSHOOK: BatteryStatsService.nativeWaitWakeup -> -1\n");
    fflush(stderr);
    return -1;
}
static void hook_bss_getRailEnergyPowerStats(JNIEnv *env, jclass clazz, jobject stats) {
    (void)env; (void)clazz; (void)stats;
}

JNIEXPORT void JNICALL Java_silver_stub_ActivityTaskManagerInternalStub_nativeInstallBatteryStatsHooks(
    JNIEnv *env, jclass clazz) {
    (void)clazz;
    jclass bs = (*env)->FindClass(env, "com/android/server/am/BatteryStatsService");
    if (bs == NULL) return;
    JNINativeMethod m[] = {
        {"nativeWaitWakeup", "(Ljava/nio/ByteBuffer;)I", (void *)hook_bss_nativeWaitWakeup},
        {"getRailEnergyPowerStats", "(Lcom/android/internal/os/RailStats;)V", (void *)hook_bss_getRailEnergyPowerStats},
    };
    jint rc = (*env)->RegisterNatives(env, bs, m, 2);
    if (rc != 0) {
        jclass re = (*env)->FindClass(env, "java/lang/RuntimeException");
        if (re != NULL) (*env)->ThrowNew(env, re, "RegisterNatives BatteryStatsService hooks failed");
    }
}
