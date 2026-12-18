/*
 * host_drivers.h — Android host driver bridge for libskernel.so
 *
 * SilverAPK does not re-implement the phone's hardware drivers in the Silver
 * guest: the real Android host drivers are reached directly from skernel.so,
 * the app-sandbox helper process.  Display/input/audio/keys already cross via
 * the APK shared-memory device; this header adds the host GPU path over the
 * Android EGL/GLES driver stack (Adreno on Realme GT Neo 5 / ossi).
 *
 * The bridge is lazy: nothing is loaded until a Silver syscall asks for GPU
 * information or a render check, so existing Silver shell boots are unchanged.
 */
#ifndef SILVERAPK_HOST_DRIVERS_H
#define SILVERAPK_HOST_DRIVERS_H

#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <dlfcn.h>

typedef void *(*sk_eglGetDisplay_t)(void *);
typedef unsigned int (*sk_eglInitialize_t)(void *, int *, int *);
typedef unsigned int (*sk_eglBindAPI_t)(unsigned int);
typedef unsigned int (*sk_eglChooseConfig_t)(void *, const int *, void **, int, int *);
typedef void *(*sk_eglCreatePbufferSurface_t)(void *, void *, const int *);
typedef void *(*sk_eglCreateContext_t)(void *, void *, void *, const int *);
typedef unsigned int (*sk_eglMakeCurrent_t)(void *, void *, void *, void *);
typedef unsigned int (*sk_eglGetError_t)(void);
typedef unsigned char *(*sk_glGetString_t)(unsigned int);
typedef void (*sk_glClearColor_t)(float, float, float, float);
typedef void (*sk_glClear_t)(unsigned int);
typedef void (*sk_glFinish_t)(void);
typedef void (*sk_glReadPixels_t)(int, int, int, int, unsigned int, unsigned int, void *);
typedef void (*sk_glGetIntegerv_t)(unsigned int, int *);

#define SK_EGL_OPENGL_ES_API 0x30B0u
#define SK_EGL_RENDERABLE_TYPE 0x3040u
#define SK_EGL_OPENGL_ES2_BIT 0x0004u
#define SK_EGL_SURFACE_TYPE 0x3033u
#define SK_EGL_PBUFFER_BIT 0x0001u
#define SK_EGL_RED_SIZE 0x3024u
#define SK_EGL_GREEN_SIZE 0x3023u
#define SK_EGL_BLUE_SIZE 0x3022u
#define SK_EGL_ALPHA_SIZE 0x3021u
#define SK_EGL_WIDTH 0x3057u
#define SK_EGL_HEIGHT 0x3056u
#define SK_EGL_CONTEXT_CLIENT_VERSION 0x3098u
#define SK_EGL_NONE 0x3038u
#define SK_GL_VENDOR 0x1F00u
#define SK_GL_RENDERER 0x1F01u
#define SK_GL_VERSION 0x1F02u
#define SK_GL_COLOR_BUFFER_BIT 0x00004000u
#define SK_GL_RGBA 0x1908u
#define SK_GL_UNSIGNED_BYTE 0x1401u
#define SK_GL_MAX_TEXTURE_SIZE 0x0D33u

struct sk_host_gpu_state {
    int tried;
    int ok;
    void *egl;
    void *gles;
    void *display;
    void *surface;
    void *context;
    sk_eglGetError_t eglGetError;
    sk_glGetString_t glGetString;
    sk_glClearColor_t glClearColor;
    sk_glClear_t glClear;
    sk_glFinish_t glFinish;
    sk_glReadPixels_t glReadPixels;
    sk_glGetIntegerv_t glGetIntegerv;
    char info[512];
};

static struct sk_host_gpu_state sk_gpu;

static int sk_dlsym_fn(void *handle, const char *name, void *out_fn) {
    void *sym = dlsym(handle, name);
    if (!sym) return -1;
    memcpy(out_fn, &sym, sizeof(sym));
    return 0;
}

