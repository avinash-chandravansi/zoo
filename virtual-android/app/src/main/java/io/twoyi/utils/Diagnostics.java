/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package io.twoyi.utils;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Collects logs from the host app and the virtual phone into one zip, so a
 * problem can be reported from the phone without a computer.
 */
public final class Diagnostics {
    private static final String TAG = "Diagnostics";
    private static final long GUEST_DUMP_WAIT_MS = 6000;

    private Diagnostics() {
    }

    /** Blocking; call from a background thread. */
    public static File collect(Context context) throws IOException {
        File guestTmp = new File(RomManager.getRootfsDir(context), "data/local/tmp");
        File guestLogcat = new File(guestTmp, "guest-logcat.txt");
        File request = new File(guestTmp, "dump-logs");

        // Ask the virtual phone for its logcat two ways: the camera service
        // watches for the request file, and adb is tried as a second route.
        //noinspection ResultOfMethodCallIgnored
        guestLogcat.delete();
        if (guestTmp.isDirectory()) {
            try {
                //noinspection ResultOfMethodCallIgnored
                request.createNewFile();
                //noinspection ResultOfMethodCallIgnored
                request.setReadable(true, false);
            } catch (IOException e) {
                Log.w(TAG, "cannot create dump request", e);
            }
            GuestShell.runAsync(context, "logcat -d -t 6000 -f /data/local/tmp/guest-logcat-adb.txt");
            long deadline = SystemClock.elapsedRealtime() + GUEST_DUMP_WAIT_MS;
            while (request.exists() && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(250);
            }
            //noinspection ResultOfMethodCallIgnored
            request.delete();
        }

        File hostLogcat = new File(context.getCacheDir(), "host-logcat.txt");
        try {
            new ProcessBuilder("logcat", "-d", "-t", "4000", "-f", hostLogcat.getAbsolutePath())
                    .redirectErrorStream(true).start().waitFor();
        } catch (Exception e) {
            Log.w(TAG, "host logcat failed", e);
        }

        File zip = new File(context.getCacheDir(), "pocketdroid-diagnostics.zip");
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zip))) {
            String about = "host: " + Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE
                    + " (API " + Build.VERSION.SDK_INT + ")\n"
                    + "app version: " + versionName(context) + "\n"
                    + "camera permission: " + (context.checkSelfPermission(android.Manifest.permission.CAMERA)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED) + "\n"
                    + "rootfs present: " + RomManager.romExist(context) + "\n"
                    + "fakecam.jar present: " + new File(RomManager.getRootfsDir(context),
                    "system/framework/fakecam.jar").exists() + "\n";
            out.putNextEntry(new ZipEntry("about.txt"));
            out.write(about.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();

            add(out, "fakecam.log", new File(guestTmp, "fakecam.log"));
            add(out, "guest-logcat.txt", guestLogcat);
            add(out, "guest-logcat-adb.txt", new File(guestTmp, "guest-logcat-adb.txt"));
            add(out, "host-logcat.txt", hostLogcat);
            add(out, "guest-init-log.txt", new File(context.getDataDir(), "log.txt"));
        }
        return zip;
    }

    private static String versionName(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static void add(ZipOutputStream out, String name, File file) throws IOException {
        if (!file.isFile() || !file.canRead()) {
            return;
        }
        out.putNextEntry(new ZipEntry(name));
        byte[] buffer = new byte[1 << 16];
        try (InputStream in = new FileInputStream(file)) {
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
        } catch (IOException e) {
            Log.w(TAG, "skipping " + name, e);
        }
        out.closeEntry();
    }
}
