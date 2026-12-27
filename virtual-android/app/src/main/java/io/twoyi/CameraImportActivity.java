/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package io.twoyi;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import io.twoyi.utils.GuestShell;
import io.twoyi.utils.RomManager;

/**
 * Photo import: takes a picture with the phone's own camera app (or picks an
 * existing one) and saves it into the virtual phone's DCIM/Camera folder.
 * This is not a live camera for apps inside the virtual phone.
 */
public class CameraImportActivity extends Activity {
    private static final String TAG = "CameraImport";
    private static final int REQUEST_CAPTURE = 1;
    private static final int REQUEST_PICK = 2;
    private static final String STATE_PENDING = "pending";

    private TextView status;
    private File pendingCapture;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null && state.getString(STATE_PENDING) != null) {
            pendingCapture = new File(state.getString(STATE_PENDING));
        }

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Photo import and diagnostics");
        title.setTextSize(24);
        layout.addView(title);

        TextView hint = new TextView(this);
        hint.setText("Saves a photo into the virtual phone at /sdcard/DCIM/Camera. "
                + "Apps inside the virtual phone still have no live camera.");
        layout.addView(hint);

        Button capture = new Button(this);
        capture.setText("Take photo");
        capture.setOnClickListener(v -> capture());
        layout.addView(capture);

        Button pick = new Button(this);
        pick.setText("Pick existing photo");
        pick.setOnClickListener(v -> pick());
        layout.addView(pick);

        Button diagnostics = new Button(this);
        diagnostics.setText("Share diagnostics (logs)");
        diagnostics.setOnClickListener(v -> shareDiagnostics());
        layout.addView(diagnostics);

        status = new TextView(this);
        layout.addView(status);

        setContentView(layout);

        if (!RomManager.getRootfsDir(this).isDirectory()) {
            status.setText("Start the virtual phone once before importing photos.");
            capture.setEnabled(false);
            pick.setEnabled(false);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (pendingCapture != null) {
            out.putString(STATE_PENDING, pendingCapture.getAbsolutePath());
        }
    }

    /** Zips host and virtual-phone logs and opens the share sheet. */
    private void shareDiagnostics() {
        status.setText("Collecting logs...");
        new Thread(() -> {
            try {
                File zip = io.twoyi.utils.Diagnostics.collect(getApplicationContext());
                Uri uri = FileProvider.getUriForFile(this, "io.twoyi.fileprovider", zip);
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("application/zip");
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                runOnUiThread(() -> {
                    status.setText("Logs collected (" + zip.length() / 1024 + " kB).");
                    startActivity(Intent.createChooser(send, "Share diagnostics"));
                });
            } catch (Exception e) {
                Log.e(TAG, "diagnostics failed", e);
                runOnUiThread(() -> status.setText("Could not collect logs: " + e.getMessage()));
            }
        }, "diagnostics").start();
    }

    private void capture() {
        pendingCapture = new File(getCacheDir(), "capture.jpg");
        Uri uri = FileProvider.getUriForFile(this, "io.twoyi.fileprovider", pendingCapture);
        Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        intent.putExtra(MediaStore.EXTRA_OUTPUT, uri);
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQUEST_CAPTURE);
        } catch (RuntimeException e) {
            status.setText("No camera app could be opened: " + e.getMessage());
        }
    }

    private void pick() {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.setType("image/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(intent, REQUEST_PICK);
        } catch (RuntimeException e) {
            status.setText("No photo picker could be opened: " + e.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK) {
            return;
        }
        try {
            File saved;
            if (request == REQUEST_CAPTURE && pendingCapture != null) {
                if (pendingCapture.length() == 0) {
                    status.setText("The camera app returned no photo.");
                    return;
                }
                try (InputStream in = new FileInputStream(pendingCapture)) {
                    saved = save(in);
                }
                //noinspection ResultOfMethodCallIgnored
                pendingCapture.delete();
            } else if (request == REQUEST_PICK && data != null && data.getData() != null) {
                try (InputStream in = getContentResolver().openInputStream(data.getData())) {
                    if (in == null) {
                        throw new IOException("cannot open the picked photo");
                    }
                    saved = save(in);
                }
            } else {
                return;
            }
            String guestPath = "/sdcard/DCIM/Camera/" + saved.getName();
            status.setText("Saved in the virtual phone: " + guestPath);
            // Best effort: tell the virtual phone's gallery about the new
            // file. Only works while the virtual phone is running.
            GuestShell.runAsync(this, "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE"
                    + " -d file://" + guestPath);
        } catch (IOException e) {
            Log.e(TAG, "import failed", e);
            status.setText("Import failed: " + e.getMessage());
        }
    }

    private File save(InputStream in) throws IOException {
        File dir = new File(RomManager.getRomSdcardDir(this), "DCIM/Camera");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("cannot create " + dir);
        }
        String name = "IMG_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".jpg";
        File target = new File(dir, name);
        byte[] buffer = new byte[1 << 16];
        try (OutputStream out = new FileOutputStream(target)) {
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
        }
        return target;
    }
}
