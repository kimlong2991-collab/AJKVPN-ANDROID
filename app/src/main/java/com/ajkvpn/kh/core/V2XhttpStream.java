package com.ajkvpn.kh.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Minimal Xray XHTTP client.
 * - TLS: HTTP/2 stream-one (POST, bidirectional DATA frames, no gRPC framing). Requires ALPN h2.
 * - Plain: HTTP/1.1 stream-one (chunked POST up, chunked/raw response down).
 */
final class V2XhttpStream implements Stream {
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
    private final boolean h2;
    private final int streamId = 1;
    private int sendWindow = 65535;
    private int connSendWindow = 65535;
    private int peerInitWindow = 65535;
    // packet-up (TLS / h2): GET {path}{sid} = download, POST {path}{sid}/{seq} = upload packets
    private String sessionPath = "/";
    private String sessionQuery = "";
    private String authorityH2 = "";
    private String sessionId = "";
    private long seqNo = 0;
    private int nextStream = 3;
    private int maxInflight = 16;                  // uploads waiting for their answer
    private int maxSmall = 16;                     // the same for small packets (games, ACKs, DNS): Xray keeps at most 30 out of order
    private int eaten = 0;                         // received, not yet credited to the server (read loop only)
    private volatile boolean got = false;          // data has arrived: a quiet connection stays open from now on
    private static final java.util.Random RND = new java.util.Random();
    private final java.util.Set<Integer> inflight = new java.util.HashSet<Integer>();
    private final java.util.concurrent.CountDownLatch headLatch = new java.util.concurrent.CountDownLatch(1);
    private volatile int getStatus = -1;

    private V2XhttpStream(Socket sock, DataInputStream in, OutputStream out, boolean h2, boolean chunkedResp) throws IOException {
        this.sock = sock; this.in = in; this.out = out; this.h2 = h2;
        reader = new Thread(new Runnable() { public void run() { if (h2) readLoopH2(); else readLoopH1(chunkedResp); } }, "ajk-v2xhttp");
        reader.setDaemon(true);
        reader.start();
    }

    static V2XhttpStream open(Profile p) throws IOException {
        String path = p.path;
        if (path == null || path.isEmpty()) path = "/";
        String query = "";
        int qi = path.indexOf('?');
        if (qi >= 0) { query = path.substring(qi); path = path.substring(0, qi); }
        if (!path.startsWith("/")) path = "/" + path;
        // Xray normalizes the XHTTP path to end with "/"; "/xhttp" and "/xhttp/" are different routes there (404).
        if (!path.endsWith("/")) path = path + "/";

        if (p.isTls() && !p.hasProxy()) {
            Socket s = connectTlsH2(p);
            try {
                OutputStream o = s.getOutputStream();
                DataInputStream din = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));
                String authority = p.hostHeader();
                if (p.port != 443) authority = p.hostHeader() + ":" + p.port;
                synchronized (o) {
                    o.write(PREFACE);
                    byte[] st = new byte[]{0, 2, 0, 0, 0, 0,  0, 4, 0, 0x40, 0, 0};   // ENABLE_PUSH=0, INITIAL_WINDOW_SIZE=4MB
                    writeFrame(o, st.length, 0x4, 0, 0, st);
                    writeFrame(o, 4, 0x8, 0, 0, new byte[]{0, 0x40, 0, 0});             // connection window +4MB
                    o.flush();
                }
                V2XhttpStream st = new V2XhttpStream(s, din, o, true, false);
                st.sessionPath = path; st.sessionQuery = query; st.authorityH2 = authority;
                st.sessionId = java.util.UUID.randomUUID().toString();
                byte[] headers = buildHeaders("GET", path + st.sessionId + query, "https", authority, null, -1, false);
                synchronized (st.wlock) {
                    writeFrame(st.out, headers.length, 0x1, 0x5, st.streamId, headers); // END_HEADERS | END_STREAM
                    st.out.flush();
                }
                // Xray starts uploading only after the download request got its response headers
                boolean got;
                try { got = st.headLatch.await(15, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IOException("interrupted"); }
                if (st.err != null) throw new IOException(st.err.getMessage());
                if (!got) throw new IOException("xhttp: no answer to the download request (server / CDN not routing this path)");
                if (st.getStatus != 200) throw new IOException("xhttp download request refused: HTTP " + (st.getStatus > 0 ? String.valueOf(st.getStatus) : "?"));
                return st;
            } catch (IOException e) { try { s.close(); } catch (IOException ignored) {} throw e; }
            catch (RuntimeException e) { try { s.close(); } catch (IOException ignored) {} throw new IOException(e.toString()); }
        }

