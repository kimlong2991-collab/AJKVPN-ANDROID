package com.ajkvpn.kh.core;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.SecureRandom;

/** Client side WebSocket (RFC 6455) carrying binary frames. Mirrors ajk/transport.py WSStream. */
final class WsStream implements Stream {
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final SecureRandom RND = new SecureRandom();

    private final Socket sock;
    private final DataInputStream in;
    private final OutputStream out;
    private final Object wlock = new Object();
    private byte[] cur = new byte[0];
    private int curOff = 0;
    private volatile boolean closed;

    private WsStream(Socket s, DataInputStream din) throws IOException {
        this.sock = s;
        this.in = din;
        this.out = s.getOutputStream();
    }

    /** The server (or a CDN in front of it) did not switch protocols. XHTTP can be used instead. */
    static final class UpgradeRefused extends IOException {
        UpgradeRefused(String m) { super(m); }
    }

    static WsStream open(Profile p) throws IOException {
        byte[] kb = new byte[16];
        RND.nextBytes(kb);
        String key = B64.encode(kb);
        Transport.Link link = Transport.dial(p, key);
        Socket s = link.sock;
        try {
            DataInputStream din;
            String head;
            if (link.head != null) {                    // the handshake went out inside the payload
                head = link.head;
                din = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));
                key = link.key;
            } else {
                String req = "GET " + p.path + " HTTP/1.1\r\nHost: " + p.hostHeader() + "\r\nUpgrade: websocket\r\n"
                        + "Connection: Upgrade\r\nSec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n"
                        + "Origin: " + (p.isTls() ? "https://" : "http://") + p.hostHeader() + "\r\n"
                        + "Pragma: no-cache\r\nCache-Control: no-cache\r\n"
                        + "User-Agent: Mozilla/5.0\r\n\r\n";
                OutputStream o = s.getOutputStream();
                o.write(req.getBytes("ISO-8859-1"));
                o.flush();
                din = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));
                s.setSoTimeout(15000);
                head = Transport.readHead(din);
                s.setSoTimeout(0);
            }
            if (!Transport.statusIs(head, "101")) {
                int nl = head.indexOf("\r\n");
                throw new UpgradeRefused("websocket upgrade refused: " + (nl > 0 ? head.substring(0, nl) : head));
            }
            MessageDigest sha = MessageDigest.getInstance("SHA-1");
            String accept = B64.encode(sha.digest((key + GUID).getBytes("ISO-8859-1")));
            if (!head.contains(accept)) throw new IOException("bad websocket accept key");
            return new WsStream(s, din);
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) { }
            throw e;
        } catch (java.security.NoSuchAlgorithmException e) {
            try { s.close(); } catch (IOException ignored) { }
            throw new IOException(e.toString());
        }
    }

    // ------------------------------------------------------------------ framing
    private static byte[] frame(int op, byte[] payload, int off, int len) {
        int hdr = 2 + 4 + (len < 126 ? 0 : len < 65536 ? 2 : 8);
        byte[] f = new byte[hdr + len];
        f[0] = (byte) (0x80 | op);
        int p = 1;
        if (len < 126) f[p++] = (byte) (0x80 | len);
        else if (len < 65536) { f[p++] = (byte) (0x80 | 126); f[p++] = (byte) (len >> 8); f[p++] = (byte) len; }
        else {
            f[p++] = (byte) (0x80 | 127);
            for (int i = 7; i >= 0; i--) f[p++] = (byte) (((long) len) >>> (8 * i));
        }
        byte[] mk = new byte[4];
        RND.nextBytes(mk);
        System.arraycopy(mk, 0, f, p, 4);
        p += 4;
        final byte m0 = mk[0], m1 = mk[1], m2 = mk[2], m3 = mk[3];
        int i = 0;
        for (int end = len & ~3; i < end; i += 4) {           // 4 bytes per step: the per-byte "& 3" was the hot spot
            f[p + i] = (byte) (payload[off + i] ^ m0);
            f[p + i + 1] = (byte) (payload[off + i + 1] ^ m1);
            f[p + i + 2] = (byte) (payload[off + i + 2] ^ m2);
            f[p + i + 3] = (byte) (payload[off + i + 3] ^ m3);
        }
        for (; i < len; i++) f[p + i] = (byte) (payload[off + i] ^ mk[i & 3]);
        return f;
    }

    private void fill() throws IOException {
        while (true) {
            int b1 = in.readUnsignedByte();
            int b2 = in.readUnsignedByte();
            int op = b1 & 0x0f;
            long ln = b2 & 0x7f;
            if (ln == 126) ln = in.readUnsignedShort();
            else if (ln == 127) ln = in.readLong();
            if (ln < 0 || ln > (1 << 24)) throw new IOException("ws frame too large");
            byte[] mk = null;
            if ((b2 & 0x80) != 0) { mk = new byte[4]; in.readFully(mk); }
            byte[] data = new byte[(int) ln];
            if (ln > 0) in.readFully(data);
            if (mk != null) for (int i = 0; i < data.length; i++) data[i] ^= mk[i & 3];
            if (op == 0x0 || op == 0x1 || op == 0x2) {
                if (data.length == 0) continue;
                cur = data;
                curOff = 0;
                return;
            }
            if (op == 0x8) throw new EOFException("websocket closed by server");
            if (op == 0x9) {
                byte[] pong = frame(0xA, data, 0, data.length);
                synchronized (wlock) { out.write(pong); out.flush(); }
            }
        }
    }

    @Override public void readFully(byte[] b, int off, int len) throws IOException {
        int done = 0;
        while (done < len) {
            if (curOff >= cur.length) fill();
            int n = Math.min(len - done, cur.length - curOff);
            System.arraycopy(cur, curOff, b, off + done, n);
            curOff += n;
            done += n;
        }
    }

    byte[] readSome() throws IOException {
        while (curOff >= cur.length) fill();
        byte[] r = java.util.Arrays.copyOfRange(cur, curOff, cur.length);
        curOff = cur.length;
        return r;
    }

    @Override public void write(byte[] b, int off, int len) throws IOException {
        if (closed) throw new IOException("stream closed");
        byte[] f = frame(0x2, b, off, len);
        synchronized (wlock) {
            writing = true;
            try {
                out.write(f);
                out.flush();
            } finally {
                writing = false;
            }
        }
    }

    /** A write is running, maybe stuck on a dead network: close() must not wait behind it. */
    private volatile boolean writing;

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (!writing) try {
            byte[] f = frame(0x8, new byte[0], 0, 0);
            synchronized (wlock) { out.write(f); out.flush(); }
        } catch (Exception ignored) { }
        try { sock.close(); } catch (IOException ignored) { }
    }

    @Override public void lowLatency() { Transport.lowLatency(sock); }

    @Override public Socket socket(boolean up) { return sock; }
}
