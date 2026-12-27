package io.twoyi.fakecam;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Connection to the camera bridge in the host app. The guest sends text
 * commands; the host answers with framed messages:
 * type (1 byte), a (int), b (int), length (int), payload.
 */
final class HostLink implements Closeable {
    static final int PORT = 47231;

    static final class Message {
        int type;
        int a;
        int b;
        byte[] payload;
    }

    static final class CameraDesc {
        int facing;      // 0 back, 1 front (same values as android.hardware.Camera.CameraInfo)
        int orientation; // sensor orientation in degrees
        int pictureWidth;
        int pictureHeight;
    }

    private final Socket socket = new Socket();
    private final DataInputStream in;
    private final OutputStream out;

    HostLink() throws IOException {
        socket.connect(new InetSocketAddress("127.0.0.1", PORT), 2000);
        socket.setTcpNoDelay(true);
        in = new DataInputStream(socket.getInputStream());
        out = socket.getOutputStream();
    }

    synchronized void send(String command) throws IOException {
        out.write((command + "\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    /** Blocks for the next message. A frame payload is reused via {@code reuse} when it fits. */
    Message read(byte[] reuse) throws IOException {
        Message message = new Message();
        message.type = in.readUnsignedByte();
        message.a = in.readInt();
        message.b = in.readInt();
        int length = in.readInt();
        if (length < 0 || length > 64 * 1024 * 1024) {
            throw new IOException("bad message length " + length);
        }
        message.payload = (reuse != null && reuse.length == length) ? reuse : new byte[length];
        in.readFully(message.payload);
        return message;
    }

    /** Asks the host which cameras it has. Uses its own short connection. */
    static CameraDesc[] list() throws IOException {
        try (HostLink link = new HostLink()) {
            link.socket.setSoTimeout(5000);
            link.send("LIST");
            Message message = link.read(null);
            if (message.type != 'L') {
                throw new IOException("unexpected reply " + (char) message.type);
            }
            CameraDesc[] cameras = new CameraDesc[message.a];
            java.nio.ByteBuffer data = java.nio.ByteBuffer.wrap(message.payload);
            for (int i = 0; i < cameras.length; i++) {
                CameraDesc desc = new CameraDesc();
                desc.facing = data.getInt();
                desc.orientation = data.getInt();
                desc.pictureWidth = data.getInt();
                desc.pictureHeight = data.getInt();
                cameras[i] = desc;
            }
            return cameras;
        }
    }

    void setTimeout(int millis) throws IOException {
        socket.setSoTimeout(millis);
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
