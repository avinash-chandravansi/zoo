package io.twoyi.fakecam;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.view.Surface;

import java.io.IOException;
import java.util.Map;

/**
 * One open camera: stand-in for android.hardware.ICamera (Android 8.1 wire
 * format, see frameworks/av/camera/ICamera.cpp). Pulls NV21 preview frames
 * and JPEG stills from the host and hands them to the client app.
 */
final class CameraDevice extends Binder implements IBinder.DeathRecipient {
    private static final String DESCRIPTOR = "android.hardware.ICamera";
    private static final String CLIENT_DESCRIPTOR = "android.hardware.ICameraClient";

    // ICamera transaction codes.
    private static final int DISCONNECT = FIRST_CALL_TRANSACTION;
    private static final int SET_PREVIEW_TARGET = FIRST_CALL_TRANSACTION + 1;
    private static final int SET_PREVIEW_CALLBACK_FLAG = FIRST_CALL_TRANSACTION + 2;
    private static final int SET_PREVIEW_CALLBACK_TARGET = FIRST_CALL_TRANSACTION + 3;
    private static final int START_PREVIEW = FIRST_CALL_TRANSACTION + 4;
    private static final int STOP_PREVIEW = FIRST_CALL_TRANSACTION + 5;
    private static final int AUTO_FOCUS = FIRST_CALL_TRANSACTION + 6;
    private static final int CANCEL_AUTO_FOCUS = FIRST_CALL_TRANSACTION + 7;
    private static final int TAKE_PICTURE = FIRST_CALL_TRANSACTION + 8;
    private static final int SET_PARAMETERS = FIRST_CALL_TRANSACTION + 9;
    private static final int GET_PARAMETERS = FIRST_CALL_TRANSACTION + 10;
    private static final int SEND_COMMAND = FIRST_CALL_TRANSACTION + 11;
    private static final int CONNECT = FIRST_CALL_TRANSACTION + 12;
    private static final int LOCK = FIRST_CALL_TRANSACTION + 13;
    private static final int UNLOCK = FIRST_CALL_TRANSACTION + 14;
    private static final int PREVIEW_ENABLED = FIRST_CALL_TRANSACTION + 15;
    private static final int START_RECORDING = FIRST_CALL_TRANSACTION + 16;
    private static final int STOP_RECORDING = FIRST_CALL_TRANSACTION + 17;
    private static final int RECORDING_ENABLED = FIRST_CALL_TRANSACTION + 18;
    private static final int RELEASE_RECORDING_FRAME = FIRST_CALL_TRANSACTION + 19;
    private static final int SET_VIDEO_BUFFER_MODE = FIRST_CALL_TRANSACTION + 20;
    private static final int SET_VIDEO_BUFFER_TARGET = FIRST_CALL_TRANSACTION + 21;
    private static final int LAST_CODE = FIRST_CALL_TRANSACTION + 23;

    // ICameraClient transaction codes.
    private static final int NOTIFY_CALLBACK = FIRST_CALL_TRANSACTION;
    private static final int DATA_CALLBACK = FIRST_CALL_TRANSACTION + 1;

    // Message types (system/core/include/system/camera.h).
    private static final int MSG_ERROR = 0x001;
    private static final int MSG_SHUTTER = 0x002;
    private static final int MSG_FOCUS = 0x004;
    private static final int MSG_PREVIEW_FRAME = 0x010;
    private static final int MSG_COMPRESSED_IMAGE = 0x100;
    private static final int MSG_RAW_IMAGE_NOTIFY = 0x200;
    private static final int ERROR_UNKNOWN = 1;

    // Preview callback flag bits.
    private static final int FRAME_CALLBACK_ENABLE = 0x01;
    private static final int FRAME_CALLBACK_ONE_SHOT = 0x02;

    private static final int CMD_SET_DISPLAY_ORIENTATION = 3;
    private static final int CMD_START_FACE_DETECTION = 6;

