package webapp;

import java.io.*;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.locks.ReentrantLock;

/** A server-side WebSocket connection (RFC 6455). Sending is thread-safe. */
public final class WebSocket {
    /** Callbacks for a WebSocket route; override what you need. */
    public interface Handler {
        default void onOpen(WebSocket ws) throws Exception {}
        default void onMessage(WebSocket ws, String text) throws Exception {}
        default void onBinary(WebSocket ws, byte[] data) throws Exception {}
        default void onClose(WebSocket ws, int code, String reason) {}
        default void onError(WebSocket ws, Throwable error) { error.printStackTrace(); }
    }

    static final int MAX_MESSAGE = 16 * 1024 * 1024;
    private final Socket socket;
    private final OutputStream out;
    private final Request request;
    private final ReentrantLock sendLock = new ReentrantLock();
    private volatile boolean open = true;
    private volatile int code = 1006;
    private volatile String reason = "";

    WebSocket(Socket socket, OutputStream out, Request request) { this.socket = socket; this.out = out; this.request = request; }

    /** The upgrade request (headers, query, path params). */
    public Request request() { return request; }
    public boolean isOpen() { return open; }
    public void send(String text) { frame(1, text.getBytes(StandardCharsets.UTF_8)); }
    public void send(byte[] data) { frame(2, data); }
    public void close() { close(1000, ""); }

    public void close(int code, String reason) {
        byte[] r = reason.getBytes(StandardCharsets.UTF_8);
        byte[] p = new byte[2 + r.length];
        p[0] = (byte) (code >> 8); p[1] = (byte) code;
        System.arraycopy(r, 0, p, 2, r.length);
        if (open) { this.code = code; this.reason = reason; }
        closeWith(p);
    }

    private void closeWith(byte[] payload) {
        try { frame(8, payload); } catch (UncheckedIOException ignored) {}
        open = false;
        try { socket.close(); } catch (IOException ignored) {}
    }

    private void frame(int opcode, byte[] p) {
        sendLock.lock();
        try {
            if (!open) throw new UncheckedIOException(new IOException("WebSocket is closed"));
            out.write(0x80 | opcode);
            if (p.length < 126) out.write(p.length);
            else if (p.length <= 0xFFFF) { out.write(126); out.write(p.length >> 8); out.write(p.length); }
            else { out.write(127); for (int i = 7; i >= 0; i--) out.write((int) ((long) p.length >> (8 * i))); }
            out.write(p);
            out.flush();
        } catch (IOException e) { throw new UncheckedIOException(e);
        } finally { sendLock.unlock(); }
    }

    void run(Handler h, InputStream input) {
        DataInputStream in = new DataInputStream(input);
        try {
            h.onOpen(this);
            ByteArrayOutputStream msg = new ByteArrayOutputStream();
            int msgOp = 0;
            boolean awaitingPong = false;
            while (open) {
                int b0;
                try { b0 = in.read(); } // the socket timeout is the ping interval
                catch (SocketTimeoutException idle) {
                    if (awaitingPong) break; // no answer to our ping: the peer is gone
                    frame(9, new byte[0]);
                    awaitingPong = true;
                    continue;
                }
                if (b0 < 0) break;
                awaitingPong = false;
                int b1 = in.readUnsignedByte();
                boolean fin = (b0 & 0x80) != 0;
                int op = b0 & 0x0F;
                long len = b1 & 0x7F;
                if (len == 126) len = in.readUnsignedShort(); else if (len == 127) len = in.readLong();
                if ((b1 & 0x80) == 0 || (op >= 8 && (len > 125 || !fin))) { code = 1002; closeWith(new byte[]{0x03, (byte) 0xEA}); break; }
                if (len < 0 || len + msg.size() > MAX_MESSAGE) { code = 1009; closeWith(new byte[]{0x03, (byte) 0xF1}); break; }
                byte[] mask = new byte[4]; in.readFully(mask);
                byte[] p = new byte[(int) len]; in.readFully(p);
                for (int i = 0; i < p.length; i++) p[i] ^= mask[i & 3];
                switch (op) {
                    case 8 -> {
                        code = p.length >= 2 ? ((p[0] & 0xFF) << 8) | (p[1] & 0xFF) : 1005;
                        if (p.length > 2) reason = new String(p, 2, p.length - 2, StandardCharsets.UTF_8);
                        closeWith(p.length >= 2 ? Arrays.copyOf(p, 2) : new byte[0]);
                    }
                    case 9 -> frame(10, p);
                    case 10 -> {}
                    case 0, 1, 2 -> {
                        if (op != 0) { msgOp = op; msg.reset(); } else if (msgOp == 0) { code = 1002; closeWith(new byte[]{0x03, (byte) 0xEA}); continue; }
                        msg.write(p);
                        if (fin) {
                            byte[] data = msg.toByteArray(); int kind = msgOp; msg.reset(); msgOp = 0;
                            try {
                                if (kind == 1) h.onMessage(this, new String(data, StandardCharsets.UTF_8)); else h.onBinary(this, data);
                            } catch (Exception e) { h.onError(this, e); }
                        }
                    }
                    default -> { code = 1002; closeWith(new byte[]{0x03, (byte) 0xEA}); }
                }
            }
        } catch (IOException | UncheckedIOException ignored) {
        } catch (Exception e) { h.onError(this, e); }
        finally {
            open = false;
            try { socket.close(); } catch (IOException ignored) {}
            h.onClose(this, code, reason);
        }
    }
}
