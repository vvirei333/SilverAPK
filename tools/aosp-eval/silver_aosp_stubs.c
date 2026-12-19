#include <dlfcn.h>
#include <jni.h>
#include <string.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>
extern int __system_property_get(const char *, char *);
static void install_native_input_stubs(JNIEnv *env);

static jobject g_fake_health = NULL;
static jobject g_fake_apex = NULL;
static jobject g_fake_vold = NULL;

static jlong hook_tunnel_create(JNIEnv *env, jclass clazz, jobject listener) {
    (void)env; (void)clazz; (void)listener;
    return 1L;
}
static void hook_tunnel_void(JNIEnv *env, jclass clazz, jlong ptr) {
    (void)env; (void)clazz; (void)ptr;
}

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
    } else if (strcmp(utf, "vold") == 0 && g_fake_vold != NULL) {
        result = (*env)->NewLocalRef(env, g_fake_vold);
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

JNIEXPORT void JNICALL Java_silver_stub_ActivityTaskManagerInternalStub_nativeSetVoldBinder(
    JNIEnv *env, jclass clazz, jobject binder) {
    (void)clazz;
    if (g_fake_vold != NULL) (*env)->DeleteGlobalRef(env, g_fake_vold);
    g_fake_vold = binder == NULL ? NULL : (*env)->NewGlobalRef(env, binder);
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

static jstring hook_system_properties_native_get(JNIEnv *env, jclass clazz, jstring key, jstring def) {
    (void)clazz;
    if (key == NULL) return def;
    const char *k = (*env)->GetStringUTFChars(env, key, NULL);
    if (k == NULL) return def;
    jstring out = NULL;
    if (strcmp(k, "ro.frp.pst") == 0) {
        out = (*env)->NewStringUTF(env, "/data/user/0/dev.silver.shell/files/fake_frp");
    } else if (strcmp(k, "debug.hwui.renderer") == 0 || strcmp(k, "ro.hwui.renderer") == 0) {
        out = (*env)->NewStringUTF(env, "skiavk");
    } else if (strcmp(k, "debug.hwui.use_vulkan") == 0 || strcmp(k, "ro.hwui.use_vulkan") == 0) {
        out = (*env)->NewStringUTF(env, "true");
    } else {
        char buf[256]; buf[0] = 0;
        int len = __system_property_get(k, buf);
        if (len > 0) out = (*env)->NewStringUTF(env, buf);
        else out = def;
    }
    (*env)->ReleaseStringUTFChars(env, key, k);
    return out;
}

static jboolean hook_system_properties_native_get_boolean(JNIEnv *env, jclass clazz, jstring key, jboolean def) {
    (void)clazz;
    if (key == NULL) return def;
    const char *k = (*env)->GetStringUTFChars(env, key, NULL);
    if (k == NULL) return def;
    jboolean out = def;
    if (strcmp(k, "ro.gsid.image_running") == 0) {
        out = JNI_FALSE;
    } else if (strcmp(k, "debug.hwui.use_vulkan") == 0 || strcmp(k, "ro.hwui.use_vulkan") == 0) {
        out = JNI_TRUE;
    } else {
        char buf[256]; buf[0] = 0;
        int len = __system_property_get(k, buf);
        if (len > 0) {
            out = (strcmp(buf, "1") == 0 || strcmp(buf, "y") == 0 || strcmp(buf, "yes") == 0 ||
                   strcmp(buf, "on") == 0 || strcmp(buf, "true") == 0) ? JNI_TRUE : JNI_FALSE;
        }
    }
    (*env)->ReleaseStringUTFChars(env, key, k);
    return out;
}

static jlong hook_pdb_native_get_block_device_size(JNIEnv *env, jclass clazz, jstring path) {
    (void)env; (void)clazz; (void)path;
    return 102400L;
}

JNIEXPORT void JNICALL Java_silver_stub_ActivityTaskManagerInternalStub_nativeInstallSystemPropertiesHook(
    JNIEnv *env, jclass clazz) {
    (void)clazz;
    jclass sp = (*env)->FindClass(env, "android/os/SystemProperties");
    if (sp == NULL) return;
    JNINativeMethod m[] = {
        {"native_set", "(Ljava/lang/String;Ljava/lang/String;)V", (void *)hook_system_properties_native_set},
        {"native_get", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", (void *)hook_system_properties_native_get},
        {"native_get_boolean", "(Ljava/lang/String;Z)Z", (void *)hook_system_properties_native_get_boolean},
    };
    jint rc = (*env)->RegisterNatives(env, sp, m, 3);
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
        {"startISensorManagerService", "()V", (void *)hook_noop_void},
    };
    jint rc = (*env)->RegisterNatives(env, ss, m, 4);
    if (rc != 0) {
        jclass re = (*env)->FindClass(env, "java/lang/RuntimeException");
        if (re != NULL) (*env)->ThrowNew(env, re, "RegisterNatives SystemServer.startMemtrackProxyService failed");
    }
    jclass pdb = (*env)->FindClass(env, "com/android/server/pdb/PersistentDataBlockService");
    if (pdb != NULL) {
        JNINativeMethod pm = {"nativeGetBlockDeviceSize", "(Ljava/lang/String;)J", (void *)hook_pdb_native_get_block_device_size};
        jint prc = (*env)->RegisterNatives(env, pdb, &pm, 1);
        fprintf(stderr, "SYSHOOK: PersistentDataBlockService.nativeGetBlockDeviceSize rc=%d\n", prc);
    } else {
        (*env)->ExceptionClear(env);
        fprintf(stderr, "SYSHOOK: PersistentDataBlockService class not found\n");
    }
    jclass ecst = (*env)->FindClass(env, "com/android/server/soundtrigger_middleware/ExternalCaptureStateTracker");
    if (ecst != NULL) {
        JNINativeMethod cm = {"connect", "()V", (void *)hook_noop_void};
        jint crc = (*env)->RegisterNatives(env, ecst, &cm, 1);
        fprintf(stderr, "SYSHOOK: ExternalCaptureStateTracker.connect noop rc=%d\n", crc);
    } else {
        (*env)->ExceptionClear(env);
        fprintf(stderr, "SYSHOOK: ExternalCaptureStateTracker class not found\n");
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

static __thread jint gVirtualCallingUid = 1000;

JNIEXPORT void JNICALL Java_VirtualUid_setUid(JNIEnv *env, jclass clazz, jint uid) {
    (void)env; (void)clazz;
    gVirtualCallingUid = uid;
}

static jint hook_binder_getCallingUid(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return gVirtualCallingUid;
}

static jint hook_linux_getpid(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return (jint)(getpid() + 1);
}

JNIEXPORT void JNICALL Java_silver_stub_ActivityTaskManagerInternalStub_nativeInstallBinderHooks(
    JNIEnv *env, jclass clazz) {
    (void)clazz;
    jclass b = (*env)->FindClass(env, "android/os/Binder");
    if (b == NULL) return;
    JNINativeMethod m[] = {
        {"getCallingUid", "()I", (void *)hook_binder_getCallingUid},
    };
    jint rc = (*env)->RegisterNatives(env, b, m, 1);
    if (rc != 0) {
        jclass re = (*env)->FindClass(env, "java/lang/RuntimeException");
        if (re != NULL) (*env)->ThrowNew(env, re, "RegisterNatives Binder.getCallingUid hook failed");
    }
    jclass linuxCls = (*env)->FindClass(env, "libcore/io/Linux");
    if (linuxCls != NULL) {
        JNINativeMethod lm[] = {
            {"nativeGetuid", "()I", (void *)hook_binder_getCallingUid},
            {"nativeGeteuid", "()I", (void *)hook_binder_getCallingUid},
        };
        jint lrc = (*env)->RegisterNatives(env, linuxCls, lm, 2);
        fprintf(stderr, "SYSHOOK: Linux getuid/euid hooks rc=%d\n", lrc);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionDescribe(env);
            (*env)->ExceptionClear(env);
        }
    }
    typedef int (*reg_fn_t)(JNIEnv *);
    void *hrt = dlopen("/system/lib64/libandroid_runtime.so", RTLD_NOW | RTLD_NOLOAD);
    if (hrt == NULL) hrt = dlopen("libandroid_runtime.so", RTLD_NOW);
    fprintf(stderr, "SYSHOOK: libandroid_runtime handle=%p err=%s\n", hrt, hrt ? "ok" : dlerror());
    if (hrt != NULL) {
        reg_fn_t reg_mq = (reg_fn_t)dlsym(hrt, "_ZN7android32register_android_os_MessageQueueEP7_JNIEnv");
        fprintf(stderr, "SYSHOOK: register_android_os_MessageQueue=%p\n", (void *)reg_mq);
        if (reg_mq != NULL) {
            int rr = reg_mq(env);
            fprintf(stderr, "SYSHOOK: register_android_os_MessageQueue -> %d\n", rr);
        }
    }
    void *hsrv = dlopen("/system/lib64/libandroid_servers.so", RTLD_NOW | RTLD_NOLOAD);
    if (hsrv == NULL) hsrv = dlopen("libandroid_servers.so", RTLD_NOLOAD);
    fprintf(stderr, "SYSHOOK: libandroid_servers handle=%p\n", hsrv);
    if (hsrv != NULL) {
        reg_fn_t reg_im = (reg_fn_t)dlsym(hsrv, "_ZN7android36register_android_server_InputManagerEP7_JNIEnv");
        fprintf(stderr, "SYSHOOK: register_android_server_InputManager=%p\n", (void *)reg_im);
        if (reg_im != NULL) {
            int rr = reg_im(env);
            fprintf(stderr, "SYSHOOK: register_android_server_InputManager -> %d\n", rr);
        }
    }
    install_native_input_stubs(env);
    jclass tmel = (*env)->FindClass(env, "android/view/TunnelModeEnabledListener");
    if (tmel != NULL) {
        JNINativeMethod tm[] = {
            {"nativeCreate", "(Landroid/view/TunnelModeEnabledListener;)J", (void *)hook_tunnel_create},
            {"nativeDestroy", "(J)V", (void *)hook_tunnel_void},
            {"nativeRegister", "(J)V", (void *)hook_tunnel_void},
            {"nativeUnregister", "(J)V", (void *)hook_tunnel_void},
        };
        jint trc = (*env)->RegisterNatives(env, tmel, tm, 4);
        fprintf(stderr, "SYSHOOK: TunnelModeEnabledListener stubs rc=%d\n", trc);
    } else {
        fprintf(stderr, "SYSHOOK: TunnelModeEnabledListener class NOT FOUND\n");
    }
    fprintf(stderr, "SYSHOOK: Binder.getCallingUid / Linux.getuid -> thread-local uid (default 1000)\n");
    fflush(stderr);
}

/* Auto-generated stubs for NativeInputManagerService$NativeImpl native methods. */
static void ni_ret_void(JNIEnv *e, jobject o) { (void)e; (void)o; }
static jint ni_ret_int(JNIEnv *e, jobject o) { (void)e; (void)o; return 0; }
static jlong ni_ret_long(JNIEnv *e, jobject o) { (void)e; (void)o; return 1; }
static jfloat ni_ret_float(JNIEnv *e, jobject o) { (void)e; (void)o; return 0.0f; }
static jdouble ni_ret_double(JNIEnv *e, jobject o) { (void)e; (void)o; return 0.0; }
static jobject ni_ret_obj(JNIEnv *e, jobject o) { (void)e; (void)o; return NULL; }
static jstring ni_ret_string(JNIEnv *e, jobject o) { (void)o; return (*e)->NewStringUTF(e, ""); }
static jobject ni_ret_input_channel(JNIEnv *e, jobject o) {
    (void)o;
    jclass ic = (*e)->FindClass(e, "android/view/InputChannel");
    if (ic == NULL) return NULL;
    jmethodID m = (*e)->GetStaticMethodID(e, ic, "openInputChannelPair", "(Ljava/lang/String;)[Landroid/view/InputChannel;");
    if (m == NULL) return NULL;
    jstring name = (*e)->NewStringUTF(e, "silver-fake-input");
    jobjectArray arr = (jobjectArray)(*e)->CallStaticObjectMethod(e, ic, m, name);
    if (arr == NULL) return NULL;
    return (*e)->GetObjectArrayElement(e, arr, 0);
}
static JNINativeMethod g_ni_methods[] = {
    {"init", "(Lcom/android/server/input/InputManagerService;Landroid/os/MessageQueue;)J", (void *)ni_ret_long},
    {"canDispatchToDisplay", "(II)Z", (void *)ni_ret_int},
    {"cancelCurrentTouch", "()V", (void *)ni_ret_void},
    {"cancelVibrate", "(II)V", (void *)ni_ret_void},
    {"changeKeyboardLayoutAssociation", "()V", (void *)ni_ret_void},
    {"changeTypeAssociation", "()V", (void *)ni_ret_void},
    {"changeUniqueIdAssociation", "()V", (void *)ni_ret_void},
    {"changeVirtualDevices", "()V", (void *)ni_ret_void},
    {"createFocusInputMonitor", "(ILjava/lang/String;I)Landroid/view/InputChannel;", (void *)ni_ret_input_channel},
    {"createInputChannel", "(Ljava/lang/String;)Landroid/view/InputChannel;", (void *)ni_ret_input_channel},
    {"disableInputDevice", "(I)V", (void *)ni_ret_void},
    {"disableSensor", "(II)V", (void *)ni_ret_void},
    {"displayRemoved", "(I)V", (void *)ni_ret_void},
    {"dump", "()Ljava/lang/String;", (void *)ni_ret_string},
    {"enableInputDevice", "(I)V", (void *)ni_ret_void},
    {"enableSensor", "(IIII)Z", (void *)ni_ret_int},
    {"flushSensor", "(II)Z", (void *)ni_ret_int},
    {"getBatteryCapacity", "(I)I", (void *)ni_ret_int},
    {"getBatteryDevicePath", "(I)Ljava/lang/String;", (void *)ni_ret_string},
    {"getBatteryStatus", "(I)I", (void *)ni_ret_int},
    {"getBluetoothAddress", "(I)Ljava/lang/String;", (void *)ni_ret_string},
    {"getKeyCodeForKeyLocation", "(II)I", (void *)ni_ret_int},
    {"getKeyCodeState", "(III)I", (void *)ni_ret_int},
    {"getLastUsedInputDeviceId", "()I", (void *)ni_ret_int},
    {"getLightColor", "(II)I", (void *)ni_ret_int},
    {"getLightPlayerId", "(II)I", (void *)ni_ret_int},
    {"getLights", "(I)Ljava/util/List;", (void *)ni_ret_obj},
    {"getMouseCursorPositionInLogicalDisplay", "(I)[F", (void *)ni_ret_obj},
    {"getMouseCursorPositionInPhysicalDisplay", "(I)[F", (void *)ni_ret_obj},
    {"getMousePointerSpeed", "()I", (void *)ni_ret_int},
    {"getPhysicalLocationPath", "(I)Ljava/lang/String;", (void *)ni_ret_string},
    {"getScanCodeState", "(III)I", (void *)ni_ret_int},
    {"getSensorList", "(I)[Landroid/hardware/input/InputSensorInfo;", (void *)ni_ret_obj},
    {"getSwitchState", "(III)I", (void *)ni_ret_int},
    {"getSysfsRootPath", "(I)Ljava/lang/String;", (void *)ni_ret_string},
    {"getTouchpadHardwareProperties", "(I)Lcom/android/server/input/TouchpadHardwareProperties;", (void *)ni_ret_obj},
    {"getVibratorIds", "(I)[I", (void *)ni_ret_obj},
    {"hasKeys", "(II[I[Z)Z", (void *)ni_ret_int},
    {"injectInputEvent", "(Landroid/view/InputEvent;ZIIII)I", (void *)ni_ret_int},
    {"isVibrating", "(I)Z", (void *)ni_ret_int},
    {"monitor", "()V", (void *)ni_ret_void},
    {"notifyPortAssociationsChanged", "()V", (void *)ni_ret_void},
    {"pilferPointers", "(Landroid/os/IBinder;)V", (void *)ni_ret_void},
    {"reloadCalibration", "()V", (void *)ni_ret_void},
    {"reloadDeviceAliases", "()V", (void *)ni_ret_void},
    {"reloadKeyboardLayouts", "()V", (void *)ni_ret_void},
    {"reloadPointerIcons", "()V", (void *)ni_ret_void},
    {"removeInputChannel", "(Landroid/os/IBinder;)V", (void *)ni_ret_void},
    {"requestPointerCapture", "(Landroid/os/IBinder;I)V", (void *)ni_ret_void},
    {"resetLockedModifierState", "()V", (void *)ni_ret_void},
    {"setAccessibilityBounceKeysThreshold", "(I)V", (void *)ni_ret_void},
    {"setAccessibilityPointerMotionFilterEnabled", "(Z)V", (void *)ni_ret_void},
    {"setAccessibilitySlowKeysThreshold", "(I)V", (void *)ni_ret_void},
    {"setAccessibilityStickyKeysEnabled", "(Z)V", (void *)ni_ret_void},
    {"setDisplayEligibilityForPointerCapture", "(IZ)V", (void *)ni_ret_void},
    {"setDisplayTopology", "(Landroid/hardware/display/DisplayTopologyGraph;)V", (void *)ni_ret_void},
    {"setDisplayViewports", "([Landroid/hardware/display/DisplayViewport;)V", (void *)ni_ret_void},
    {"setFocusedApplication", "(ILandroid/view/InputApplicationHandle;)V", (void *)ni_ret_void},
    {"setFocusedDisplay", "(I)V", (void *)ni_ret_void},
    {"setInTouchMode", "(ZIIZI)Z", (void *)ni_ret_int},
    {"setInputDispatchMode", "(ZZ)V", (void *)ni_ret_void},
    {"setInputFilterEnabled", "(Z)V", (void *)ni_ret_void},
    {"setInputMethodConnectionIsActive", "(Z)V", (void *)ni_ret_void},
    {"setKernelWakeEnabled", "(IZ)Z", (void *)ni_ret_int},
    {"setKeyRemapping", "([I[I)V", (void *)ni_ret_void},
    {"setKeyRepeatConfiguration", "(IIZ)V", (void *)ni_ret_void},
    {"setLightColor", "(III)V", (void *)ni_ret_void},
    {"setLightPlayerId", "(III)V", (void *)ni_ret_void},
    {"setMaximumObscuringOpacityForTouch", "(F)V", (void *)ni_ret_void},
    {"setMinTimeBetweenUserActivityPokes", "(J)V", (void *)ni_ret_void},
    {"setMotionClassifierEnabled", "(Z)V", (void *)ni_ret_void},
    {"setMouseAccelerationEnabled", "(Z)V", (void *)ni_ret_void},
    {"setMouseReverseVerticalScrollingEnabled", "(Z)V", (void *)ni_ret_void},
    {"setMouseScalingEnabled", "(IZ)V", (void *)ni_ret_void},
    {"setMouseScrollingAccelerationEnabled", "(Z)V", (void *)ni_ret_void},
    {"setMouseScrollingSpeed", "(I)V", (void *)ni_ret_void},
    {"setMouseSwapPrimaryButtonEnabled", "(Z)V", (void *)ni_ret_void},
    {"setNonInteractiveDisplays", "([I)V", (void *)ni_ret_void},
    {"setPointerDisplayId", "(I)V", (void *)ni_ret_void},
    {"setPointerIcon", "(Landroid/view/PointerIcon;IIILandroid/os/IBinder;)Z", (void *)ni_ret_int},
    {"setPointerIconVisibility", "(IZ)V", (void *)ni_ret_void},
    {"setPointerSpeed", "(I)V", (void *)ni_ret_void},
    {"setShouldNotifyTouchpadHardwareState", "(Z)V", (void *)ni_ret_void},
    {"setShowTouches", "(Z)V", (void *)ni_ret_void},
    {"setStylusButtonMotionEventsEnabled", "(Z)V", (void *)ni_ret_void},
    {"setStylusPointerIconEnabled", "(Z)V", (void *)ni_ret_void},
    {"setSystemUiLightsOut", "(Z)V", (void *)ni_ret_void},
    {"setTouchpadAccelerationEnabled", "(Z)V", (void *)ni_ret_void},
    {"setTouchpadNaturalScrollingEnabled", "(Z)V", (void *)ni_ret_void},
    {"setTouchpadPointerSpeed", "(I)V", (void *)ni_ret_void},
    {"setTouchpadRightClickZoneEnabled", "(Z)V", (void *)ni_ret_void},
    {"setTouchpadSystemGesturesEnabled", "(Z)V", (void *)ni_ret_void},
    {"setTouchpadTapDraggingEnabled", "(Z)V", (void *)ni_ret_void},
    {"setTouchpadTapToClickEnabled", "(Z)V", (void *)ni_ret_void},
    {"setTouchpadThreeFingerTapShortcutEnabled", "(Z)V", (void *)ni_ret_void},
    {"setTouchpadsEnabled", "(Z)V", (void *)ni_ret_void},
    {"setVolumeKeysRotation", "(I)V", (void *)ni_ret_void},
    {"start", "()V", (void *)ni_ret_void},
    {"sysfsNodeChanged", "(Ljava/lang/String;)V", (void *)ni_ret_void},
    {"toggleCapsLock", "(I)V", (void *)ni_ret_void},
    {"transferTouch", "(Landroid/os/IBinder;I)Z", (void *)ni_ret_int},
    {"transferTouchGesture", "(Landroid/os/IBinder;Landroid/os/IBinder;ZZ)Z", (void *)ni_ret_int},
    {"verifyInputEvent", "(Landroid/view/InputEvent;)Landroid/view/VerifiedInputEvent;", (void *)ni_ret_obj},
    {"vibrate", "(I[J[III)V", (void *)ni_ret_void},
    {"vibrateCombined", "(I[JLandroid/util/SparseArray;II)V", (void *)ni_ret_void},
};
static void install_native_input_stubs(JNIEnv *env) {
    jclass cls = (*env)->FindClass(env, "com/android/server/input/NativeInputManagerService$NativeImpl");
    if (cls == NULL) { fprintf(stderr, "SYSHOOK: NativeImpl class not found for stubs\n"); return; }
    jint rc = (*env)->RegisterNatives(env, cls, g_ni_methods, (jint)(sizeof(g_ni_methods)/sizeof(g_ni_methods[0])));
    fprintf(stderr, "SYSHOOK: NativeInputManagerService$NativeImpl stubs registered rc=%d count=%zu\n", rc, sizeof(g_ni_methods)/sizeof(g_ni_methods[0]));
    fflush(stderr);
}