    // Buffer transforms (android/native_window.h).
    private static final int FLIP_H = 1;
    private static final int FLIP_V = 2;
    private static final int ROT_90 = 4;
    private static final int ROT_180 = 3;
    private static final int ROT_270 = 7;

    private static final int FACING_FRONT = 1;
    private static final int PREVIEW_HEAPS = 3;

    private final int id;
    private final HostLink.CameraDesc desc;
    private final Map<String, String> params;
    private final Object lock = new Object();

    private IBinder client;
    private boolean closed;

    private HostLink link;
    private int streamWidth;
    private int streamHeight;

    private Surface surface;
    private long window;
    private boolean windowConfigured;
    private int displayOrientation;

    private boolean previewing;
    private int callbackFlag;
    private int pictureMessages;

    private final Shm[] previewHeaps = new Shm[PREVIEW_HEAPS];
    private int nextHeap;
    private Shm pictureHeap;
    private long frames;

    CameraDevice(int id, HostLink.CameraDesc desc, IBinder client) {
        this.id = id;
        this.desc = desc;
        this.params = Params.defaults(desc);
        this.client = client;
        try {
            client.linkToDeath(this, 0);
        } catch (RemoteException e) {
            FLog.e("client already gone", e);
        }
    }

    @Override
    public void binderDied() {
        FLog.i("client died, closing camera " + id);
        close();
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        if (code < FIRST_CALL_TRANSACTION || code > LAST_CODE) {
            return super.onTransact(code, data, reply, flags);
        }
        data.enforceInterface(DESCRIPTOR);
        // enforceInterface adopts the caller's StrictMode policy, which may
        // forbid the socket I/O done here on the caller's behalf.
        android.os.StrictMode.setThreadPolicy(android.os.StrictMode.ThreadPolicy.LAX);
        try {
            handle(code, data, reply);
        } catch (RuntimeException e) {
            FLog.e("camera call " + code + " failed", e);
            if (reply != null) {
                reply.setDataPosition(0);
                reply.setDataSize(0);
                reply.writeInt(Wire.INVALID_OPERATION);
            }
        }
        return true;
    }

    private void handle(int code, Parcel data, Parcel reply) {
        switch (code) {
            case DISCONNECT:
                FLog.i("disconnect");
                close();
                reply.writeNoException();
                break;
            case SET_PREVIEW_TARGET:
                setPreviewTarget(data.readStrongBinder());
                reply.writeInt(Wire.OK);
                break;
            case SET_PREVIEW_CALLBACK_FLAG:
                synchronized (lock) {
                    callbackFlag = data.readInt();
                }
                break;
            case SET_PREVIEW_CALLBACK_TARGET:
                // Callback surfaces are not supported; byte-array callbacks are.
                reply.writeInt(data.readStrongBinder() == null ? Wire.OK : Wire.INVALID_OPERATION);
                break;
            case START_PREVIEW:
                reply.writeInt(startPreview());
                break;
            case STOP_PREVIEW:
                stopPreview();
                break;
            case AUTO_FOCUS:
                reply.writeInt(Wire.OK);
                // The host camera focuses continuously; report success.
                notifyClient(MSG_FOCUS, 1, 0);
                break;
            case CANCEL_AUTO_FOCUS:
                reply.writeInt(Wire.OK);
                break;
            case TAKE_PICTURE:
                reply.writeInt(takePicture(data.readInt()));
                break;
            case SET_PARAMETERS:
                reply.writeInt(setParameters(Wire.readString8(data)));
                break;
            case GET_PARAMETERS:
                synchronized (lock) {
                    Wire.writeString8(reply, Params.flatten(params));
                }
                break;
            case SEND_COMMAND: {
                int command = data.readInt();
                int arg1 = data.readInt();
                data.readInt();
                reply.writeInt(sendCommand(command, arg1));
                break;
            }
            case CONNECT: {
                IBinder newClient = data.readStrongBinder();
                synchronized (lock) {
                    if (newClient != null) {
                        client = newClient;
                    }
                }
                reply.writeInt(Wire.OK);
                break;
            }
            case LOCK:
            case UNLOCK:
                reply.writeInt(Wire.OK);
                break;
            case PREVIEW_ENABLED:
                synchronized (lock) {
                    reply.writeInt(previewing ? 1 : 0);
                }
                break;
            case RECORDING_ENABLED:
                reply.writeInt(0);
                break;
            case START_RECORDING:
            case SET_VIDEO_BUFFER_MODE:
            case SET_VIDEO_BUFFER_TARGET:
                // Video recording is not implemented.
                reply.writeInt(Wire.INVALID_OPERATION);
                break;
            case STOP_RECORDING:
            case RELEASE_RECORDING_FRAME:
            default:
                break;
        }
    }

