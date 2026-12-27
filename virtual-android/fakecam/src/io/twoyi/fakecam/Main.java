package io.twoyi.fakecam;

import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

/**
 * Entry point, started by init through app_process (see fakecamera.rc).
 * Publishes a stand-in for Android's camera service under the usual name,
 * "media.camera". Frames come from the host app over a local socket.
 */
public final class Main {
    private Main() {
    }

    private static final java.io.File DUMP_REQUEST = new java.io.File("/data/local/tmp/dump-logs");
    private static final String DUMP_TARGET = "/data/local/tmp/guest-logcat.txt";

    /**
     * Diagnostics: when the host app creates the request file, write the
     * virtual phone's recent logcat next to it for the host to collect.
     */
    private static void startLogDumper() {
        Thread thread = new Thread(() -> {
            while (true) {
                SystemClock.sleep(1000);
                if (!DUMP_REQUEST.exists()) {
                    continue;
                }
                try {
                    new ProcessBuilder("/system/bin/logcat", "-d", "-t", "6000", "-f", DUMP_TARGET)
                            .redirectErrorStream(true).start().waitFor();
                    //noinspection ResultOfMethodCallIgnored
                    new java.io.File(DUMP_TARGET).setReadable(true, false);
                } catch (Throwable e) {
                    FLog.e("log dump failed", e);
                }
                //noinspection ResultOfMethodCallIgnored
                DUMP_REQUEST.delete();
            }
        }, "log-dumper");
        thread.setDaemon(true);
        thread.start();
    }

    public static void main(String[] args) {
        FLog.i("starting, pid " + android.os.Process.myPid() + " uid " + android.os.Process.myUid());
        Looper.prepareMainLooper();

        try {
            String library = System.getenv("FAKECAM_JNI"); // override for testing
            System.load(library != null ? library : "/system/lib64/libfakecam_jni.so");
            NativeWindow.available = true;
        } catch (Throwable e) {
            FLog.e("native preview library did not load; preview will be blank", e);
        }

        startLogDumper();
        FakeNetwork.start();

        CameraService service = new CameraService();
        while (true) {
            try {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                sm.getMethod("addService", String.class, IBinder.class)
                        .invoke(null, "media.camera", service);
                FLog.i("registered media.camera");
                break;
            } catch (Throwable e) {
                FLog.e("could not register media.camera, retrying", e);
                SystemClock.sleep(2000);
            }
        }
        // app_process has already started the binder thread pool.
        Looper.loop();
    }
}
