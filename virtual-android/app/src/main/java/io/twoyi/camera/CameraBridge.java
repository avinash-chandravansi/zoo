/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package io.twoyi.camera;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.util.Log;
import android.util.Size;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Serves the phone's real cameras to the virtual phone over a loopback
 * socket. The stand-in camera service inside the virtual phone (fakecam/)
 * is the only client.
 *
 * Protocol: the client sends text lines (LIST, OPEN index width height,
 * START, STOP, SHOT rotation, CLOSE). Every answer is a framed message:
 * type (1 byte), a (int), b (int), payload length (int), payload.
 *   'L' a=camera count; payload = per camera: facing, orientation, picture width, picture height
 *   'O' a=status (0 ok); payload = error text
 *   'F' a=width b=height; payload = NV21 preview frame
 *   'J' payload = JPEG still
 *   'E' payload = error text
 */
public final class CameraBridge {
    private static final String TAG = "CameraBridge";
    public static final int PORT = 47231;

    /** A camera offered to the virtual phone. Index 0 is the back camera when there is one. */
    static final class Entry {
        String cameraId;
        int facing; // 0 back, 1 front, as in android.hardware.Camera.CameraInfo
        int orientation;
        Size picture;
    }

    private static boolean started;

    private CameraBridge() {
    }

    public static synchronized void start(Context context) {
        if (started) {
            return;
        }
        started = true;
        Context app = context.getApplicationContext();
        Thread thread = new Thread(() -> serve(app), "camera-bridge");
        thread.setDaemon(true);
        thread.start();
    }

    private static void serve(Context context) {
        try (ServerSocket server = new ServerSocket(PORT, 4, InetAddress.getByName("127.0.0.1"))) {
            Log.i(TAG, "listening on " + PORT);
            while (true) {
                Socket socket = server.accept();
                Thread thread = new Thread(() -> handle(context, socket), "camera-bridge-client");
                thread.setDaemon(true);
                thread.start();
            }
        } catch (IOException e) {
            Log.e(TAG, "camera bridge stopped", e);
        }
    }

    static boolean hasPermission(Context context) {
        return context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    /** Back camera first, then front; one of each at most. */
    static List<Entry> listCameras(Context context) {
        List<Entry> result = new ArrayList<>();
        CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        if (manager == null) {
            return result;
        }
        try {
            Entry back = null;
            Entry front = null;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics chars = manager.getCameraCharacteristics(id);
                Integer lens = chars.get(CameraCharacteristics.LENS_FACING);
                Integer orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
                StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (lens == null || map == null) {
                    continue;
                }
                Size picture = choosePictureSize(map.getOutputSizes(ImageFormat.JPEG));
                if (picture == null) {
                    continue;
                }
                Entry entry = new Entry();
                entry.cameraId = id;
                entry.orientation = orientation == null ? 90 : orientation;
                entry.picture = picture;
                if (lens == CameraCharacteristics.LENS_FACING_BACK && back == null) {
                    entry.facing = 0;
                    back = entry;
                } else if (lens == CameraCharacteristics.LENS_FACING_FRONT && front == null) {
                    entry.facing = 1;
                    front = entry;
                }
            }
            if (back != null) {
                result.add(back);
            }
            if (front != null) {
                result.add(front);
            }
        } catch (Exception e) {
            Log.e(TAG, "cannot list cameras", e);
        }
        return result;
    }

    /** Largest 4:3 JPEG size up to about 8 megapixels; any size if no 4:3 one exists. */
    private static Size choosePictureSize(Size[] sizes) {
        if (sizes == null) {
            return null;
        }
        final long maxPixels = 8_500_000L;
        Size best = null;
        Size fallback = null;
        for (Size size : sizes) {
            long pixels = (long) size.getWidth() * size.getHeight();
            if (pixels > maxPixels) {
                continue;
            }
            if (fallback == null || pixels > (long) fallback.getWidth() * fallback.getHeight()) {
                fallback = size;
            }
            if (size.getWidth() * 3 == size.getHeight() * 4
                    && (best == null || pixels > (long) best.getWidth() * best.getHeight())) {
                best = size;
            }
        }
        return best != null ? best : fallback;
    }

    private static void handle(Context context, Socket socket) {
        CameraSession session = null;
        try (Socket s = socket) {
            s.setTcpNoDelay(true);
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
            Sender sender = new Sender(new DataOutputStream(s.getOutputStream()));
            String line;
            while ((line = in.readLine()) != null) {
                String[] parts = line.trim().split(" ");
                switch (parts[0]) {
                    case "LIST": {
                        List<Entry> cameras = hasPermission(context) ? listCameras(context) : new ArrayList<>();
                        ByteBuffer payload = ByteBuffer.allocate(cameras.size() * 16);
                        for (Entry entry : cameras) {
                            payload.putInt(entry.facing).putInt(entry.orientation)
                                    .putInt(entry.picture.getWidth()).putInt(entry.picture.getHeight());
                        }
                        Log.i(TAG, "LIST -> " + cameras.size() + " camera(s), permission " + hasPermission(context));
                        sender.send('L', cameras.size(), 0, payload.array(), payload.position());
                        break;
                    }
                    case "OPEN": {
                        if (session != null) {
                            session.close();
                            session = null;
                        }
                        String error;
                        try {
                            List<Entry> cameras = listCameras(context);
                            int index = Integer.parseInt(parts[1]);
                            if (!hasPermission(context)) {
                                error = "camera permission not granted to the host app";
                            } else if (index < 0 || index >= cameras.size()) {
                                error = "no such camera";
                            } else {
                                session = new CameraSession(context, cameras.get(index),
                                        Integer.parseInt(parts[2]), Integer.parseInt(parts[3]), sender);
                                error = session.open();
                                if (error != null) {
                                    session.close();
                                    session = null;
                                }
                            }
                        } catch (RuntimeException e) {
                            Log.e(TAG, "OPEN failed", e);
                            error = String.valueOf(e);
                        }
                        Log.i(TAG, line + " -> " + (error == null ? "ok" : error));
                        byte[] text = (error == null ? "" : error).getBytes(StandardCharsets.UTF_8);
                        sender.send('O', error == null ? 0 : 1, 0, text, text.length);
                        break;
                    }
                    case "START":
                        if (session != null) {
                            session.startPreview();
                        }
                        break;
                    case "STOP":
                        if (session != null) {
                            session.stopPreview();
                        }
                        break;
                    case "SHOT":
                        if (session != null) {
                            session.takePicture(parts.length > 1 ? Integer.parseInt(parts[1]) : 0);
                        }
                        break;
                    case "CLOSE":
                        return;
                    default:
                        Log.w(TAG, "unknown command: " + line);
                        break;
                }
            }
        } catch (IOException | RuntimeException e) {
            Log.i(TAG, "client connection ended: " + e);
        } finally {
            if (session != null) {
                session.close();
            }
        }
    }

    /** Serializes framed messages onto one socket from several threads. */
    static final class Sender {
        private final DataOutputStream out;
        private volatile boolean broken;

        Sender(DataOutputStream out) {
            this.out = out;
        }

        synchronized void send(int type, int a, int b, byte[] payload, int length) {
            if (broken) {
                return;
            }
            try {
                out.writeByte(type);
                out.writeInt(a);
                out.writeInt(b);
                out.writeInt(length);
                out.write(payload, 0, length);
                out.flush();
            } catch (IOException e) {
                broken = true;
            }
        }

        void sendError(String message) {
            byte[] text = message.getBytes(StandardCharsets.UTF_8);
            send('E', 0, 0, text, text.length);
        }
    }
}