    private void setPreviewTarget(IBinder producer) {
        synchronized (lock) {
            releaseWindowLocked();
            if (producer == null || !NativeWindow.available) {
                return;
            }
            // Build an android.view.Surface around the app's buffer producer,
            // using the Surface parcel layout: name, single-buffered flag, binder.
            Parcel parcel = Parcel.obtain();
            try {
                parcel.writeString("fakecam-preview");
                parcel.writeInt(0);
                parcel.writeStrongBinder(producer);
                parcel.setDataPosition(0);
                surface = Surface.CREATOR.createFromParcel(parcel);
            } finally {
                parcel.recycle();
            }
            window = NativeWindow.attach(surface);
            windowConfigured = false;
            FLog.i("preview target set, window " + (window != 0));
        }
    }

    private void releaseWindowLocked() {
        if (window != 0) {
            NativeWindow.release(window);
            window = 0;
        }
        if (surface != null) {
            surface.release();
            surface = null;
        }
    }

    private int startPreview() {
        synchronized (lock) {
            if (closed) {
                return Wire.INVALID_OPERATION;
            }
            if (previewing) {
                return Wire.OK;
            }
            int[] size = Params.size(params.get("preview-size"));
            if (size == null) {
                return Wire.BAD_VALUE;
            }
            try {
                if (link != null && (size[0] != streamWidth || size[1] != streamHeight)) {
                    closeLinkLocked();
                }
                if (link == null) {
                    openLinkLocked(size[0], size[1]);
                }
                link.send("START");
            } catch (IOException e) {
                FLog.e("could not start host camera", e);
                closeLinkLocked();
                return Wire.INVALID_OPERATION;
            }
            windowConfigured = false;
            previewing = true;
            frames = 0;
            FLog.i("preview started " + size[0] + "x" + size[1]);
            return Wire.OK;
        }
    }

    private void openLinkLocked(int width, int height) throws IOException {
        HostLink opened = new HostLink();
        try {
            opened.setTimeout(8000);
            opened.send("OPEN " + id + " " + width + " " + height);
            HostLink.Message reply = opened.read(null);
            if (reply.type != 'O' || reply.a != 0) {
                throw new IOException("host refused to open camera, status " + reply.a
                        + " " + new String(reply.payload));
            }
            opened.setTimeout(0);
        } catch (IOException e) {
            opened.close();
            throw e;
        }
        link = opened;
        streamWidth = width;
        streamHeight = height;
        final HostLink reading = opened;
        Thread reader = new Thread(() -> readLoop(reading), "fakecam-reader");
        reader.setDaemon(true);
        reader.start();
    }

    private void closeLinkLocked() {
        if (link != null) {
            link.close();
            link = null;
        }
    }

    private void stopPreview() {
        synchronized (lock) {
            if (!previewing) {
                return;
            }
            previewing = false;
            try {
                if (link != null) {
                    link.send("STOP");
                }
            } catch (IOException e) {
                closeLinkLocked();
            }
            FLog.i("preview stopped after " + frames + " frame(s)");
        }
    }

