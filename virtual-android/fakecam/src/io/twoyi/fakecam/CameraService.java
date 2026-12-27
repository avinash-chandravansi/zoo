package io.twoyi.fakecam;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

import java.util.ArrayList;
import java.util.List;

/**
 * Stand-in for android.hardware.ICameraService (Android 8.1 wire format).
 * Exposes the host's cameras as old-style (API1) devices; the framework's
 * own compatibility layer then provides the camera2 API on top of them.
 */
final class CameraService extends Binder {
    private static final String DESCRIPTOR = "android.hardware.ICameraService";

    // Transaction codes: order of methods in ICameraService.aidl.
    private static final int GET_NUMBER_OF_CAMERAS = FIRST_CALL_TRANSACTION;
    private static final int GET_CAMERA_INFO = FIRST_CALL_TRANSACTION + 1;
    private static final int CONNECT = FIRST_CALL_TRANSACTION + 2;
    private static final int CONNECT_DEVICE = FIRST_CALL_TRANSACTION + 3;
    private static final int CONNECT_LEGACY = FIRST_CALL_TRANSACTION + 4;
    private static final int ADD_LISTENER = FIRST_CALL_TRANSACTION + 5;
    private static final int REMOVE_LISTENER = FIRST_CALL_TRANSACTION + 6;
    private static final int GET_CAMERA_CHARACTERISTICS = FIRST_CALL_TRANSACTION + 7;
    private static final int GET_VENDOR_TAG_DESCRIPTOR = FIRST_CALL_TRANSACTION + 8;
    private static final int GET_VENDOR_TAG_CACHE = FIRST_CALL_TRANSACTION + 9;
    private static final int GET_LEGACY_PARAMETERS = FIRST_CALL_TRANSACTION + 10;
    private static final int SUPPORTS_CAMERA_API = FIRST_CALL_TRANSACTION + 11;
    private static final int SET_TORCH_MODE = FIRST_CALL_TRANSACTION + 12;
    private static final int NOTIFY_SYSTEM_EVENT = FIRST_CALL_TRANSACTION + 13;

    private static final int ERROR_ILLEGAL_ARGUMENT = 3;
    private static final int ERROR_INVALID_OPERATION = 10;
    private static final int STATUS_PRESENT = 1;
    private static final int API_VERSION_1 = 1;

    private final Object lock = new Object();
    private HostLink.CameraDesc[] cameras;
    private CameraDevice active;
    /** Held only so the listeners' binders stay alive; camera status never changes. */
    private final List<IBinder> listeners = new ArrayList<>();

    /** The host's cameras; empty while the host bridge cannot be reached. */
    private HostLink.CameraDesc[] cameras() {
        synchronized (lock) {
            if (cameras == null) {
                try {
                    HostLink.CameraDesc[] found = HostLink.list();
                    FLog.i("host reports " + found.length + " camera(s)");
                    if (found.length == 0) {
                        // Usually the host app has no camera permission yet; ask again next time.
                        return found;
                    }
                    cameras = found;
                } catch (Exception e) {
                    FLog.e("host camera bridge not reachable", e);
                    return new HostLink.CameraDesc[0];
                }
            }
            return cameras;
        }
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        if (code < FIRST_CALL_TRANSACTION || code > NOTIFY_SYSTEM_EVENT) {
            return super.onTransact(code, data, reply, flags);
        }
        data.enforceInterface(DESCRIPTOR);
        // enforceInterface adopts the caller's StrictMode policy, which may
        // forbid the socket I/O done here on the caller's behalf.
        android.os.StrictMode.setThreadPolicy(android.os.StrictMode.ThreadPolicy.LAX);
        try {
            handle(code, data, reply);
        } catch (RuntimeException e) {
            FLog.e("service call " + code + " failed", e);
            if (reply != null) {
                reply.setDataPosition(0);
                reply.setDataSize(0);
                Wire.writeServiceError(reply, ERROR_INVALID_OPERATION, String.valueOf(e));
            }
        }
        return true;
    }

    private void handle(int code, Parcel data, Parcel reply) {
        switch (code) {
            case GET_NUMBER_OF_CAMERAS: {
                reply.writeNoException();
                reply.writeInt(cameras().length);
                break;
            }
            case GET_CAMERA_INFO: {
                HostLink.CameraDesc desc = camera(data.readInt());
                if (desc == null) {
                    Wire.writeServiceError(reply, ERROR_ILLEGAL_ARGUMENT, "unknown camera");
                    break;
                }
                reply.writeNoException();
                reply.writeInt(1); // non-null parcelable
                reply.writeInt(desc.facing);
                reply.writeInt(desc.orientation);
                break;
            }
            case CONNECT:
            case CONNECT_LEGACY: {
                IBinder client = data.readStrongBinder();
                int id = data.readInt();
                if (code == CONNECT_LEGACY) {
                    data.readInt(); // requested HAL version; this is always an API1 device
                }
                String packageName = data.readString();
                HostLink.CameraDesc desc = camera(id);
                if (desc == null || client == null) {
                    Wire.writeServiceError(reply, ERROR_ILLEGAL_ARGUMENT, "unknown camera");
                    break;
                }
                CameraDevice device;
                synchronized (lock) {
                    if (active != null) {
                        FLog.i("closing camera for previous client");
                        active.close();
                    }
                    device = new CameraDevice(id, desc, client);
                    active = device;
                }
                FLog.i("camera " + id + " opened by " + packageName);
                reply.writeNoException();
                reply.writeStrongBinder(device);
                break;
            }
            case ADD_LISTENER: {
                IBinder listener = data.readStrongBinder();
                synchronized (lock) {
                    if (listener != null) {
                        listeners.add(listener);
                    }
                }
                HostLink.CameraDesc[] list = cameras();
                reply.writeNoException();
                reply.writeInt(list.length);
                for (int i = 0; i < list.length; i++) {
                    reply.writeInt(1); // non-null parcelable
                    reply.writeString(String.valueOf(i));
                    reply.writeInt(STATUS_PRESENT);
                }
                break;
            }
            case REMOVE_LISTENER: {
                IBinder listener = data.readStrongBinder();
                synchronized (lock) {
                    listeners.remove(listener);
                }
                reply.writeNoException();
                break;
            }
            case GET_VENDOR_TAG_DESCRIPTOR:
            case GET_VENDOR_TAG_CACHE: {
                reply.writeNoException();
                reply.writeInt(1); // non-null parcelable
                reply.writeInt(0); // no vendor tags
                break;
            }
            case GET_LEGACY_PARAMETERS: {
                HostLink.CameraDesc desc = camera(data.readInt());
                if (desc == null) {
                    Wire.writeServiceError(reply, ERROR_ILLEGAL_ARGUMENT, "unknown camera");
                    break;
                }
                reply.writeNoException();
                reply.writeString(Params.flatten(Params.defaults(desc)));
                break;
            }
            case SUPPORTS_CAMERA_API: {
                data.readString();
                int api = data.readInt();
                reply.writeNoException();
                reply.writeInt(api == API_VERSION_1 ? 1 : 0);
                break;
            }
            case NOTIFY_SYSTEM_EVENT:
                break; // one-way, nothing to do
            case CONNECT_DEVICE:
            case GET_CAMERA_CHARACTERISTICS:
            case SET_TORCH_MODE:
            default:
                Wire.writeServiceError(reply, ERROR_INVALID_OPERATION, "not supported");
                break;
        }
    }

    private HostLink.CameraDesc camera(int id) {
        HostLink.CameraDesc[] list = cameras();
        return id >= 0 && id < list.length ? list[id] : null;
    }
}
