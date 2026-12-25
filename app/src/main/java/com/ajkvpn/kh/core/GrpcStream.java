package com.ajkvpn.kh.core;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * V2RAY gRPC (gun) transport - minimal HTTP/2 client.
 * Supports h2 (TLS+ALPN) and h2c (cleartext) with a single bidirectional stream.
 * Uses literal HPACK headers (no dynamic table) and gRPC message framing.
 */
final class GrpcStream implements Stream {
    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    private static final byte[] CLOSE = new byte[0];

    private final Socket sock;
    private final DataInputStream in;
    private final OutputStream out;
    private final Object wlock = new Object();
    private final LinkedBlockingQueue<byte[]> inbox = new LinkedBlockingQueue<byte[]>();
    private volatile boolean closed;
    private volatile IOException err;
    private byte[] cur = new byte[0];
    private int curOff = 0;
    private final Thread reader;
    private int streamId = 1;
    private int sendWindow = 65535;
    private int connSendWindow = 65535;
    private int peerInitWindow = 65535;
    private int peerMaxFrame = 16384;

    private GrpcStream(Socket sock, DataInputStream in, OutputStream out) {
        this.sock = sock;
        this.in = in;
        this.out = out;
        reader = new Thread(new Runnable() { public void run() { readLoop(); } }, "ajk-grpc-h2");
        reader.setDaemon(true);
        reader.start();
    }