    private int takePicture(int messages) {
        synchronized (lock) {
            if (closed) {
                return Wire.INVALID_OPERATION;
            }
            try {
                if (link == null) {
                    int[] size = Params.size(params.get("preview-size"));
                    openLinkLocked(size[0], size[1]);
                }
                int rotation = 0;
                try {
                    rotation = Integer.parseInt(params.get("rotation"));
                } catch (RuntimeException ignored) {
                }
                pictureMessages = messages;
                // API1: preview stops when a picture is taken.
                previewing = false;
                link.send("SHOT " + rotation);
            } catch (IOException e) {
                FLog.e("could not request a picture", e);
                closeLinkLocked();
                return Wire.INVALID_OPERATION;
            }
        }
        FLog.i("picture requested");
        return Wire.OK;
    }

    private int setParameters(String flattened) {
        synchronized (lock) {
            String before = params.get("preview-size");
            Params.merge(params, flattened);
            String requested = params.get("preview-size");
            if (!("," + Params.PREVIEW_SIZES + ",").contains("," + requested + ",")) {
                params.put("preview-size", before);
                FLog.i("rejected preview size " + requested);
                return Wire.BAD_VALUE;
            }
            // Only one picture size exists; keep reporting the real one.
            params.put("picture-size", desc.pictureWidth + "x" + desc.pictureHeight);
            return Wire.OK;
        }
    }

    private int sendCommand(int command, int arg1) {
        if (command == CMD_SET_DISPLAY_ORIENTATION) {
            if (arg1 != 0 && arg1 != 90 && arg1 != 180 && arg1 != 270) {
                return Wire.BAD_VALUE;
            }
            synchronized (lock) {
                displayOrientation = arg1;
                windowConfigured = false;
            }
            return Wire.OK;
        }
        if (command == CMD_START_FACE_DETECTION) {
            return Wire.BAD_VALUE; // not supported
        }
        return Wire.OK;
    }

    /** Same mapping as the real camera service: front cameras are mirrored. */
    private int transformLocked() {
        boolean mirror = desc.facing == FACING_FRONT;
        switch (displayOrientation) {
            case 90:
                return mirror ? (FLIP_H | ROT_90) : ROT_90;
            case 180:
                return mirror ? FLIP_V : ROT_180;
            case 270:
                return mirror ? (FLIP_V | ROT_90) : ROT_270;
            default:
                return mirror ? FLIP_H : 0;
        }
    }

    private void readLoop(HostLink reading) {
        byte[] frame = null;
        try {
            while (true) {
                HostLink.Message message = reading.read(frame);
                switch (message.type) {
                    case 'F':
                        frame = message.payload;
                        onFrame(reading, frame, message.a, message.b);
                        break;
                    case 'J':
                        onPicture(reading, message.payload);
                        break;
                    case 'E':
                        FLog.i("host camera error: " + new String(message.payload));
                        notifyClient(MSG_ERROR, ERROR_UNKNOWN, 0);
                        break;
                    default:
                        throw new IOException("unknown message " + message.type);
                }
            }
        } catch (IOException e) {
            synchronized (lock) {
                if (link == reading) {
                    FLog.e("host link lost", e);
                    link = null;
                    previewing = false;
                }
            }
            reading.close();
        }
    }

