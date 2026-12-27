/*
 * Pushes NV21 camera frames into an Android preview surface as RGBX buffers,
 * the way a camera service would: fixed buffer size, a buffer transform for
 * the display orientation, and scale-to-window.
 */
#include <jni.h>
#include <stdint.h>
#include <string.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>

#define TAG "FakeCameraJni"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/*
 * Leading part of Android 8.1's struct ANativeWindow (system/window.h), which
 * the NDK keeps opaque. Needed only to reach perform() for the two private
 * operations below. Layout checked against android-8.1.0_r1.
 */
struct native_base {
    int magic;
    int version;
    void *reserved[4];
    void (*incRef)(struct native_base *);
    void (*decRef)(struct native_base *);
};
struct native_window_head {
    struct native_base common;
    uint32_t flags;
    int minSwapInterval;
    int maxSwapInterval;
    float xdpi;
    float ydpi;
    intptr_t oem[4];
    int (*setSwapInterval)(void *, int);
    int (*dequeueBuffer_DEPRECATED)(void *, void **);
    int (*lockBuffer_DEPRECATED)(void *, void *);
    int (*queueBuffer_DEPRECATED)(void *, void *);
    int (*query)(const void *, int, int *);
    int (*perform)(void *, int, ...);
};
#define NATIVE_WINDOW_MAGIC 0x5f776e64 /* '_wnd' */
#define OP_SET_SCALING_MODE 10
#define OP_API_DISCONNECT 14
#define SCALING_MODE_SCALE_TO_WINDOW 1
#define API_CPU 2

static int perform2(ANativeWindow *window, int op, int arg) {
    struct native_window_head *head = (struct native_window_head *) window;
    if (head->common.magic != NATIVE_WINDOW_MAGIC || head->perform == NULL) {
        LOGE("unexpected native window layout, magic %x", head->common.magic);
        return -1;
    }
    return head->perform(window, op, arg);
}

JNIEXPORT jlong JNICALL
Java_io_twoyi_fakecam_NativeWindow_attach(JNIEnv *env, jclass clazz, jobject surface) {
    (void) clazz;
    return (jlong) (intptr_t) ANativeWindow_fromSurface(env, surface);
}

JNIEXPORT jint JNICALL
Java_io_twoyi_fakecam_NativeWindow_configure(JNIEnv *env, jclass clazz, jlong handle,
                                             jint width, jint height, jint transform) {
    (void) env;
    (void) clazz;
    ANativeWindow *window = (ANativeWindow *) (intptr_t) handle;
    if (window == NULL) return -1;
    int err = ANativeWindow_setBuffersGeometry(window, width, height, WINDOW_FORMAT_RGBX_8888);
    if (err != 0) LOGE("setBuffersGeometry failed: %d", err);
    int err2 = ANativeWindow_setBuffersTransform(window, transform);
    if (err2 != 0) LOGE("setBuffersTransform failed: %d", err2);
    int err3 = perform2(window, OP_SET_SCALING_MODE, SCALING_MODE_SCALE_TO_WINDOW);
    if (err3 != 0) LOGE("set scaling mode failed: %d", err3);
    return err != 0 ? err : (err2 != 0 ? err2 : err3);
}

static inline uint8_t clamp8(int v) {
    return (uint8_t) (v < 0 ? 0 : (v > 255 ? 255 : v));
}

JNIEXPORT jint JNICALL
Java_io_twoyi_fakecam_NativeWindow_draw(JNIEnv *env, jclass clazz, jlong handle,
                                        jbyteArray nv21, jint width, jint height) {
    (void) clazz;
    ANativeWindow *window = (ANativeWindow *) (intptr_t) handle;
    if (window == NULL) return -1;
    if (width <= 0 || height <= 0 ||
        (*env)->GetArrayLength(env, nv21) < width * height * 3 / 2) {
        return -2;
    }

    ANativeWindow_Buffer buffer;
    int err = ANativeWindow_lock(window, &buffer, NULL);
    if (err != 0) return err;

    int w = buffer.width < width ? buffer.width : width;
    int h = buffer.height < height ? buffer.height : height;
    jbyte *raw = (*env)->GetPrimitiveArrayCritical(env, nv21, NULL);
    if (raw != NULL) {
        const uint8_t *src = (const uint8_t *) raw;
        const uint8_t *chroma = src + (size_t) width * height;
        for (int y = 0; y < h; y++) {
            const uint8_t *yRow = src + (size_t) y * width;
            const uint8_t *vuRow = chroma + (size_t) (y / 2) * width;
            uint8_t *out = (uint8_t *) buffer.bits + (size_t) y * buffer.stride * 4;
            for (int x = 0; x < w; x++) {
                int luma = 1192 * (yRow[x] - 16);
                if (luma < 0) luma = 0;
                int v = vuRow[x & ~1] - 128;
                int u = vuRow[(x & ~1) + 1] - 128;
                out[0] = clamp8((luma + 1634 * v) >> 10);
                out[1] = clamp8((luma - 833 * v - 400 * u) >> 10);
                out[2] = clamp8((luma + 2066 * u) >> 10);
                out[3] = 0xff;
                out += 4;
            }
        }
        (*env)->ReleasePrimitiveArrayCritical(env, nv21, raw, JNI_ABORT);
    }
    return ANativeWindow_unlockAndPost(window);
}

JNIEXPORT void JNICALL
Java_io_twoyi_fakecam_NativeWindow_release(JNIEnv *env, jclass clazz, jlong handle) {
    (void) env;
    (void) clazz;
    ANativeWindow *window = (ANativeWindow *) (intptr_t) handle;
    if (window == NULL) return;
    /* Free the surface for its next user; lock() connected it as a CPU producer. */
    perform2(window, OP_API_DISCONNECT, API_CPU);
    ANativeWindow_release(window);
}
