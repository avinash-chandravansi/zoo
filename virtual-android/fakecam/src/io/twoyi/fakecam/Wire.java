package io.twoyi.fakecam;

import android.os.Parcel;

import java.nio.charset.StandardCharsets;

/** Parcel helpers for the pieces of the C++ binder protocol Java has no API for. */
final class Wire {
    static final int OK = 0;
    static final int BAD_VALUE = -22;
    static final int INVALID_OPERATION = -38;

    /** android.os.Parcel's code for a ServiceSpecificException. */
    private static final int EX_SERVICE_SPECIFIC = -8;

    private Wire() {
    }

    /** Writes a C++ String8: length, then the bytes plus a NUL, padded to 4 bytes. */
    static void writeString8(Parcel parcel, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        parcel.writeInt(bytes.length);
        if (bytes.length == 0) {
            return;
        }
        int padded = (bytes.length + 1 + 3) & ~3;
        byte[] block = new byte[padded];
        System.arraycopy(bytes, 0, block, 0, bytes.length);
        for (int i = 0; i < padded; i += 4) {
            parcel.writeInt((block[i] & 0xff) | (block[i + 1] & 0xff) << 8
                    | (block[i + 2] & 0xff) << 16 | (block[i + 3] & 0xff) << 24);
        }
    }

    static String readString8(Parcel parcel) {
        int length = parcel.readInt();
        if (length <= 0 || length > parcel.dataAvail()) {
            return "";
        }
        int padded = (length + 1 + 3) & ~3;
        byte[] block = new byte[padded];
        for (int i = 0; i < padded; i += 4) {
            int word = parcel.readInt();
            block[i] = (byte) word;
            block[i + 1] = (byte) (word >> 8);
            block[i + 2] = (byte) (word >> 16);
            block[i + 3] = (byte) (word >> 24);
        }
        return new String(block, 0, length, StandardCharsets.UTF_8);
    }

    /** Reply for an AIDL call that fails with a service-specific error code. */
    static void writeServiceError(Parcel reply, int code, String message) {
        reply.writeInt(EX_SERVICE_SPECIFIC);
        reply.writeString(message);
        reply.writeInt(code);
    }
}