    private void onFrame(HostLink from, byte[] nv21, int width, int height) {
        Shm callbackHeap = null;
        synchronized (lock) {
            if (link != from || !previewing || closed) {
                return;
            }
            frames++;
            if (window != 0) {
                if (!windowConfigured) {
                    int err = NativeWindow.configure(window, width, height, transformLocked());
                    windowConfigured = true;
                    FLog.i("window configured " + width + "x" + height + " transform "
                            + transformLocked() + " result " + err);
                }
                int err = NativeWindow.draw(window, nv21, width, height);
                if (err != 0 && frames < 5) {
                    FLog.i("draw failed: " + err);
                }
            }
            if ((callbackFlag & FRAME_CALLBACK_ENABLE) != 0) {
                try {
                    Shm heap = previewHeaps[nextHeap];
                    if (heap == null || heap.capacity() < nv21.length) {
                        if (heap != null) {
                            heap.close();
                        }
                        heap = new Shm(nv21.length);
                        previewHeaps[nextHeap] = heap;
                    }
                    nextHeap = (nextHeap + 1) % PREVIEW_HEAPS;
                    heap.set(nv21, nv21.length);
                    callbackHeap = heap;
                } catch (Exception e) {
                    FLog.e("preview callback buffer failed", e);
                }
                if ((callbackFlag & FRAME_CALLBACK_ONE_SHOT) != 0) {
                    callbackFlag &= ~(FRAME_CALLBACK_ENABLE | FRAME_CALLBACK_ONE_SHOT);
                }
            }
            if (frames == 1) {
                FLog.i("first frame " + width + "x" + height);
            }
        }
        if (callbackHeap != null) {
            sendData(MSG_PREVIEW_FRAME, callbackHeap.memory);
        }
    }

    private void onPicture(HostLink from, byte[] jpeg) {
        int messages;
        Shm heap;
        synchronized (lock) {
            if (link != from || closed) {
                return;
            }
            messages = pictureMessages;
            try {
                if (pictureHeap != null) {
                    pictureHeap.close();
                }
                pictureHeap = new Shm(jpeg.length);
                pictureHeap.set(jpeg, jpeg.length);
                heap = pictureHeap;
            } catch (Exception e) {
                FLog.e("picture buffer failed", e);
                heap = null;
            }
        }
        FLog.i("picture received, " + jpeg.length + " bytes");
        if (heap == null) {
            notifyClient(MSG_ERROR, ERROR_UNKNOWN, 0);
            return;
        }
        if ((messages & MSG_SHUTTER) != 0) {
            notifyClient(MSG_SHUTTER, 0, 0);
        }
        if ((messages & MSG_RAW_IMAGE_NOTIFY) != 0) {
            notifyClient(MSG_RAW_IMAGE_NOTIFY, 0, 0);
        }
        if ((messages & MSG_COMPRESSED_IMAGE) != 0) {
            sendData(MSG_COMPRESSED_IMAGE, heap.memory);
        }
    }

    private IBinder clientOrNull() {
        synchronized (lock) {
            return closed ? null : client;
        }
    }

    private void notifyClient(int message, int ext1, int ext2) {
        IBinder target = clientOrNull();
        if (target == null) {
            return;
        }
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(CLIENT_DESCRIPTOR);
            data.writeInt(message);
            data.writeInt(ext1);
            data.writeInt(ext2);
            target.transact(NOTIFY_CALLBACK, data, null, FLAG_ONEWAY);
        } catch (RemoteException e) {
            FLog.e("notify failed", e);
        } finally {
            data.recycle();
        }
    }

    private void sendData(int message, IBinder memory) {
        IBinder target = clientOrNull();
        if (target == null) {
            return;
        }
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(CLIENT_DESCRIPTOR);
            data.writeInt(message);
            data.writeStrongBinder(memory);
            target.transact(DATA_CALLBACK, data, null, FLAG_ONEWAY);
        } catch (RemoteException e) {
            FLog.e("data callback failed", e);
        } finally {
            data.recycle();
        }
    }

    void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            previewing = false;
            closeLinkLocked();
            releaseWindowLocked();
            for (int i = 0; i < previewHeaps.length; i++) {
                if (previewHeaps[i] != null) {
                    previewHeaps[i].close();
                    previewHeaps[i] = null;
                }
            }
            if (pictureHeap != null) {
                pictureHeap.close();
                pictureHeap = null;
            }
            try {
                client.unlinkToDeath(this, 0);
            } catch (RuntimeException ignored) {
            }
        }
    }
}