        Transport.Link link = Transport.dial(p, null);
        Socket s = link.sock;
        try {
            String req = "POST " + path + " HTTP/1.1\r\nHost: " + p.hostHeader() + "\r\nUser-Agent: Mozilla/5.0\r\n"
                    + "Content-Type: application/octet-stream\r\nTransfer-Encoding: chunked\r\nConnection: keep-alive\r\n\r\n";
            OutputStream o = s.getOutputStream();
            o.write(req.getBytes("ISO-8859-1")); o.flush();
            DataInputStream din = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));
            s.setSoTimeout(15000);
            String head = Transport.readHead(din);
            s.setSoTimeout(0);
            if (!Transport.statusIs(head, "200")) { int nl = head.indexOf("\r\n"); throw new IOException("xhttp refused: " + (nl > 0 ? head.substring(0, nl) : head)); }
            boolean chunked = head.toLowerCase(java.util.Locale.US).contains("transfer-encoding: chunked");
            return new V2XhttpStream(s, din, o, false, chunked);
        } catch (IOException e) { try { s.close(); } catch (IOException ignored) {} throw e; }
        catch (RuntimeException e) { try { s.close(); } catch (IOException ignored) {} throw new IOException(e.toString()); }
    }

    private static Socket connectTlsH2(Profile p) throws IOException {
        Socket raw = Transport.tcpToHost(p.address, p.port);
        try {
            String sni = p.serverName();
            javax.net.ssl.SSLSocketFactory f = p.insecure ? Transport.pinnedFactory(sni, p.port) : Transport.factory();
            javax.net.ssl.SSLSocket ss = (javax.net.ssl.SSLSocket) f.createSocket(raw, sni, p.port, true);
            Transport.over(ss, raw);
            ss.setUseClientMode(true);
            try { javax.net.ssl.SSLParameters sp = ss.getSSLParameters(); sp.setApplicationProtocols(new String[]{"h2"}); ss.setSSLParameters(sp); } catch (Throwable ignored) {}
            ss.setSoTimeout(Transport.HANDSHAKE_TIMEOUT_MS);
            ss.startHandshake();
            try {
                String alpn = ss.getApplicationProtocol();
                if (alpn == null || !alpn.equals("h2")) throw new IOException("server did not negotiate h2 (ALPN=" + alpn + ")");
            } catch (NoSuchMethodError ignored) { /* Android < 10: cannot check */ }
            if (!p.insecure) {
                javax.net.ssl.HostnameVerifier v = Transport.hostnameVerifier != null ? Transport.hostnameVerifier : javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier();
                if (!v.verify(sni, ss.getSession())) throw new IOException("TLS certificate does not match " + sni);
            }
            ss.setSoTimeout(0);
            return ss;
        } catch (IOException e) { try { raw.close(); } catch (IOException ignored) {} throw e; }
        catch (RuntimeException e) { try { raw.close(); } catch (IOException ignored) {} throw new IOException(e.toString()); }
    }

    private static void writeFrame(OutputStream o, int len, int type, int flags, int streamId, byte[] payload) throws IOException {
        o.write((len >>> 16) & 0xff); o.write((len >>> 8) & 0xff); o.write(len & 0xff);
        o.write(type & 0xff); o.write(flags & 0xff);
        o.write((streamId >>> 24) & 0x7f); o.write((streamId >>> 16) & 0xff); o.write((streamId >>> 8) & 0xff); o.write(streamId & 0xff);
        if (payload != null && payload.length > 0) o.write(payload);
    }
    private static void writeInt(ByteArrayOutputStream b, int value, int prefixBits, int prefixSize) {
        int max = (1 << prefixSize) - 1;
        if (value < max) { b.write(prefixBits | value); } else {
            b.write(prefixBits | max); value -= max;
            while (value >= 128) { b.write((value & 0x7f) | 0x80); value >>>= 7; }
            b.write(value);
        }
    }
    private static byte[] litHeader(String name, String value) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(0x00);
        byte[] n = name.getBytes("ISO-8859-1"); b.write(n.length); b.write(n);
        byte[] v = value.getBytes("UTF-8"); writeInt(b, v.length, 0x0, 7); b.write(v);
        return b.toByteArray();
    }
    private static byte[] buildHeaders(String method, String pathq, String scheme, String authority, String contentType, int contentLen, boolean small) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(litHeader(":method", method));
        b.write(litHeader(":scheme", scheme));
        b.write(litHeader(":path", pathq));
        b.write(litHeader(":authority", authority));
        if (contentType != null) b.write(litHeader("content-type", contentType));
        if (contentLen >= 0) b.write(litHeader("content-length", String.valueOf(contentLen)));
        b.write(litHeader("user-agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"));
        // Xray default xPaddingBytes 100-1000. Small packets use the short end: a 60-byte packet carried ~550 bytes of it.
        int pad = 100 + RND.nextInt(small ? 60 : 901);
        StringBuilder pb = new StringBuilder(pad);
        for (int i = 0; i < pad; i++) pb.append('X');
        String sep = pathq.indexOf('?') >= 0 ? "&" : "?";
        b.write(litHeader("referer", scheme + "://" + authority + pathq + sep + "x_padding=" + pb));
        return b.toByteArray();
    }

    /** :status from the first bytes of a HPACK block (static table 8..14 or literal); -1 if unknown. */
    private static int statusOf(byte[] p, int off, int end) {
        while (off < end && (p[off] & 0xE0) == 0x20) off++;   // dynamic table size update
        if (off >= end) return -1;
        int c = p[off] & 0xff;
        if (c >= 0x88 && c <= 0x8e) return new int[]{200, 204, 206, 304, 400, 404, 500}[c - 0x88];
        if (((c & 0xC0) == 0x40 && (c & 0x3f) == 8) || (c & 0xF0) == 0 && (c & 0x0f) == 8) {
            if (off + 1 < end) {
                int l = p[off + 1] & 0xff;
                if ((l & 0x80) == 0 && l == 3 && off + 5 <= end) {
                    try { return Integer.parseInt(new String(p, off + 2, 3, "ISO-8859-1")); } catch (Exception ignored) { }
                }
            }
        }
        return -1;
    }
    private int readInt31() throws IOException {
        int b = in.readUnsignedByte();
        int v = (b & 0x7f) << 24; v |= (in.readUnsignedByte() & 0xff) << 16; v |= (in.readUnsignedByte() & 0xff) << 8; v |= (in.readUnsignedByte() & 0xff); return v;
    }
    private static int readInt31(byte[] b, int off) { return ((b[off] & 0x7f) << 24) | ((b[off+1] & 0xff) << 16) | ((b[off+2] & 0xff) << 8) | (b[off+3] & 0xff); }

    private void readLoopH2() {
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
                        if (len > 0) {
                            int padLen = 0, off = 0;
                            if ((flags & 0x8) != 0) { padLen = payload[0] & 0xff; off = 1; }
                            int dataLen = len - off - padLen;
                            if (sid == streamId) {
                                if (dataLen > 0) inbox.offer(Arrays.copyOfRange(payload, off, off + dataLen));
                                // credit in steps: two extra uplink writes for every received frame slowed the upload
                                eaten += len;
                                if (eaten >= 262144) { sendWindowUpdate(0, eaten); sendWindowUpdate(sid, eaten); eaten = 0; }
                            } else {
                                sendWindowUpdate(0, len);   // body of a POST answer: count it, drop it
                            }
                        }
                        if (sid == streamId) { if ((flags & 0x1) != 0) { inbox.offer(CLOSE); return; } }
                        else if ((flags & 0x1) != 0) release(sid);
                        break;
                    case 0x1: { // HEADERS
                        int off = 0, end = len;
                        if ((flags & 0x8) != 0 && len > 0) { end -= (payload[0] & 0xff); off = 1; }
                        if ((flags & 0x20) != 0) off += 5;
                        int st = statusOf(payload, off, end);
                        if (sid == streamId) {
                            if (getStatus < 0) { getStatus = st > 0 ? st : 0; headLatch.countDown(); }
                            if ((flags & 0x1) != 0) { inbox.offer(CLOSE); return; }
                        } else {
                            if (st > 0 && st != 200) throw new IOException("xhttp upload refused: HTTP " + st);
                            if ((flags & 0x1) != 0) release(sid);
                        }
                        break; }
                    case 0x4: // SETTINGS
                        if ((flags & 0x1) == 0) {
                            for (int i = 0; i + 6 <= payload.length; i += 6) {
                                int id = ((payload[i] & 0xff) << 8) | (payload[i + 1] & 0xff);
                                int val = ((payload[i+2]&0xff)<<24)|((payload[i+3]&0xff)<<16)|((payload[i+4]&0xff)<<8)|(payload[i+5]&0xff);
                                if (id == 0x3) { synchronized (wlock) { maxInflight = Math.max(1, Math.min(16, val - 1)); maxSmall = Math.max(1, Math.min(28, val - 1)); wlock.notifyAll(); } }
                                if (id == 0x4) { synchronized (wlock) { sendWindow += val - peerInitWindow; peerInitWindow = val; wlock.notifyAll(); } }
                            }
                            synchronized (wlock) { writeFrame(out, 0, 0x4, 0x1, 0, new byte[0]); out.flush(); }
                        }
                        break;
                    case 0x6: // PING
                        if ((flags & 0x1) == 0) { synchronized (wlock) { writeFrame(out, payload.length, 0x6, 0x1, 0, payload); out.flush(); } }
                        break;
                    case 0x7: throw new IOException("xhttp goaway");
                    case 0x8:
                        if (payload.length >= 4) { int inc = readInt31(payload, 0); synchronized (wlock) { if (sid == 0) connSendWindow += inc; else sendWindow += inc; wlock.notifyAll(); } }
                        break;
                    case 0x3: {
                        int code = payload.length >= 4 ? ((payload[0]&0xff)<<24)|((payload[1]&0xff)<<16)|((payload[2]&0xff)<<8)|(payload[3]&0xff) : -1;
                        if (sid != streamId && code == 0) { release(sid); break; }
                        throw new IOException("xhttp rst_stream " + code + " on stream " + sid); }
                    default: break;
                }
            }
        } catch (Exception e) { if (!closed) err = (e instanceof IOException) ? (IOException) e : new IOException("xhttp: " + e); }
        finally { inbox.offer(CLOSE); }
    }

    private void release(int sid) { synchronized (wlock) { inflight.remove(sid); wlock.notifyAll(); } }

    /** One upload packet = one POST {path}{sessionId}/{seq}; packets are sent in order, answers are not awaited. */
    private void postPacket(byte[] b, int off, int len) throws IOException {
        long end = System.currentTimeMillis() + 15000;
        boolean small = len <= 1500;
        synchronized (wlock) {
            while (inflight.size() >= (small ? maxSmall : maxInflight) || connSendWindow < len) {
                if (closed) throw new IOException("stream closed");
                if (err != null) throw new IOException(err.getMessage());
                long left = end - System.currentTimeMillis();
                if (left <= 0) throw new IOException("xhttp upload stall");
                try { wlock.wait(Math.min(left, 200)); } catch (InterruptedException e) { throw new IOException("interrupted"); }
            }
            int sid = nextStream; nextStream += 2;
            byte[] hd = buildHeaders("POST", sessionPath + sessionId + "/" + (seqNo++) + sessionQuery, "https", authorityH2, "application/octet-stream", len, small);
            writeFrame(out, hd.length, 0x1, 0x4, sid, hd);
            int pos = 0;
            while (pos < len) {
                int c = Math.min(len - pos, 16384);
                writeFrame(out, c, 0x0, (pos + c >= len) ? 0x1 : 0, sid, Arrays.copyOfRange(b, off + pos, off + pos + c));
                pos += c;
            }
            out.flush();
            connSendWindow -= len;
            inflight.add(sid);
        }
    }

    private void sendWindowUpdate(int sid, int inc) {
        try { byte[] p = new byte[4]; p[0]=(byte)((inc>>>24)&0x7f); p[1]=(byte)((inc>>>16)&0xff); p[2]=(byte)((inc>>>8)&0xff); p[3]=(byte)(inc&0xff);
            synchronized (wlock) { writeFrame(out,4,0x8,0,sid,p); out.flush(); } } catch (Exception ignored) {}
    }

    private void readLoopH1(boolean chunkedResp) {
        try {
            if (chunkedResp) {
                while (!closed) {
                    String line = Transport.readLine(in); if (line.length() == 0) continue;
                    int semi = line.indexOf(';'); String hex = (semi >= 0 ? line.substring(0, semi) : line).trim();
                    int size; try { size = Integer.parseInt(hex, 16); } catch (NumberFormatException e) { throw new IOException("xhttp bad chunk"); }
                    if (size == 0) { while (true) { String t = Transport.readLine(in); if (t.length() == 0) break; } break; }
                    byte[] data = new byte[size]; readFullyRaw(in, data); in.read(); in.read(); inbox.offer(data);
                }
            } else {
                byte[] buf = new byte[16384]; while (!closed) { int n = in.read(buf); if (n < 0) break; inbox.offer(Arrays.copyOf(buf, n)); }
            }
        } catch (Exception e) { if (!closed) err = (e instanceof IOException) ? (IOException) e : new IOException("xhttp: " + e); }
        finally { inbox.offer(CLOSE); }
    }

    private static void readFullyRaw(InputStream in, byte[] b) throws IOException { int n=0; while(n<b.length){ int r=in.read(b,n,b.length-n); if(r<0) throw new EOFException(); n+=r; } }

    private void fill() throws IOException {
        if (curOff < cur.length) return;
        try { byte[] next = inbox.poll(got ? 1800 : 60, TimeUnit.SECONDS); if (next==null) throw new IOException("xhttp read timed out"); if (next==CLOSE){ if(err!=null) throw new IOException(err.getMessage()); throw new EOFException("xhttp closed"); } cur=next; curOff=0; got=true; }
        catch (InterruptedException e) { throw new IOException("interrupted"); }
    }
    @Override public void readFully(byte[] b, int off, int len) throws IOException { int done=0; while(done<len){ if(curOff>=cur.length) fill(); int n=Math.min(len-done, cur.length-curOff); System.arraycopy(cur,curOff,b,off+done,n); curOff+=n; done+=n; } }
    byte[] readSome() throws IOException { if (curOff >= cur.length) fill(); byte[] r = Arrays.copyOfRange(cur, curOff, cur.length); curOff = cur.length; return r; }

    @Override public void write(byte[] b, int off, int len) throws IOException {
        if (closed) throw new IOException("stream closed");
        if (h2) {
            if (len == 0) return;
            int pos = 0;
            while (pos < len) { int c = Math.min(len - pos, 32768); postPacket(b, off + pos, c); pos += c; }
        } else {
            String hdr = Integer.toHexString(len) + "\r\n"; byte[] h = hdr.getBytes("ISO-8859-1");
            synchronized (wlock) { out.write(h); out.write(b, off, len); out.write('\r'); out.write('\n'); out.flush(); }
        }
    }
    private void waitWindow(int need) throws IOException {
        long end = System.currentTimeMillis() + 10000;
        synchronized (wlock) { while (sendWindow < need || connSendWindow < need) { if (closed) throw new IOException("stream closed"); long left = end-System.currentTimeMillis(); if (left<=0) throw new IOException("xhttp window stall"); try { wlock.wait(Math.min(left,200)); } catch (InterruptedException e) { throw new IOException("interrupted"); } } }
    }

    @Override public void close() {
        if (closed) return; closed = true;
        // h2: the GET is already half-closed, the socket close ends everything (no lock: a stuck writer may hold it)
        if (!h2) try { synchronized (wlock) { { out.write("0\r\n\r\n".getBytes("ISO-8859-1")); } out.flush(); } } catch (Exception ignored) {}
        try { sock.close(); } catch (IOException ignored) {}
        inbox.offer(CLOSE);
    }

    @Override public void lowLatency() { Transport.lowLatency(sock); }

    @Override public Socket socket(boolean up) { return sock; }
}