static int sk_host_gpu_init(void) {
    if (sk_gpu.tried) return sk_gpu.ok ? 0 : -1;
    sk_gpu.tried = 1;
    sk_gpu.egl = dlopen("libEGL.so", RTLD_NOW | RTLD_LOCAL);
    if (!sk_gpu.egl) return -1;
    sk_eglGetDisplay_t getDisplay = NULL;
    sk_eglInitialize_t initialize = NULL;
    sk_eglBindAPI_t bindAPI = NULL;
    sk_eglChooseConfig_t chooseConfig = NULL;
    sk_eglCreatePbufferSurface_t createPbuffer = NULL;
    sk_eglCreateContext_t createContext = NULL;
    sk_eglMakeCurrent_t makeCurrent = NULL;
    if (sk_dlsym_fn(sk_gpu.egl, "eglGetDisplay", &getDisplay) ||
        sk_dlsym_fn(sk_gpu.egl, "eglInitialize", &initialize) ||
        sk_dlsym_fn(sk_gpu.egl, "eglBindAPI", &bindAPI) ||
        sk_dlsym_fn(sk_gpu.egl, "eglChooseConfig", &chooseConfig) ||
        sk_dlsym_fn(sk_gpu.egl, "eglCreatePbufferSurface", &createPbuffer) ||
        sk_dlsym_fn(sk_gpu.egl, "eglCreateContext", &createContext) ||
        sk_dlsym_fn(sk_gpu.egl, "eglMakeCurrent", &makeCurrent) ||
        sk_dlsym_fn(sk_gpu.egl, "eglGetError", &sk_gpu.eglGetError))
        return -1;
    sk_gpu.display = getDisplay(NULL);
    int major = 0, minor = 0;
    if (!sk_gpu.display || !initialize(sk_gpu.display, &major, &minor)) return -1;
    bindAPI(SK_EGL_OPENGL_ES_API);
    const int cfg_attr[] = {
        SK_EGL_RENDERABLE_TYPE, (int) SK_EGL_OPENGL_ES2_BIT,
        SK_EGL_SURFACE_TYPE, (int) SK_EGL_PBUFFER_BIT,
        SK_EGL_RED_SIZE, 8, SK_EGL_GREEN_SIZE, 8,
        SK_EGL_BLUE_SIZE, 8, SK_EGL_ALPHA_SIZE, 8,
        SK_EGL_NONE
    };
    void *cfg = NULL;
    int ncfg = 0;
    if (!chooseConfig(sk_gpu.display, cfg_attr, &cfg, 1, &ncfg) || ncfg < 1 || !cfg) return -1;
    const int pb_attr[] = { SK_EGL_WIDTH, 16, SK_EGL_HEIGHT, 16, SK_EGL_NONE };
    sk_gpu.surface = createPbuffer(sk_gpu.display, cfg, pb_attr);
    if (!sk_gpu.surface) return -1;
    const int ctx_attr[] = { SK_EGL_CONTEXT_CLIENT_VERSION, 2, SK_EGL_NONE };
    sk_gpu.context = createContext(sk_gpu.display, cfg, NULL, ctx_attr);
    if (!sk_gpu.context) return -1;
    if (!makeCurrent(sk_gpu.display, sk_gpu.surface, sk_gpu.surface, sk_gpu.context)) return -1;
    sk_gpu.gles = dlopen("libGLESv2.so", RTLD_NOW | RTLD_LOCAL);
    if (!sk_gpu.gles) return -1;
    if (sk_dlsym_fn(sk_gpu.gles, "glGetString", &sk_gpu.glGetString) ||
        sk_dlsym_fn(sk_gpu.gles, "glClearColor", &sk_gpu.glClearColor) ||
        sk_dlsym_fn(sk_gpu.gles, "glClear", &sk_gpu.glClear) ||
        sk_dlsym_fn(sk_gpu.gles, "glFinish", &sk_gpu.glFinish) ||
        sk_dlsym_fn(sk_gpu.gles, "glReadPixels", &sk_gpu.glReadPixels) ||
        sk_dlsym_fn(sk_gpu.gles, "glGetIntegerv", &sk_gpu.glGetIntegerv))
        return -1;
    const char *vendor = (const char *) sk_gpu.glGetString(SK_GL_VENDOR);
    const char *renderer = (const char *) sk_gpu.glGetString(SK_GL_RENDERER);
    const char *version = (const char *) sk_gpu.glGetString(SK_GL_VERSION);
    snprintf(sk_gpu.info, sizeof(sk_gpu.info),
             "host_egl=1.%d vendor=%s renderer=%s version=%s",
             minor, vendor ? vendor : "?", renderer ? renderer : "?", version ? version : "?");
    sk_gpu.ok = 1;
    return 0;
}

/* Fill buf with host EGL/GLES identity; returns bytes written or -1. */
static int sk_host_gpu_info(char *buf, size_t cap) {
    if (sk_host_gpu_init() != 0 || !buf || cap == 0) return -1;
    size_t len = strlen(sk_gpu.info);
    if (len >= cap) len = cap - 1;
    memcpy(buf, sk_gpu.info, len);
    buf[len] = '\0';
    return (int) len;
}

/* Render a solid colour with the Android host GPU and read back 1x1 RGBA.
 * Returns 0 and sets *readback to 0xAARRGGBB on success. */
static int sk_host_gpu_clear(uint32_t argb, uint32_t *readback) {
    if (sk_host_gpu_init() != 0 || !readback) return -1;
    float a = ((argb >> 24) & 0xff) / 255.0f;
    float r = ((argb >> 16) & 0xff) / 255.0f;
    float g = ((argb >> 8) & 0xff) / 255.0f;
    float b = (argb & 0xff) / 255.0f;
    sk_gpu.glClearColor(r, g, b, a);
    sk_gpu.glClear(SK_GL_COLOR_BUFFER_BIT);
    sk_gpu.glFinish();
    unsigned char px[4] = {0, 0, 0, 0};
    sk_gpu.glReadPixels(0, 0, 1, 1, SK_GL_RGBA, SK_GL_UNSIGNED_BYTE, px);
    *readback = ((uint32_t) px[3] << 24) | ((uint32_t) px[0] << 16) |
                ((uint32_t) px[1] << 8) | (uint32_t) px[2];
    return 0;
}

/* Static description of the Android host driver endpoints exposed via
 * skernel.so (display/input/audio/keys through the APK shm device, GPU through
 * host EGL/GLES, network through the host socket bridge). */
static int sk_host_driver_info(char *buf, size_t cap) {
    if (!buf || cap == 0) return -1;
    const char *s = "display=input=audio=keys=host_shm;gpu=host_egl_adreno;net=host_socket;fs=app_sandbox";
    size_t len = strlen(s);
    if (len >= cap) len = cap - 1;
    memcpy(buf, s, len);
    buf[len] = '\0';
    return (int) len;
}

#endif /* SILVERAPK_HOST_DRIVERS_H */