    static GrpcStream open(Profile p) throws IOException {
        Socket s;
        if (!p.hasProxy() && p.isTls()) {
            s = connectTlsH2(p);
        } else {
            // h2c or proxied: use normal dial (no ALPN possible after handshake; h2c works without)
            Transport.Link link = Transport.dial(p, null);
            s = link.sock;
        }
        try {
            OutputStream o = s.getOutputStream();
            DataInputStream din = new DataInputStream(new java.io.BufferedInputStream(s.getInputStream(), 65536));

            String service = p.path;
            if (service == null) service = "";
            service = service.trim();
            if (service.isEmpty() || service.equals("/")) {
                service = "//Tun"; // empty serviceName: Xray/v2ray dial "/" + "" + "/Tun" (grpc-go server splits it as service "", method Tun)
            } else {
                if (!service.startsWith("/")) service = "/" + service;
                while (service.endsWith("/")) service = service.substring(0, service.length() - 1);
                if (!service.toLowerCase(java.util.Locale.US).endsWith("/tun") && !service.toLowerCase(java.util.Locale.US).endsWith("/tunmulti")) {
                    service = service + "/Tun";
                }
            }
            String scheme = p.isTls() ? "https" : "http";
            String authority = p.hostHeader();
            if ((p.isTls() && p.port != 443) || (!p.isTls() && p.port != 80)) authority = p.hostHeader() + ":" + p.port;

            synchronized (o) {
                o.write(PREFACE);
                // SETTINGS: INITIAL_WINDOW_SIZE = 4 MB (default 64 KB throttles download), ENABLE_PUSH = 0
                byte[] st = new byte[]{0, 2, 0, 0, 0, 0,  0, 4, 0, 0x40, 0, 0};
                writeFrame(o, st.length, 0x4, 0, 0, st);
                // connection-level window: 4 MB + 65535 (a SETTINGS frame cannot raise this one)
                byte[] wu = new byte[]{0, 0x40, 0, 0};
                writeFrame(o, 4, 0x8, 0, 0, wu);
                o.flush();
            }

            GrpcStream gs = new GrpcStream(s, din, o);
            // send HEADERS
            byte[] headers = buildHeaders(service, scheme, authority, p.hostHeader());
            synchronized (gs.wlock) {
                gs.writeFrame(gs.out, headers.length, 0x1, 0x4, gs.streamId, headers);
                gs.out.flush();
            }
            return gs;
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) { }
            throw e;
        } catch (RuntimeException e) {
            try { s.close(); } catch (IOException ignored) { }
            throw new IOException(e.toString());
        }
    }

    private static Socket connectTlsH2(Profile p) throws IOException {
        Socket raw = Transport.tcpToHost(p.address, p.port);
        try {
            String sni = p.serverName();
            javax.net.ssl.SSLSocketFactory f = p.insecure ? Transport.pinnedFactory(sni, p.port) : Transport.factory();
            javax.net.ssl.SSLSocket ss = (javax.net.ssl.SSLSocket) f.createSocket(raw, sni, p.port, true);
            Transport.over(ss, raw);
            ss.setUseClientMode(true);
            try {
                javax.net.ssl.SSLParameters sp = ss.getSSLParameters();
                sp.setApplicationProtocols(new String[]{"h2"});
                ss.setSSLParameters(sp);
            } catch (Throwable ignored) { /* old Android; may still work if server allows */ }
            ss.setSoTimeout(Transport.HANDSHAKE_TIMEOUT_MS);
            ss.startHandshake();
            try {
                String alpn = ss.getApplicationProtocol();
                if (alpn == null || !alpn.equals("h2")) throw new IOException("server did not negotiate h2 (ALPN=" + alpn + "): gRPC needs HTTP/2");
            } catch (NoSuchMethodError ignored) { /* Android < 10: cannot check */ }
            if (!p.insecure) {
                javax.net.ssl.HostnameVerifier v = Transport.hostnameVerifier != null ? Transport.hostnameVerifier : javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier();
                if (!v.verify(sni, ss.getSession())) throw new IOException("TLS certificate does not match " + sni);
            }
            ss.setSoTimeout(0);
            return ss;
        } catch (IOException e) {
            try { raw.close(); } catch (IOException ignored) { }
            throw e;
        } catch (RuntimeException e) {
            try { raw.close(); } catch (IOException ignored) { }
            throw new IOException(e.toString());
        }
    }

    private static void writeFrame(OutputStream o, int len, int type, int flags, byte[] payload) throws IOException {
        o.write((len >>> 16) & 0xff);
        o.write((len >>> 8) & 0xff);
        o.write(len & 0xff);
        o.write(type & 0xff);
        o.write(flags & 0xff);
        // stream id 1 for our stream, 0 for connection frames caller sets by using streamId field externally
        // but this helper is used for connection frames; stream frames use writeStreamFrame
        o.write(0); o.write(0); o.write(0); o.write(0);
        if (payload != null && payload.length > 0) o.write(payload);
    }

    private static void writeFrame(OutputStream o, int len, int type, int flags, int streamId, byte[] payload) throws IOException {
        o.write((len >>> 16) & 0xff);
        o.write((len >>> 8) & 0xff);
        o.write(len & 0xff);
        o.write(type & 0xff);
        o.write(flags & 0xff);
        o.write((streamId >>> 24) & 0x7f);
        o.write((streamId >>> 16) & 0xff);
        o.write((streamId >>> 8) & 0xff);
        o.write(streamId & 0xff);
        if (payload != null && payload.length > 0) o.write(payload);
    }

    private static byte[] litHeader(String name, String value) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(0x00); // literal without indexing, new name
        byte[] n = name.getBytes("ISO-8859-1");
        b.write(n.length);
        b.write(n);
        byte[] v = value.getBytes("UTF-8");
        // length (no huffman)
        writeInt(b, v.length, 0x0, 7);
        b.write(v);
        return b.toByteArray();
    }

    // HPACK integer encoding
    private static void writeInt(ByteArrayOutputStream b, int value, int prefixBits, int prefixSize) {
        int max = (1 << prefixSize) - 1;
        if (value < max) {
            b.write(prefixBits | value);
        } else {
            b.write(prefixBits | max);
            value -= max;
            while (value >= 128) {
                b.write((value & 0x7f) | 0x80);
                value >>>= 7;
            }
            b.write(value);
        }
    }

    private static byte[] buildHeaders(String path, String scheme, String authority, String uaHost) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(litHeader(":method", "POST"));
        b.write(litHeader(":scheme", scheme));
        b.write(litHeader(":path", path));
        b.write(litHeader(":authority", authority));
        b.write(litHeader("content-type", "application/grpc"));
        b.write(litHeader("te", "trailers"));
        b.write(litHeader("user-agent", "grpc-java-ajk/1.0"));
        b.write(litHeader("grpc-accept-encoding", "identity"));
        return b.toByteArray();
    }

    private void readLoop() {
        try {
            while (!closed) {
                int len = ((in.readUnsignedByte() & 0xff) << 16) | ((in.readUnsignedByte() & 0xff) << 8) | (in.readUnsignedByte() & 0xff);
                int type = in.readUnsignedByte() & 0xff;
                int flags = in.readUnsignedByte() & 0xff;
                int sid = readInt31();
                byte[] payload = new byte[len];
                if (len > 0) in.readFully(payload);
                switch (type) {
                    case 0x0: // DATA
                        if (sid == streamId && len > 0) {
                            int padLen = 0;
                            int off = 0;
                            if ((flags & 0x8) != 0) { padLen = payload[0] & 0xff; off = 1; }
                            int dataLen = len - off - padLen;
                            if (dataLen > 0) {
                                parseGrpcData(payload, off, dataLen);
                            }
                            // WINDOW_UPDATE for consumed data
                            eaten += len;
                            if (eaten >= 262144) { sendWindowUpdate(0, eaten); sendWindowUpdate(sid, eaten); eaten = 0; }
                        }
                        if ((flags & 0x1) != 0) { inbox.offer(CLOSE); return; } // END_STREAM
                        break;
                    case 0x1: // HEADERS
                        if ((flags & 0x1) != 0) { inbox.offer(CLOSE); return; }
                        break;
                    case 0x2: // PRIORITY
                        break;
                    case 0x3: // RST_STREAM
                        throw new IOException("grpc rst_stream");
                    case 0x4: // SETTINGS
                        if ((flags & 0x1) == 0) { // not ACK
                            // apply some settings
                            for (int i = 0; i + 6 <= payload.length; i += 6) {
                                int id = ((payload[i] & 0xff) << 8) | (payload[i + 1] & 0xff);
                                int val = ((payload[i+2]&0xff)<<24)|((payload[i+3]&0xff)<<16)|((payload[i+4]&0xff)<<8)|(payload[i+5]&0xff);
                                if (id == 0x4) { // INITIAL_WINDOW_SIZE: stream windows only
                                    synchronized (wlock) { sendWindow += val - peerInitWindow; peerInitWindow = val; wlock.notifyAll(); }
                                } else if (id == 0x5 && val >= 16384 && val <= 16777215) { // MAX_FRAME_SIZE
                                    peerMaxFrame = Math.min(val, 16384);
                                }
                            }
                            synchronized (wlock) { writeFrame(out, 0, 0x4, 0x1, 0, new byte[0]); out.flush(); }
                        }
                        break;
                    case 0x6: // PING
                        if ((flags & 0x1) == 0) {
                            synchronized (wlock) { writeFrame(out, payload.length, 0x6, 0x1, 0, payload); out.flush(); }
                        }
                        break;
                    case 0x7: // GOAWAY
                        throw new IOException("grpc goaway");
                    case 0x8: // WINDOW_UPDATE
                        if (payload.length >= 4) {
                            int inc = readInt31(payload, 0);
                            synchronized (wlock) {
                                if (sid == 0) connSendWindow += inc; else sendWindow += inc;
                                wlock.notifyAll();
                            }
                        }
                        break;
                    default:
                        // ignore CONTINUATION/PUSH_PROMISE etc
                        break;
                }
            }
        } catch (Exception e) {
            if (!closed) err = (e instanceof IOException) ? (IOException) e : new IOException("grpc: " + e);
        } finally {
            inbox.offer(CLOSE);
        }
    }

    private int readInt31() throws IOException {
        int b = in.readUnsignedByte();
        int v = (b & 0x7f) << 24;
        v |= (in.readUnsignedByte() & 0xff) << 16;
        v |= (in.readUnsignedByte() & 0xff) << 8;
        v |= (in.readUnsignedByte() & 0xff);
        return v;
    }
    private static int readInt31(byte[] b, int off) {
        return ((b[off] & 0x7f) << 24) | ((b[off+1] & 0xff) << 16) | ((b[off+2] & 0xff) << 8) | (b[off+3] & 0xff);
    }

    private int eaten = 0;                         // received, not yet credited to the server (read loop only)
    private volatile boolean got = false;          // data has arrived: a quiet connection stays open from now on

    private void sendWindowUpdate(int sid, int inc) {
        try {
            byte[] p = new byte[4];
            p[0] = (byte)((inc >>> 24) & 0x7f);
            p[1] = (byte)((inc >>> 16) & 0xff);
            p[2] = (byte)((inc >>> 8) & 0xff);
            p[3] = (byte)(inc & 0xff);
            synchronized (wlock) { writeFrame(out, 4, 0x8, 0, sid, p); out.flush(); }
        } catch (Exception ignored) {}
    }

    // parse gRPC-framed messages from DATA payload
    private final ByteArrayOutputStream gbuf = new ByteArrayOutputStream();
    private void parseGrpcData(byte[] payload, int off, int len) {
        gbuf.write(payload, off, len);
        byte[] b = gbuf.toByteArray();
        int pos = 0;
        while (b.length - pos >= 5) {
            int comp = b[pos] & 0xff;
            int mlen = ((b[pos+1]&0xff)<<24)|((b[pos+2]&0xff)<<16)|((b[pos+3]&0xff)<<8)|(b[pos+4]&0xff);
            if (mlen < 0 || b.length - pos - 5 < mlen) break;
            if (mlen > 0) unwrapHunk(b, pos + 5, pos + 5 + mlen);
            pos += 5 + mlen;
            if (comp != 0) break; // compressed not supported
        }
        gbuf.reset();
        if (pos < b.length) gbuf.write(b, pos, b.length - pos);
    }

    /** Protobuf Hunk {bytes data=1} or MultiHunk {repeated bytes data=1}: queue every field-1 payload. */
    private void unwrapHunk(byte[] b, int p, int end) {
        while (p < end) {
            int tag = b[p++] & 0xff;
            int wt = tag & 7;
            if (wt == 2) {
                int l = 0, shift = 0, c;
                do { if (p >= end) return; c = b[p++] & 0xff; l |= (c & 0x7f) << shift; shift += 7; } while ((c & 0x80) != 0 && shift < 35);
                if (l < 0 || p + l > end) return;
                if ((tag >>> 3) == 1 && l > 0) inbox.offer(Arrays.copyOfRange(b, p, p + l));
                p += l;
            } else if (wt == 0) {
                int c; do { if (p >= end) return; c = b[p++] & 0xff; } while ((c & 0x80) != 0);
            } else if (wt == 5) { p += 4; } else if (wt == 1) { p += 8; } else { return; }
        }
    }

    private void fill() throws IOException {
        if (curOff < cur.length) return;
        try {
            byte[] next = inbox.poll(got ? 1800 : 30, TimeUnit.SECONDS);
            if (next == null) throw new IOException("grpc read timed out");
            if (next == CLOSE) {
                if (err != null) throw new IOException(err.getMessage());
                throw new EOFException("grpc closed");
            }
            cur = next; curOff = 0; got = true;
        } catch (InterruptedException e) { throw new IOException("interrupted"); }
    }

    @Override public void readFully(byte[] b, int off, int len) throws IOException {
        int done = 0;
        while (done < len) {
            if (curOff >= cur.length) fill();
            int n = Math.min(len - done, cur.length - curOff);
            System.arraycopy(cur, curOff, b, off + done, n);
            curOff += n; done += n;
        }
    }

    byte[] readSome() throws IOException {
        if (curOff >= cur.length) fill();
        byte[] r = Arrays.copyOfRange(cur, curOff, cur.length);
        curOff = cur.length;
        return r;
    }

    @Override public void write(byte[] b, int off, int len) throws IOException {
        if (closed) throw new IOException("stream closed");
        if (len == 0) return;
        // Xray / v2ray "gun": every gRPC message is a protobuf Hunk { bytes data = 1 } = 0x0a, varint(len), data.
        // (Without this wrapper the server cannot decode the message: connected, but no traffic.)
        int vl = varintLen(len);
        int plen = 1 + vl + len;
        byte[] msg = new byte[5 + plen];
        msg[0] = 0;
        msg[1] = (byte)((plen >>> 24)&0xff); msg[2] = (byte)((plen >>> 16)&0xff);
        msg[3] = (byte)((plen >>> 8)&0xff); msg[4] = (byte)(plen&0xff);
        msg[5] = 0x0a;
        int q = 6; int v = len;
        while (v >= 0x80) { msg[q++] = (byte)((v & 0x7f) | 0x80); v >>>= 7; }
        msg[q++] = (byte)v;
        System.arraycopy(b, off, msg, q, len);
        // send as one or more DATA frames (respecting max frame size 16384)
        int pos = 0;
        while (pos < msg.length) {
            int chunk = Math.min(msg.length - pos, peerMaxFrame);
            waitWindow(chunk);
            synchronized (wlock) {
                writeFrame(out, chunk, 0x0, 0, streamId, Arrays.copyOfRange(msg, pos, pos + chunk));
                out.flush();
                sendWindow -= chunk;
                connSendWindow -= chunk;
            }
            pos += chunk;
        }
    }

    private static int varintLen(int v) { int n = 1; while (v >= 0x80) { n++; v >>>= 7; } return n; }

    private void waitWindow(int need) throws IOException {
        long end = System.currentTimeMillis() + 10000;
        synchronized (wlock) {
            while (sendWindow < need || connSendWindow < need) {
                if (closed) throw new IOException("stream closed");
                long left = end - System.currentTimeMillis();
                if (left <= 0) throw new IOException("grpc window stall");
                try { wlock.wait(Math.min(left, 200)); } catch (InterruptedException e) { throw new IOException("interrupted"); }
            }
        }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        try {
            synchronized (wlock) {
                // END_STREAM DATA frame
                writeFrame(out, 0, 0x0, 0x1, streamId, new byte[0]);
                out.flush();
            }
        } catch (Exception ignored) {}
        try { sock.close(); } catch (IOException ignored) {}
        inbox.offer(CLOSE);
    }

    @Override public void lowLatency() { Transport.lowLatency(sock); }

    @Override public Socket socket(boolean up) { return sock; }
}
