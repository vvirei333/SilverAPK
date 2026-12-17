#include <jni.h>
#include <string.h>

static jobject g_fake_health = NULL;

JNIEXPORT void JNICALL Java_com_android_server_lights_LightsService_setLight_1native(
    JNIEnv *env, jobject thiz, jint light, jint color, jint mode,
    jint onMs, jint offMs, jint brightnessMode, jint brightness) {
    (void)env; (void)thiz; (void)light; (void)color; (void)mode;
    (void)onMs; (void)offMs; (void)brightnessMode; (void)brightness;
}

static jobject hook_waitForServiceNative(JNIEnv *env, jclass clazz, jstring name) {
    (void)clazz;
    if (name == NULL || g_fake_health == NULL) return NULL;
    const char *utf = (*env)->GetStringUTFChars(env, name, NULL);
    int health = utf != NULL && strcmp(utf, "android.hardware.health.IHealth/default") == 0;
    if (utf != NULL) (*env)->ReleaseStringUTFChars(env, name, utf);
    if (!health) return NULL;
    return (*env)->NewLocalRef(env, g_fake_health);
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
