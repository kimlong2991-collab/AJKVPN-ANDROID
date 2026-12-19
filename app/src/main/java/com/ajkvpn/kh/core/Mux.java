package com.ajkvpn.kh.core;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * AJK-MUX: many app connections (XTCP) and UDP associations (XUDP, QUIC included) inside a few long-lived AJK tunnels.
 *
 * Why: without mux every new app connection paid a full TCP + TLS + WebSocket / XHTTP setup (2-4 round trips) before its
 * first byte, and a connection that died silently (network switch, NAT timeout, mobile IP change) was only noticed by the
 * app minutes later. A mux session is set up once, kept warm, pinged, and declared dead within seconds, so every stream on
 * it fails at once and the apps reconnect immediately (no more "disconnect the VPN to get internet back").
 *
 * Wire format (inside one authenticated AJK channel opened with command {@link AjkChannel#CMD_MUX}). The server answers the
 * command with one status message ([0] = ok). After that every AJK channel message carries exactly one frame:
 * <pre>
 *   type(1) | stream id(4, big endian) | body
 *   1 OPEN_TCP  body = port(2) | host length(1) | host        server answers OK
 *   2 OPEN_UDP  body = port(2) | host length(1) | host        server answers OK; DATA = one datagram
 *   3 DATA      body = bytes
 *   4 FIN       half close (no more data from the sender)
 *   5 RST       stream gone (abort, or both sides finished)
 *   6 WND       body = credit(4): the receiver consumed this many more bytes (TCP streams only)
 *   7 PING      body = 8 bytes, answered by PONG with the same body (stream id 0)
 *   8 PONG
 *   9 OK        body = status(1): 0 connected, anything else failed
 * </pre>
 * Flow control: each side may have {@link #WINDOW} bytes of one TCP stream unacknowledged, so one slow app can never stall
 * the other streams of the session (no head-of-line blocking beyond the window). UDP is not flow controlled (dropped when
 * a queue is full, like real UDP).
 */
final class Mux {
    private Mux() { }

    static final int OPEN_TCP = 1, OPEN_UDP = 2, DATA = 3, FIN = 4, RST = 5, WND = 6, PING = 7, PONG = 8, OK = 9;
    /** Per stream, per direction. Must be the same constant as WINDOW in the server's mux.rs. */
    static final int WINDOW = 1024 * 1024;
    static final int HDR = 5;
    static final int MAX_DATA = AjkChannel.MAX_PAYLOAD - HDR;
    private static final int UDP_QUEUE = 512;

    static byte[] openBody(String host, int port) throws IOException {
        byte[] h = host.getBytes("UTF-8");
        if (h.length == 0 || h.length > 255) throw new IOException("bad host");
        byte[] b = new byte[3 + h.length];
        b[0] = (byte) (port >> 8); b[1] = (byte) port; b[2] = (byte) h.length;
        System.arraycopy(h, 0, b, 3, h.length);
        return b;
    }

    // ================================================================================================== session
    static final class Session {
        private final AjkChannel ch;
        private final ConcurrentHashMap<Integer, MStream> streams = new ConcurrentHashMap<Integer, MStream>();
        private final AtomicInteger nextId = new AtomicInteger(0);
        final long born = System.currentTimeMillis();
        volatile long lastRx = born;
        volatile long lastTx = born;
        volatile long pingAt = 0;               // a PING is outstanding since this time (0 = none)
        private volatile boolean dead;
        private volatile String why = "mux session closed";
        private final Object pongLock = new Object();
        private long pongVal = Long.MIN_VALUE;  // body of the last PONG (guarded by pongLock)
        /** streams ever opened (a fresh session is preferred while it is lightly used) */
        final AtomicInteger opened = new AtomicInteger();

        private Session(AjkChannel ch) { this.ch = ch; }

        /**
         * Authenticates a new session over [s]. Throws {@link Unsupported} when the server closed the channel without an
         * answer or refused the command (servers older than this feature), a plain IOException for anything else.
         */
        static Session open(Stream s, String secret, byte[] command, int timeoutMs) throws IOException {
            final AjkChannel ch;
            try {
                ch = AjkChannel.client(s, secret);
                ch.send(command, 0, command.length);
            } catch (IOException e) { s.close(); throw e; }
            final boolean[] done = {false, false};          // [0] answered, [1] timed out
            Thread dog = new Thread(new Runnable() {
                public void run() {
                    try { Thread.sleep(timeoutMs); } catch (InterruptedException e) { return; }
                    synchronized (done) { if (!done[0]) { done[1] = true; ch.close(); } }
                }
            }, "ajk-mux-hs");
            dog.setDaemon(true);
            dog.start();
            byte[] st;
            try {
                st = ch.recv();
            } catch (IOException e) {
                ch.close();
                boolean slow;
                synchronized (done) { slow = done[1]; }
                // closed by the server without an answer: an older server that does not know the MUX command
                if (!slow) throw new Unsupported("server closed the mux request");
                throw new IOException("mux handshake timed out");
            } finally {
                synchronized (done) { done[0] = true; }
                dog.interrupt();
            }
            if (st.length != 1 || st[0] != 0) { ch.close(); throw new Unsupported("server refused mux"); }
            final Session ses = new Session(ch);
            Thread rx = new Thread(new Runnable() { public void run() { ses.readLoop(); } }, "ajk-mux-rx");
            rx.setDaemon(true);
            rx.start();
            return ses;
        }

        boolean alive() { return !dead; }

        int active() { return streams.size(); }

        String reason() { return why; }

        /** Kills the session: every stream on it fails at once, so the apps reconnect right away. */
        void kill(String reason) {
            if (dead) return;
            why = reason;
            dead = true;
            ch.close();
            synchronized (pongLock) { pongLock.notifyAll(); }
            for (MStream m : streams.values()) m.lost();
            streams.clear();
        }

        void send(int type, int sid, byte[] b, int off, int len) throws IOException {
            if (dead) throw new IOException(why);
            byte[] f = new byte[HDR + len];
            f[0] = (byte) type;
            f[1] = (byte) (sid >>> 24); f[2] = (byte) (sid >>> 16); f[3] = (byte) (sid >>> 8); f[4] = (byte) sid;
            if (len > 0) System.arraycopy(b, off, f, HDR, len);
            try {
                ch.send(f, 0, f.length);
            } catch (IOException e) {
                kill("mux session lost (" + e.getMessage() + ")");
                throw e;
            }
            lastTx = System.currentTimeMillis();
        }

        private void sendQuiet(int type, int sid, byte[] b) {
            try { send(type, sid, b, 0, b.length); } catch (IOException ignored) { }
        }

        void ping() {
            if (dead || pingAt != 0) return;
            pingAt = System.currentTimeMillis();
            byte[] b = new byte[8];
            long t = pingAt;
            for (int i = 0; i < 8; i++) b[i] = (byte) (t >>> (56 - 8 * i));
            sendQuiet(PING, 0, b);
        }

        /**
         * One round trip on the open session (PING -> PONG), in milliseconds with fractions. Nothing is set up, so this is
         * the pure network round trip phone -> server -> phone, the same thing a speed test calls "ping".
         */
        double rtt(int timeoutMs) throws IOException {
            long v = System.nanoTime();
            byte[] b = new byte[8];
            for (int i = 0; i < 8; i++) b[i] = (byte) (v >>> (56 - 8 * i));
            long t0 = System.nanoTime();
            send(PING, 0, b, 0, 8);
            long end = t0 + timeoutMs * 1000000L;
            synchronized (pongLock) {
                while (pongVal != v) {
                    if (dead) throw new IOException(why);
                    long left = end - System.nanoTime();
                    if (left <= 0) throw new IOException("ping timed out");
                    try { pongLock.wait(Math.max(1L, left / 1000000L)); } catch (InterruptedException e) { throw new IOException("interrupted"); }
                }
            }
            return (System.nanoTime() - t0) / 1e6;
        }

        MStream openStream(boolean udp, String host, int port) throws IOException {
            if (dead) throw new IOException(why);
            int sid = nextId.incrementAndGet();
            MStream m = new MStream(this, sid, udp);
            streams.put(sid, m);
            opened.incrementAndGet();
            try {
                byte[] body = openBody(host, port);
                send(udp ? OPEN_UDP : OPEN_TCP, sid, body, 0, body.length);
            } catch (IOException e) {
                streams.remove(sid);
                throw e;
            }
            return m;
        }

        void forget(int sid) { streams.remove(sid); }

        private void readLoop() {
            try {
                while (!dead) {
                    byte[] f = ch.recv();
                    if (f.length == 0) { kill("server ended the mux session"); return; }
                    lastRx = System.currentTimeMillis();
                    pingAt = 0;                                   // any frame proves the session is alive
                    if (f.length < HDR) continue;
                    int type = f[0] & 0xff;
                    int sid = ((f[1] & 0xff) << 24) | ((f[2] & 0xff) << 16) | ((f[3] & 0xff) << 8) | (f[4] & 0xff);
                    if (type == PING) { byte[] b = java.util.Arrays.copyOfRange(f, HDR, f.length); sendQuiet(PONG, 0, b); continue; }
                    if (type == PONG) {
                        if (f.length >= HDR + 8) {
                            long v = 0;
                            for (int i = 0; i < 8; i++) v = (v << 8) | (f[HDR + i] & 0xff);
                            synchronized (pongLock) { pongVal = v; pongLock.notifyAll(); }
                        }
                        continue;
                    }
                    MStream m = streams.get(sid);
                    if (m == null) continue;
                    switch (type) {
                        case DATA: m.onData(f); break;
                        case FIN: m.onFin(); break;
                        case RST: m.onRst(); streams.remove(sid); break;
                        case WND:
                            if (f.length >= HDR + 4) m.onWnd(((f[5] & 0xff) << 24) | ((f[6] & 0xff) << 16) | ((f[7] & 0xff) << 8) | (f[8] & 0xff));
                            break;
                        case OK: m.onStatus(f.length > HDR ? f[HDR] & 0xff : 1); break;
                        default: break;
                    }
                }
            } catch (IOException e) {
                kill("mux session lost (" + e.getMessage() + ")");
            } catch (Throwable e) {
                kill("mux session error");
            }
        }
    }

    /** The server does not speak AJK-MUX: the client goes back to one tunnel per connection. */
    static final class Unsupported extends IOException {
        Unsupported(String m) { super(m); }
    }

    // ================================================================================================== stream
    static final class MStream {
        private final Session s;
        final int sid;
        final boolean udp;
        private final ArrayDeque<byte[]> q = new ArrayDeque<byte[]>();
        private int status = -1;                  // -1 not yet answered, 0 ok, >0 failed
        private boolean fin, rst, lost, closed, finSent;
        private long sendCredit = WINDOW;         // bytes we may still send (TCP)
        private int consumed;                     // bytes the app read since the last WND we sent
        private byte[] cur;
        private int curPos;

        MStream(Session s, int sid, boolean udp) { this.s = s; this.sid = sid; this.udp = udp; }

        // ---- from the session reader (never blocks)
        synchronized void onData(byte[] f) {
            if (closed) return;
            if (udp && q.size() >= UDP_QUEUE) return;               // UDP: drop like a full socket buffer would
            q.addLast(java.util.Arrays.copyOfRange(f, HDR, f.length));
            notifyAll();
        }
        synchronized void onFin() { fin = true; notifyAll(); }
        synchronized void onRst() { rst = true; fin = true; notifyAll(); }
        synchronized void lost() { lost = true; notifyAll(); }
        synchronized void onWnd(int n) { if (n > 0) { sendCredit += n; notifyAll(); } }
        synchronized void onStatus(int st) { status = st; notifyAll(); }

        private IOException gone() {
            return new IOException(lost ? s.reason() : "stream closed");
        }

        /** Waits for the server's connect answer. */
        synchronized void awaitStatus() throws IOException {
            while (status < 0) {
                if (lost || closed) throw gone();
                if (rst) throw new IOException("remote connect failed");
                try { wait(); } catch (InterruptedException e) { throw new IOException("interrupted"); }
            }
            if (status != 0) throw new IOException(udp ? "remote udp failed" : "remote connect failed");
        }

        /** Next chunk / datagram, null at end of stream. */
        byte[] read() throws IOException {
            awaitStatus();
            byte[] d;
            int grant = 0;
            synchronized (this) {
                while (true) {
                    d = q.pollFirst();
                    if (d != null) break;
                    if (lost) throw gone();
                    if (closed) throw new IOException("stream closed");
                    if (fin) return null;
                    try { wait(); } catch (InterruptedException e) { throw new IOException("interrupted"); }
                }
                if (!udp) {
                    consumed += d.length;
                    if (consumed >= WINDOW / 4 || (q.isEmpty() && consumed >= 32768)) { grant = consumed; consumed = 0; }
                }
            }
            if (grant > 0) {
                byte[] w = {(byte) (grant >>> 24), (byte) (grant >>> 16), (byte) (grant >>> 8), (byte) grant};
                try { s.send(WND, sid, w, 0, 4); } catch (IOException ignored) { }
            }
            return d;
        }

        /** TCP: all bytes, honouring the server's window. UDP: one datagram. */
        void write(byte[] b, int off, int len) throws IOException {
            if (udp) {
                if (len <= 0 || len > MAX_DATA) return;
                synchronized (this) { if (lost || closed || rst) throw gone(); }
                s.send(DATA, sid, b, off, len);
                return;
            }
            while (len > 0) {
                int n;
                synchronized (this) {
                    while (true) {
                        if (lost) throw gone();
                        if (closed || rst || finSent) throw new IOException("stream closed");
                        if (status > 0) throw new IOException("remote connect failed");
                        if (sendCredit > 0) break;
                        try { wait(1000); } catch (InterruptedException e) { throw new IOException("interrupted"); }
                    }
                    n = (int) Math.min(Math.min((long) len, (long) MAX_DATA), sendCredit);
                    sendCredit -= n;
                }
                s.send(DATA, sid, b, off, n);
                off += n;
                len -= n;
            }
        }

        /** Half close: tells the server this side sends nothing more. */
        void finish() throws IOException {
            synchronized (this) {
                if (finSent || closed) return;
                finSent = true;
            }
            s.send(FIN, sid, null, 0, 0);
        }

        void close() {
            boolean send;
            synchronized (this) {
                if (closed) return;
                closed = true;
                send = !lost && !rst;
                q.clear();
                notifyAll();
            }
            s.forget(sid);
            if (send) {
                try { s.send(RST, sid, null, 0, 0); } catch (IOException ignored) { }
            }
        }
    }

    // ================================================================================================== pool
    /**
     * A few sessions shared by all connections. A new stream goes to the live session with the fewest streams; another
     * session is opened in the background while the busiest one has more than {@link #SOFT_STREAMS}, up to [max] sessions,
     * so parallel downloads are spread over several TCP connections (one TCP connection alone tops out early on lossy
     * mobile links).
     */
    static final class Pool {
        interface Dialer {
            /** Opens a new authenticated session (underlying stream + AJK channel + MUX command). */
            Session dial() throws IOException;
        }

        private static final int SOFT_STREAMS = 6;
        private static final int HARD_STREAMS = 128;
        private static final long PING_IDLE_MS = 3000;      // nothing heard for this long: ping
        private final long deadMs;                          // ping unanswered / nothing heard for this long: session dead
        private final Dialer dialer;
        private final ArrayList<Session> list = new ArrayList<Session>();
        private volatile int max;
        private int dialing;
        private volatile boolean closed;
        volatile boolean unsupported;
        private int refusals;                   // handshakes the server closed without an answer, in a row
        private volatile long failUntil;
        private final java.util.concurrent.ScheduledExecutorService timer;

        Pool(Dialer d, int max, long deadMs) {
            this.dialer = d;
            this.max = Math.max(1, Math.min(16, max));
            this.deadMs = deadMs;
            this.timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(new java.util.concurrent.ThreadFactory() {
                public Thread newThread(Runnable r) { Thread t = new Thread(r, "ajk-mux-keeper"); t.setDaemon(true); return t; }
            });
            timer.scheduleWithFixedDelay(new Runnable() {
                public void run() { try { keep(); } catch (Throwable ignored) { } }
            }, 1, 1, java.util.concurrent.TimeUnit.SECONDS);
        }

        void setMax(int m) { max = Math.max(1, Math.min(16, m)); }

        /** Liveness: ping idle sessions, kill silent ones, drop the dead. */
        private void keep() {
            long now = System.currentTimeMillis();
            ArrayList<Session> snap;
            synchronized (list) { snap = new ArrayList<Session>(list); }
            for (Session s : snap) {
                if (!s.alive()) continue;
                long quiet = now - s.lastRx;
                if (s.pingAt != 0 && now - s.pingAt > deadMs) { s.kill("mux session timed out (no answer to ping)"); continue; }
                if (quiet > deadMs + PING_IDLE_MS) { s.kill("mux session timed out"); continue; }
                if (quiet >= PING_IDLE_MS) s.ping();
                // a session that carries nothing is closed after a while; one stays warm for the next connection
            }
            synchronized (list) {
                for (java.util.Iterator<Session> it = list.iterator(); it.hasNext(); ) if (!it.next().alive()) it.remove();
                int idle = 0;
                for (java.util.Iterator<Session> it = list.iterator(); it.hasNext(); ) {
                    Session s = it.next();
                    if (s.active() == 0 && now - s.lastTx > 120000 && now - s.lastRx > 4000) {
                        if (++idle > 1) { it.remove(); s.kill("idle"); }
                    }
                }
            }
        }

        /** Opens one session ahead of the first connection. */
        void warm() {
            synchronized (list) {
                if (closed || unsupported || !list.isEmpty() || dialing > 0) return;
                dialing++;
            }
            background();
        }

        private void background() {
            Thread t = new Thread(new Runnable() {
                public void run() {
                    Session s = null;
                    try { s = dialer.dial(); }
                    catch (Unsupported e) { refused(); }
                    catch (Throwable e) { failUntil = System.currentTimeMillis() + 3000; }
                    synchronized (list) {
                        dialing--;
                        if (s != null) {
                            refusals = 0;
                            if (closed || unsupported) s.kill("closed");
                            else list.add(s);
                        }
                        list.notifyAll();
                    }
                }
            }, "ajk-mux-dial");
            t.setDaemon(true);
            t.start();
        }

        /** A stream on the least loaded live session; dials (blocking) when there is none. */
        MStream open(boolean udp, String host, int port) throws IOException {
            for (int attempt = 0; attempt < 3; attempt++) {
                if (closed) throw new IOException("closed");
                if (unsupported) throw new Unsupported("mux not supported");
                Session best = null;
                boolean grow = false;
                synchronized (list) {
                    for (Session s : list) {
                        if (!s.alive() || s.active() >= HARD_STREAMS) continue;
                        if (best == null || s.active() < best.active()) best = s;
                    }
                    int live = 0;
                    for (Session s : list) if (s.alive()) live++;
                    if ((best == null || best.active() >= SOFT_STREAMS) && live + dialing < max
                            && System.currentTimeMillis() >= failUntil) {
                        dialing++;
                        grow = true;
                    }
                }
                if (best == null) {
                    Session fresh;
                    if (grow) {
                        try {
                            fresh = dialer.dial();
                        } catch (Unsupported e) {
                            refused();
                            synchronized (list) { dialing--; list.notifyAll(); }
                            throw e;
                        } catch (IOException e) {
                            failUntil = System.currentTimeMillis() + 1500;
                            synchronized (list) { dialing--; list.notifyAll(); }
                            throw e;
                        }
                        synchronized (list) { dialing--; refusals = 0; if (closed) fresh.kill("closed"); else list.add(fresh); list.notifyAll(); }
                    } else {
                        // someone else is dialing (or we just failed): wait for it briefly
                        synchronized (list) {
                            long end = System.currentTimeMillis() + 15000;
                            while (!closed && dialing > 0 && liveCount() == 0) {
                                long left = end - System.currentTimeMillis();
                                if (left <= 0) break;
                                try { list.wait(left); } catch (InterruptedException e) { throw new IOException("interrupted"); }
                            }
                            if (liveCount() == 0 && dialing == 0 && attempt == 2) throw new IOException("mux: no session");
                        }
                        if (sessions() == 0 && System.currentTimeMillis() < failUntil) throw new IOException("mux: server not reachable");
                        continue;
                    }
                    best = fresh;
                } else if (grow) {
                    background();
                }
                try {
                    return best.openStream(udp, host, port);
                } catch (IOException e) {
                    // that session just died: try the next one
                }
            }
            throw new IOException("mux: no usable session");
        }

        /** Two refusals in a row (one could be a network blip): this server has no mux, stop asking. */
        private void refused() {
            synchronized (list) { if (++refusals >= 2) unsupported = true; }
        }

        private int liveCount() {
            int n = 0;
            for (Session s : list) if (s.alive()) n++;
            return n;
        }

        /** Network changed / disconnect: every session is bound to the old path, kill them now. */
        void killAll(String why) {
            ArrayList<Session> all;
            synchronized (list) { all = new ArrayList<Session>(list); list.clear(); }
            for (Session s : all) s.kill(why);
            failUntil = 0;
        }

        void close() {
            closed = true;
            timer.shutdownNow();
            killAll("closed");
        }

        int sessions() { synchronized (list) { return liveCount(); } }
    }
}
