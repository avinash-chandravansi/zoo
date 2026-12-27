package io.twoyi.fakecam;

import android.os.Binder;
import android.os.MemoryFile;
import android.os.Parcel;

import java.io.FileDescriptor;
import java.io.IOException;

/**
 * A block of shared memory published the way the C++ camera client expects:
 * an IMemory binder that points into an IMemoryHeap binder backed by ashmem.
 */
final class Shm {
    private static final int FIRST_CALL = Binder.FIRST_CALL_TRANSACTION;

    private final MemoryFile file;
    private final FileDescriptor fd;
    private final int capacity;
    private volatile int used;

    final Binder memory = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws android.os.RemoteException {
            if (code == FIRST_CALL) { // GET_MEMORY
                data.enforceInterface("android.utils.IMemory");
                reply.writeStrongBinder(heap);
                reply.writeInt(0); // offset
                reply.writeInt(used);
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    };

    private final Binder heap = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws android.os.RemoteException {
            if (code == FIRST_CALL) { // HEAP_ID
                data.enforceInterface("android.utils.IMemoryHeap");
                reply.writeFileDescriptor(fd);
                reply.writeInt(capacity);
                reply.writeInt(0); // flags: read-write
                reply.writeInt(0); // offset
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    };

    Shm(int capacity) throws Exception {
        this.capacity = capacity;
        this.file = new MemoryFile("fakecam", capacity);
        this.fd = (FileDescriptor) MemoryFile.class.getMethod("getFileDescriptor").invoke(file);
    }

    int capacity() {
        return capacity;
    }

    void set(byte[] bytes, int length) throws IOException {
        file.writeBytes(bytes, 0, 0, length);
        used = length;
    }

    void close() {
        file.close();
    }
}
