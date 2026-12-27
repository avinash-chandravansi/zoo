/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package io.twoyi.utils;

import android.content.Context;
import android.util.Log;

import com.topjohnwu.superuser.Shell;

import java.io.File;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Runs a shell command inside the running virtual phone through its adb
 * endpoint, the same route {@link Installer} uses to install apps.
 */
public final class GuestShell {
    private static final String TAG = "GuestShell";
    private static final String TARGET = "localhost:22122";
    private static final int ADB_PORT = 9563;

    private GuestShell() {
    }

    public static void runAsync(Context context, String command) {
        Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                run(app, command);
            } catch (Throwable e) {
                Log.w(TAG, "guest command failed: " + command, e);
            }
        }, "guest-shell").start();
    }

    private static void run(Context context, String command) {
        String adb = context.getApplicationInfo().nativeLibraryDir + File.separator + "libadb.so";
        String cache = context.getCacheDir().getAbsolutePath();
        String env = String.format("export TMPDIR=%s;export HOME=%s;", cache, cache);

        ShellUtil.newSh().newJob().add(env)
                .add(String.format(Locale.US, "%s -P %d nodaemon server", adb, ADB_PORT)).submit();

        Shell shell = ShellUtil.newSh();
        try {
            shell.newJob().add(env)
                    .add(String.format(Locale.US, "%s -P %d connect %s", adb, ADB_PORT, TARGET))
                    .to(new ArrayList<>(), new ArrayList<>()).exec();
            Shell.Result result = shell.newJob().add(env)
                    .add(String.format(Locale.US, "%s -P %d -s %s shell \"%s\"", adb, ADB_PORT, TARGET, command))
                    .to(new ArrayList<>(), new ArrayList<>()).exec();
            Log.i(TAG, command + " -> " + result.getOut() + " " + result.getErr());
        } finally {
            try {
                shell.waitAndClose(1, TimeUnit.SECONDS);
            } catch (Throwable ignored) {
            }
        }
    }
}
