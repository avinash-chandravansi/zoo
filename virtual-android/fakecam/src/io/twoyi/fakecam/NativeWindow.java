package io.twoyi.fakecam;

import android.view.Surface;

/** JNI bridge that pushes NV21 frames into a preview surface. */
final class NativeWindow {
    static volatile boolean available;

    private NativeWindow() {
    }

    /** @return a native window handle, or 0 on failure. */
    static native long attach(Surface surface);

    /** Sets buffer size, pixel format, transform and scale-to-window mode. */
    static native int configure(long window, int width, int height, int transform);

    static native int draw(long window, byte[] nv21, int width, int height);

    static native void release(long window);
}
