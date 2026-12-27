package io.twoyi.guestcamera;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.hardware.Camera;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Minimal camera for the virtual phone: preview, switch camera, take photo.
 * Uses the old Camera API on purpose, the simplest path through the
 * virtual phone's stand-in camera service.
 */
@SuppressWarnings("deprecation")
public class CameraActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "GuestCamera";

    private SurfaceView preview;
    private TextView status;
    private Camera camera;
    private int cameraId;
    private boolean surfaceReady;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        preview = new SurfaceView(this);
        preview.getHolder().addCallback(this);
        root.addView(preview, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setBackgroundColor(0x80000000);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        status.setPadding(pad, pad, pad, pad);
        root.addView(status, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setGravity(Gravity.CENTER);
        buttons.setPadding(pad, pad, pad, pad * 3);
        Button shoot = new Button(this);
        shoot.setText("Take photo");
        shoot.setOnClickListener(v -> takePhoto());
        buttons.addView(shoot);
        Button flip = new Button(this);
        flip.setText("Switch camera");
        flip.setOnClickListener(v -> switchCamera());
        buttons.addView(flip);
        root.addView(buttons, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        openCamera();
    }

    @Override
    protected void onPause() {
        closeCamera();
        super.onPause();
    }

    private void openCamera() {
        closeCamera();
        // Opening can block while the camera service starts; keep the UI responsive.
        status.setText("Opening camera...");
        final int id = cameraId;
        new Thread(() -> {
            String error = null;
            Camera opened = null;
            int count = 0;
            try {
                count = Camera.getNumberOfCameras();
                if (count == 0) {
                    error = "No camera found. Allow camera access for the PocketDroid app on your phone, "
                            + "then restart the virtual phone.";
                } else {
                    opened = Camera.open(id < count ? id : 0);
                }
            } catch (RuntimeException e) {
                Log.e(TAG, "open failed", e);
                error = "Could not open the camera: " + e.getMessage();
            }
            final String message = error;
            final Camera result = opened;
            final int total = count;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || result == null) {
                    if (result != null) {
                        result.release();
                    }
                    if (message != null) {
                        status.setText(message);
                    }
                    return;
                }
                camera = result;
                status.setText("Camera " + (id + 1) + " of " + total);
                startPreviewIfReady();
            });
        }, "open-camera").start();
    }

    private void closeCamera() {
        if (camera != null) {
            try {
                camera.stopPreview();
            } catch (RuntimeException ignored) {
            }
            camera.release();
            camera = null;
        }
    }

    private void startPreviewIfReady() {
        if (camera == null || !surfaceReady) {
            return;
        }
        try {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(cameraId, info);
            camera.setDisplayOrientation(displayOrientation(info));
            Camera.Parameters params = camera.getParameters();
            params.setRotation(pictureRotation(info));
            camera.setParameters(params);
            camera.setPreviewDisplay(preview.getHolder());
            camera.startPreview();
        } catch (Exception e) {
            Log.e(TAG, "preview failed", e);
            status.setText("Preview failed: " + e.getMessage());
        }
    }

    private int deviceRotationDegrees() {
        switch (getWindowManager().getDefaultDisplay().getRotation()) {
            case Surface.ROTATION_90:
                return 90;
            case Surface.ROTATION_180:
                return 180;
            case Surface.ROTATION_270:
                return 270;
            default:
                return 0;
        }
    }

    /** The formula from the Camera.setDisplayOrientation documentation. */
    private int displayOrientation(Camera.CameraInfo info) {
        int degrees = deviceRotationDegrees();
        if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
            return (360 - (info.orientation + degrees) % 360) % 360;
        }
        return (info.orientation - degrees + 360) % 360;
    }

    private int pictureRotation(Camera.CameraInfo info) {
        int degrees = deviceRotationDegrees();
        if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
            return (info.orientation - degrees + 360) % 360;
        }
        return (info.orientation + degrees) % 360;
    }

    private void switchCamera() {
        int count = 0;
        try {
            count = Camera.getNumberOfCameras();
        } catch (RuntimeException ignored) {
        }
        if (count < 2) {
            status.setText("There is no other camera.");
            return;
        }
        cameraId = (cameraId + 1) % count;
        openCamera();
    }

    private void takePhoto() {
        if (camera == null) {
            return;
        }
        status.setText("Taking photo...");
        try {
            camera.takePicture(null, null, (data, cam) -> {
                savePhoto(data);
                try {
                    cam.startPreview();
                } catch (RuntimeException e) {
                    Log.e(TAG, "restart preview failed", e);
                }
            });
        } catch (RuntimeException e) {
            Log.e(TAG, "takePicture failed", e);
            status.setText("Could not take a photo: " + e.getMessage());
        }
    }

    private void savePhoto(byte[] jpeg) {
        try {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Camera");
            if (!dir.isDirectory() && !dir.mkdirs()) {
                throw new java.io.IOException("cannot create " + dir);
            }
            String name = "IMG_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".jpg";
            File file = new File(dir, name);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(jpeg);
            }
            sendBroadcast(new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(file)));
            status.setText("Saved " + file.getAbsolutePath());
        } catch (Exception e) {
            Log.e(TAG, "save failed", e);
            status.setText("Could not save the photo: " + e.getMessage());
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        startPreviewIfReady();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        if (camera != null) {
            try {
                camera.stopPreview();
            } catch (RuntimeException ignored) {
            }
        }
    }
}
