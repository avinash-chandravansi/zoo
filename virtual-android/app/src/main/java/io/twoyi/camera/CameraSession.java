/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package io.twoyi.camera;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** One open host camera streaming NV21 preview frames and JPEG stills to a bridge client. */
final class CameraSession {
    private static final String TAG = "CameraBridge";
    private static final int OPEN_TIMEOUT_SECONDS = 6;

    private final Context context;
    private final CameraBridge.Entry entry;
    private final int width;
    private final int height;
    private final CameraBridge.Sender sender;

    private HandlerThread thread;
    private Handler handler;
    private CameraDevice device;
    private CameraCaptureSession captureSession;
    private ImageReader previewReader;
    private ImageReader pictureReader;
    private byte[] nv21;
    private byte[] rowU;
    private byte[] rowV;
    private volatile boolean closed;

    CameraSession(Context context, CameraBridge.Entry entry, int width, int height,
                  CameraBridge.Sender sender) {
        this.context = context;
        this.entry = entry;
        this.width = width;
        this.height = height;
        this.sender = sender;
    }

    /** @return null on success, otherwise why the camera could not be opened. */
    @SuppressLint("MissingPermission") // checked by the caller
    String open() {
        CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        thread = new HandlerThread("camera-session");
        thread.start();
        handler = new Handler(thread.getLooper());

        previewReader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 2);
        previewReader.setOnImageAvailableListener(this::onPreviewImage, handler);
        pictureReader = ImageReader.newInstance(entry.picture.getWidth(), entry.picture.getHeight(),
                ImageFormat.JPEG, 1);
        pictureReader.setOnImageAvailableListener(this::onPictureImage, handler);

        final CountDownLatch ready = new CountDownLatch(1);
        final String[] failure = {null};
        try {
            manager.openCamera(entry.cameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    device = camera;
                    try {
                        camera.createCaptureSession(
                                Arrays.asList(previewReader.getSurface(), pictureReader.getSurface()),
                                new CameraCaptureSession.StateCallback() {
                                    @Override
                                    public void onConfigured(CameraCaptureSession session) {
                                        captureSession = session;
                                        ready.countDown();
                                    }

                                    @Override
                                    public void onConfigureFailed(CameraCaptureSession session) {
                                        failure[0] = "camera session configuration failed";
                                        ready.countDown();
                                    }
                                }, handler);
                    } catch (CameraAccessException | RuntimeException e) {
                        failure[0] = "cannot create camera session: " + e;
                        ready.countDown();
                    }
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    failure[0] = "camera disconnected";
                    ready.countDown();
                    if (!closed) {
                        sender.sendError("host camera disconnected");
                    }
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    failure[0] = "camera error " + error;
                    ready.countDown();
                    if (!closed) {
                        sender.sendError("host camera error " + error);
                    }
                }
            }, handler);
            if (!ready.await(OPEN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                return "timed out opening the camera";
            }
        } catch (CameraAccessException | RuntimeException e) {
            return "cannot open camera: " + e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted";
        }
        return failure[0];
    }

    void startPreview() {
        post(() -> {
            CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            request.addTarget(previewReader.getSurface());
            request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            captureSession.setRepeatingRequest(request.build(), null, handler);
        });
    }

    void stopPreview() {
        post(() -> captureSession.stopRepeating());
    }

    void takePicture(int rotation) {
        post(() -> {
            CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            request.addTarget(pictureReader.getSurface());
            request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            request.set(CaptureRequest.JPEG_ORIENTATION, ((rotation % 360) + 360) % 360);
            request.set(CaptureRequest.JPEG_QUALITY, (byte) 92);
            captureSession.capture(request.build(), null, handler);
        });
    }

    private interface CameraAction {
        void run() throws CameraAccessException;
    }

    private void post(CameraAction action) {
        Handler target = handler;
        if (target == null) {
            return;
        }
        target.post(() -> {
            if (closed || device == null || captureSession == null) {
                return;
            }
            try {
                action.run();
            } catch (CameraAccessException | RuntimeException e) {
                Log.e(TAG, "camera request failed", e);
                sender.sendError("camera request failed: " + e);
            }
        });
    }

    private void onPreviewImage(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null || closed) {
                return;
            }
            int length = toNv21(image);
            sender.send('F', image.getWidth(), image.getHeight(), nv21, length);
        } catch (RuntimeException e) {
            Log.e(TAG, "preview frame failed", e);
        } finally {
            if (image != null) {
                image.close();
            }
        }
    }

    private void onPictureImage(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null || closed) {
                return;
            }
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            byte[] jpeg = new byte[buffer.remaining()];
            buffer.get(jpeg);
            Log.i(TAG, "still captured, " + jpeg.length + " bytes, starts "
                    + (jpeg.length > 1 ? Integer.toHexString(jpeg[0] & 0xff) + Integer.toHexString(jpeg[1] & 0xff) : "?"));
            sender.send('J', 0, 0, jpeg, jpeg.length);
        } catch (RuntimeException e) {
            Log.e(TAG, "picture failed", e);
            sender.sendError("picture failed: " + e);
        } finally {
            if (image != null) {
                image.close();
            }
        }
    }

    /** Converts a YUV_420_888 image into {@link #nv21}; returns the byte count. */
    private int toNv21(Image image) {
        int w = image.getWidth();
        int h = image.getHeight();
        int size = w * h * 3 / 2;
        if (nv21 == null || nv21.length != size) {
            nv21 = new byte[size];
            rowU = new byte[w];
            rowV = new byte[w];
        }
        Image.Plane[] planes = image.getPlanes();

        ByteBuffer y = planes[0].getBuffer();
        int yStride = planes[0].getRowStride();
        for (int row = 0; row < h; row++) {
            y.position(row * yStride);
            y.get(nv21, row * w, w);
        }

        ByteBuffer u = planes[1].getBuffer();
        ByteBuffer v = planes[2].getBuffer();
        int uStride = planes[1].getRowStride();
        int vStride = planes[2].getRowStride();
        int uStep = planes[1].getPixelStride();
        int vStep = planes[2].getPixelStride();
        int chromaWidth = w / 2;
        int out = w * h;
        for (int row = 0; row < h / 2; row++) {
            // The last row of a plane can be shorter than its stride.
            int uCount = Math.min((chromaWidth - 1) * uStep + 1, u.capacity() - row * uStride);
            int vCount = Math.min((chromaWidth - 1) * vStep + 1, v.capacity() - row * vStride);
            u.position(row * uStride);
            u.get(rowU, 0, uCount);
            v.position(row * vStride);
            v.get(rowV, 0, vCount);
            for (int col = 0; col < chromaWidth; col++) {
                nv21[out++] = rowV[col * vStep];
                nv21[out++] = rowU[col * uStep];
            }
        }
        return size;
    }

    void close() {
        closed = true;
        HandlerThread closing = thread;
        Handler target = handler;
        if (target != null) {
            target.post(() -> {
                try {
                    if (captureSession != null) {
                        captureSession.close();
                    }
                    if (device != null) {
                        device.close();
                    }
                    if (previewReader != null) {
                        previewReader.close();
                    }
                    if (pictureReader != null) {
                        pictureReader.close();
                    }
                } catch (RuntimeException e) {
                    Log.w(TAG, "error closing camera", e);
                }
                if (closing != null) {
                    closing.quitSafely();
                }
            });
        }
    }
}
