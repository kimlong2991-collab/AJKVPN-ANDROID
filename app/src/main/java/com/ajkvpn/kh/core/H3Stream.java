package com.ajkvpn.kh.core;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import org.chromium.net.BidirectionalStream;
import org.chromium.net.CronetException;
import org.chromium.net.ExperimentalCronetEngine;
import org.chromium.net.UrlResponseInfo;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * XHTTP over HTTP/3 (QUIC, UDP): one POST request whose body is the uplink and whose response is the downlink
 * ("stream-one"). Used for AJK (type=xhttp) and V2RAY VLESS / VMess (net=xhttp) when the link has alpn=h3.
 *
 * QUIC comes from Cronet in Google Play services (the same QUIC stack as Chrome; nothing big is added to the APK).
 * QUIC is forced for the server's origin, so a TCP connection is never used by mistake. When QUIC cannot be used
 * (no Play services, Android 5, UDP blocked by the network, self-signed certificate, server without HTTP/3),
 * {@link #tryOpen} returns null and the caller uses XHTTP over TCP (HTTP/2) as before. After such a failure the same
 * server is dialed over TCP for {@link #RETRY_MS} before QUIC is tried again, so a blocked network costs one attempt.
 *
 * Why it helps gaming and video: no TCP head-of-line blocking (a lost packet no longer stalls every byte behind it),
 * a 1-RTT handshake, and the connection survives a change of the phone's IP (Wi-Fi <-> mobile) without a new
 * handshake. AJKVPN's own sockets are outside the VPN (the app excludes itself), so QUIC packets go straight out.
 *
 * Server side: rpanel, inbound with transport XHTTP + TLS + "HTTP/3" ticked (UDP of the same port open).
 */
public final class H3Stream implements Stream {
    enum Kind { AJK, V2RAY }

    private static final String TAG = "AjkH3";
    private static final byte[] CLOSE = new byte[0];
    private static final int READ_BUF = 64 * 1024;          // one Cronet read
    private static final int INBOX_MAX = 2 * 1024 * 1024;   // downlink bytes waiting for the app before reads pause
    private static final int WRITE_MAX = 64 * 1024;         // one Cronet write
    private static final int WRITE_BUDGET = 2 * 1024 * 1024; // uplink bytes handed to Cronet and not yet sent
    private static final long RETRY_MS = 60_000;            // after a QUIC failure: TCP for this long, then QUIC again
    private static final int OPEN_TIMEOUT_MS = 8000;
    private static final String UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    private static final Random RND = new Random();

    private static volatile Context ctx;
    private static volatile Object installTask;              // com.google.android.gms.tasks.Task<Void>
    private static final Map<String, ExperimentalCronetEngine> ENGINES = new ConcurrentHashMap<String, ExperimentalCronetEngine>();
    private static final Map<String, Long> FAILED = new ConcurrentHashMap<String, Long>();
    private static final Set<String> WORKING = java.util.Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    /** App start: remembers the context and asks Play services to load its Cronet (async, a few hundred ms). */
    public static void init(Context c) {
        ctx = c.getApplicationContext();
        if (Build.VERSION.SDK_INT < 23) return;
        try { installTask = com.google.android.gms.net.CronetProviderInstaller.installProvider(ctx); }
        catch (Throwable t) { Log.w(TAG, "Cronet provider not installed: " + t); }
    }

    /** Whether the last connection to this server really ran on HTTP/3 (for the "xhttp+h3" label). */
    static boolean working(Profile p) { return WORKING.contains(key(p)); }

    /** Forget QUIC failures (network changed: UDP may work on the new network). */
    public static void reset() { FAILED.clear(); }

    /** An HTTP/3 stream, or null when QUIC cannot be used right now (the caller then uses TCP). */
    static H3Stream tryOpen(Profile p, Kind kind) {
        if (ctx == null || Build.VERSION.SDK_INT < 23) return null;
        String k = key(p);
        Long until = FAILED.get(k);
        if (until != null && System.currentTimeMillis() < until) return null;
        try {
            H3Stream s = open(p, kind);
            WORKING.add(k);
            FAILED.remove(k);
            return s;
        } catch (Throwable e) {
            WORKING.remove(k);
            FAILED.put(k, System.currentTimeMillis() + RETRY_MS);
            Log.w(TAG, "HTTP/3 not used for " + k + ", XHTTP over TCP instead: " + e.getMessage());
            return null;
        }
    }

    private static String key(Profile p) { return p.address + "|" + p.port + "|" + p.serverName(); }

    private static ExperimentalCronetEngine engine(Profile p) throws IOException {
        String k = key(p);
        ExperimentalCronetEngine e = ENGINES.get(k);
        if (e != null) return e;
        synchronized (ENGINES) {
            e = ENGINES.get(k);
            if (e != null) return e;
            Object t = installTask;
            if (t != null) {
                try { com.google.android.gms.tasks.Tasks.await((com.google.android.gms.tasks.Task<?>) t, 3, TimeUnit.SECONDS); }
                catch (Throwable ignored) { /* not ready / no Play services: the builder below says so */ }
            }
            String host = p.serverName();
            StringBuilder o = new StringBuilder(256);
            o.append("{\"QUIC\":{\"origins_to_force_quic_on\":\"").append(json(host)).append(':').append(p.port).append('"')
             .append(",\"idle_connection_timeout_seconds\":120")
             .append(",\"max_time_before_crypto_handshake_seconds\":6")
             .append(",\"max_idle_time_before_crypto_handshake_seconds\":6")
             .append(",\"migrate_sessions_on_network_change_v2\":true")
             .append(",\"migrate_sessions_early_v2\":true")
             .append(",\"retry_on_alternate_network_before_handshake\":true")
             .append('}');
            String addr = p.address.trim();
            if (!addr.isEmpty() && !addr.equalsIgnoreCase(host)) {
                // the link's address (often an IP) is dialed, the name stays for SNI / certificate / :authority
                String a = addr.indexOf(':') >= 0 && !addr.startsWith("[") ? "[" + addr + "]" : addr;
                o.append(",\"HostResolverRules\":{\"host_resolver_rules\":\"MAP ").append(json(host)).append(' ').append(json(a)).append("\"}");
            }
            o.append('}');
            try {
                ExperimentalCronetEngine.Builder b = new ExperimentalCronetEngine.Builder(ctx);
                b.enableQuic(true);
                b.enableHttp2(false);
                b.enableBrotli(false);
                b.addQuicHint(host, p.port, p.port);
                b.setUserAgent(UA);
                b.setExperimentalOptions(o.toString());
                e = b.build();
            } catch (Throwable x) {
                throw new IOException("Cronet (Google Play services) not available: " + x.getMessage());
            }
            ENGINES.put(k, e);
            return e;
        }
    }

    private static String json(String s) { return s.replace("\\", "\\\\").replace("\"", "\\\""); }

    // ------------------------------------------------------------------ one stream

    private final LinkedBlockingQueue<byte[]> inbox = new LinkedBlockingQueue<byte[]>();
    private final Semaphore writeRoom = new Semaphore(WRITE_BUDGET);
    private final CountDownLatch ready = new CountDownLatch(1);
    private final CountDownLatch head = new CountDownLatch(1);
    private final Object rlock = new Object();
    private final Object wlock = new Object();
    private final ExecutorService ex;
    private final ByteBuffer rbuf = ByteBuffer.allocateDirect(READ_BUF);
    private BidirectionalStream stream;
    private volatile boolean closed, eof;
    private volatile IOException err;
    private volatile int status = -1;
    private volatile String protocol = "";
    private int inboxBytes;                     // guarded by rlock
    private boolean paused;                     // guarded by rlock: a read is NOT outstanding because the inbox is full
    private byte[] cur = new byte[0];
    private int curOff;
    private volatile boolean got;

    private H3Stream() {
        ex = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "ajk-h3"); t.setDaemon(true); return t; });
    }

    private static H3Stream open(Profile p, Kind kind) throws IOException {
        ExperimentalCronetEngine eng = engine(p);
        String path = p.path == null || p.path.isEmpty() ? "/" : p.path;
        String query = "";
        int qi = path.indexOf('?');
        if (qi >= 0) { query = path.substring(qi); path = path.substring(0, qi); }
        if (!path.startsWith("/")) path = "/" + path;
        if (!path.endsWith("/")) path = path + "/";       // Xray / rpanel: "/x" and "/x/" are the same XHTTP route
        String host = p.serverName();
        String authority = (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + (p.port == 443 ? "" : ":" + p.port);
        String url = "https://" + authority + path + query;

        H3Stream s = new H3Stream();
        BidirectionalStream.Builder b = eng.newBidirectionalStreamBuilder(url, s.callback(), s.ex);
        b.setHttpMethod("POST");
        b.addHeader("content-type", kind == Kind.V2RAY ? "application/grpc" : "application/octet-stream");
        b.addHeader("cache-control", "no-store");
        // Xray checks the padding length (100-1000) in the referer of every XHTTP request
        int pad = 100 + RND.nextInt(200);
        StringBuilder pb = new StringBuilder(pad);
        for (int i = 0; i < pad; i++) pb.append('X');
        b.addHeader("referer", "https://" + authority + path + query + (query.isEmpty() ? "?" : "&") + "x_padding=" + pb);
        b.setPriority(BidirectionalStream.Builder.STREAM_PRIORITY_HIGHEST);
        b.delayRequestHeadersUntilFirstFlush(false);
        s.stream = b.build();
        s.stream.start();
        try {
            if (!s.head.await(OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) throw new IOException("no HTTP/3 answer (UDP " + p.port + " blocked or closed?)");
            if (s.err != null) throw s.err;
            if (s.status != 200) throw new IOException("HTTP/3 request refused: HTTP " + s.status);
            String pr = s.protocol.toLowerCase(Locale.US);
            if (!pr.contains("h3") && !pr.contains("quic")) throw new IOException("server answered over " + s.protocol + ", not HTTP/3");
        } catch (InterruptedException e) {
            s.close();
            throw new IOException("interrupted");
        } catch (IOException e) {
            s.close();
            throw e;
        }
        return s;
    }

    private BidirectionalStream.Callback callback() {
        return new BidirectionalStream.Callback() {
            @Override public void onStreamReady(BidirectionalStream st) { ready.countDown(); }

            @Override public void onResponseHeadersReceived(BidirectionalStream st, UrlResponseInfo info) {
                status = info.getHttpStatusCode();
                String np = info.getNegotiatedProtocol();
                protocol = np == null ? "" : np;
                ready.countDown();
                head.countDown();
                rbuf.clear();
                st.read(rbuf);
            }

            @Override public void onReadCompleted(BidirectionalStream st, UrlResponseInfo info, ByteBuffer buf, boolean end) {
                buf.flip();
                int n = buf.remaining();
                if (n > 0) {
                    byte[] d = new byte[n];
                    buf.get(d);
                    synchronized (rlock) { inboxBytes += n; }
                    inbox.offer(d);
                }
                if (end) { eof = true; inbox.offer(CLOSE); return; }
                synchronized (rlock) {
                    if (inboxBytes >= INBOX_MAX) { paused = true; return; }   // the app is slow: let QUIC flow control push back
                }
                buf.clear();
                st.read(buf);
            }

            @Override public void onWriteCompleted(BidirectionalStream st, UrlResponseInfo info, ByteBuffer buf, boolean end) {
                writeRoom.release(buf.limit());
            }

            @Override public void onResponseTrailersReceived(BidirectionalStream st, UrlResponseInfo info, UrlResponseInfo.HeaderBlock trailers) { }

            @Override public void onSucceeded(BidirectionalStream st, UrlResponseInfo info) { finish(null); }

            @Override public void onFailed(BidirectionalStream st, UrlResponseInfo info, CronetException e) {
                finish(new IOException("h3: " + (e == null ? "failed" : e.getMessage())));
            }

            @Override public void onCanceled(BidirectionalStream st, UrlResponseInfo info) { finish(null); }
        };
    }

    /** Terminal callback: no other callback follows, so the executor can go. */
    private void finish(IOException e) {
        if (e != null && err == null && !closed) err = e;
        eof = true;
        ready.countDown();
        head.countDown();
        writeRoom.release(WRITE_BUDGET);        // wake a blocked writer; it sees the error
        inbox.offer(CLOSE);
        ex.shutdown();
    }

    boolean isAlive() { return !closed && !eof && err == null; }

    private void fill() throws IOException {
        if (curOff < cur.length) return;
        byte[] next;
        try { next = inbox.poll(got ? 1800 : 60, TimeUnit.SECONDS); }
        catch (InterruptedException e) { throw new IOException("interrupted"); }
        if (next == null) throw new IOException("h3 read timed out");
        if (next == CLOSE) {
            inbox.offer(CLOSE);                 // later reads see the end too
            if (err != null) throw new IOException(err.getMessage());
            throw new EOFException("h3 closed");
        }
        got = true;
        cur = next;
        curOff = 0;
        boolean resume;
        synchronized (rlock) {
            inboxBytes -= next.length;
            resume = paused && inboxBytes < INBOX_MAX / 2;
            if (resume) paused = false;
        }
        if (resume) {
            try {
                ex.execute(() -> { if (!closed && !eof) { rbuf.clear(); stream.read(rbuf); } });
            } catch (Exception ignored) { /* stream already over */ }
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
        if (curOff >= cur.length) fill();
        byte[] r = curOff == 0 ? cur : Arrays.copyOfRange(cur, curOff, cur.length);
        curOff = cur.length;
        return r;
    }

    @Override public void write(byte[] b, int off, int len) throws IOException {
        if (len <= 0) return;
        try {
            if (!ready.await(OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) throw new IOException("h3 stream not ready");
        } catch (InterruptedException e) { throw new IOException("interrupted"); }
        int pos = 0;
        while (pos < len) {
            if (closed) throw new IOException("stream closed");
            if (err != null) throw new IOException(err.getMessage());
            if (eof) throw new EOFException("h3 closed");
            int n = Math.min(len - pos, WRITE_MAX);
            try {
                if (!writeRoom.tryAcquire(n, 20, TimeUnit.SECONDS)) throw new IOException("h3 upload stall");
            } catch (InterruptedException e) { throw new IOException("interrupted"); }
            if (err != null || closed || eof) { writeRoom.release(n); throw new IOException(err != null ? err.getMessage() : "stream closed"); }
            ByteBuffer d = ByteBuffer.allocateDirect(n);
            d.put(b, off + pos, n);
            d.flip();
            try {
                synchronized (wlock) {
                    stream.write(d, false);
                    stream.flush();             // every write goes out at once: small game / ACK packets are not held back
                }
            } catch (RuntimeException e) {      // the stream ended between the checks above and the write
                writeRoom.release(n);
                throw new IOException(err != null ? err.getMessage() : "h3 closed");
            }
            pos += n;
        }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        try { if (stream != null) stream.cancel(); } catch (Throwable ignored) { }
        inbox.offer(CLOSE);
        writeRoom.release(WRITE_BUDGET);
    }
}
