#include <jni.h>

JNIEXPORT void JNICALL Java_com_android_server_lights_LightsService_setLight_1native(
    JNIEnv *env, jobject thiz, jint light, jint color, jint mode,
    jint onMs, jint offMs, jint brightnessMode, jint brightness) {
    (void)env; (void)thiz; (void)light; (void)color; (void)mode;
    (void)onMs; (void)offMs; (void)brightnessMode; (void)brightness;
}
