package com.ajkvpn.kh.core;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;

/**
 * HTTPUpgrade transport (Xray-style): a plain HTTP/1.1 upgrade handshake, then the raw
 * TCP/TLS connection carries AJK frames with no extra framing. Simple and CDN-friendly.
 */
final class HttpUpgradeStream implements Stream {
    private final Socket sock;
    private final DataInputStream in;
    private final OutputStream out;
    private final Object wlock = new Object();
    private volatile boolean closed;

    private HttpUpgradeStream(Socket sock, DataInputStream in) throws IOException {
        this.sock = sock;
        this.in = in;
        this.out = sock.getOutputStream();
    }

    static HttpUpgradeStream open(Profile p) throws IOException {
        Transport.Link link = Transport.dial(p, null);
        Socket s = link.sock;
        try {
            String path = p.path;
            if (path == null || path.isEmpty()) path = "/";
            if (!path.startsWith("/")) path = "/" + path;
            String req = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: " + p.hostHeader() + "\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Upgrade: websocket\r\n"
                    + "User-Agent: Mozilla/5.0\r\n"
                    + "\r\n";
            OutputStream o = s.getOutputStream();
            o.write(req.getBytes("ISO-8859-1"));
            o.flush();
            DataInputStream din = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));
            s.setSoTimeout(15000);
            String head = Transport.readHead(din);
            s.setSoTimeout(0);
            if (!Transport.statusIs(head, "101")) {
                int nl = head.indexOf("\r\n");
                throw new IOException("httpupgrade refused: " + (nl > 0 ? head.substring(0, nl) : head));
            }
            return new HttpUpgradeStream(s, din);
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) { }
            throw e;
        } catch (RuntimeException e) {
            try { s.close(); } catch (IOException ignored) { }
            throw new IOException(e.toString());
        }
    }

    @Override
    public void readFully(byte[] b, int off, int len) throws IOException {
        int n = 0;
        while (n < len) {
            int r = in.read(b, off + n, len - n);
            if (r < 0) throw new EOFException("httpupgrade closed");
            n += r;
        }
    }

    private int size = 16384;                                    // full buffers = a fast download: larger ones, fewer calls

    byte[] readSome() throws IOException {
        byte[] b = new byte[size];
        int n = in.read(b);
        if (n < 0) throw new EOFException("httpupgrade closed");
        size = n == b.length ? 65536 : n < 16384 ? 16384 : size;
        if (n == b.length) return b;
        byte[] r = new byte[n];
        System.arraycopy(b, 0, r, 0, n);
        return r;
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        if (closed) throw new IOException("stream closed");
        synchronized (wlock) {
            out.write(b, off, len);
            out.flush();
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try { sock.close(); } catch (IOException ignored) { }
    }

    @Override public void lowLatency() { Transport.lowLatency(sock); }

    @Override public Socket socket(boolean up) { return sock; }
}
