#include <dlfcn.h>
#include <jni.h>
#include <string.h>

extern int __system_property_get(const char *, char *);

static void hook_set(JNIEnv *env, jclass c, jstring k, jstring v) { (void)env; (void)c; (void)k; (void)v; }

static jstring hook_get(JNIEnv *env, jclass c, jstring key, jstring def) {
    (void)c;
    if (key == NULL) return def;
    const char *k = (*env)->GetStringUTFChars(env, key, NULL);
    if (k == NULL) return def;
    jstring out = NULL;
    if (strcmp(k, "debug.hwui.renderer") == 0 || strcmp(k, "ro.hwui.renderer") == 0) {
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

static jboolean hook_get_bool(JNIEnv *env, jclass c, jstring key, jboolean def) {
    (void)c;
    if (key == NULL) return def;
    const char *k = (*env)->GetStringUTFChars(env, key, NULL);
    if (k == NULL) return def;
    jboolean out = def;
    if (strcmp(k, "debug.hwui.use_vulkan") == 0 || strcmp(k, "ro.hwui.use_vulkan") == 0) {
        out = JNI_TRUE;
    } else {
        char buf[256]; buf[0] = 0;
        int len = __system_property_get(k, buf);
        if (len > 0) out = (strcmp(buf, "1") == 0 || strcmp(buf, "y") == 0 || strcmp(buf, "yes") == 0 || strcmp(buf, "on") == 0 || strcmp(buf, "true") == 0) ? JNI_TRUE : JNI_FALSE;
    }
    (*env)->ReleaseStringUTFChars(env, key, k);
    return out;
}

JNIEXPORT void JNICALL Java_dev_silver_shell_HwuiHook_nativeInstall(JNIEnv *env, jclass clazz) {
    (void)clazz;
    jclass sp = (*env)->FindClass(env, "android/os/SystemProperties");
    if (sp == NULL) return;
    JNINativeMethod m[] = {
        {"native_set", "(Ljava/lang/String;Ljava/lang/String;)V", (void *)hook_set},
        {"native_get", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", (void *)hook_get},
        {"native_get_boolean", "(Ljava/lang/String;Z)Z", (void *)hook_get_bool},
    };
    (*env)->RegisterNatives(env, sp, m, 3);
}
