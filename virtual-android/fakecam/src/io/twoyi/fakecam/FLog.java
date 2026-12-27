package io.twoyi.fakecam;

import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Logs to logcat and to a file the host app can read for diagnostics. */
final class FLog {
    private static final String TAG = "FakeCamera";
    private static final File FILE = new File("/data/local/tmp/fakecam.log");
    private static final long MAX_BYTES = 512 * 1024;
    private static final SimpleDateFormat TIME = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private FLog() {
    }

    static void i(String message) {
        Log.i(TAG, message);
        append("I " + message, null);
    }

    static void e(String message, Throwable error) {
        Log.e(TAG, message, error);
        append("E " + message, error);
    }

    private static synchronized void append(String line, Throwable error) {
        try {
            File dir = FILE.getParentFile();
            if (dir != null && !dir.isDirectory()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            boolean keep = FILE.length() < MAX_BYTES;
            try (PrintWriter out = new PrintWriter(new FileWriter(FILE, keep))) {
                out.println(TIME.format(new Date()) + " " + line);
                if (error != null) {
                    error.printStackTrace(out);
                }
            }
            //noinspection ResultOfMethodCallIgnored
            FILE.setReadable(true, false);
        } catch (Throwable ignored) {
            // logging must never take the service down
        }
    }
}
