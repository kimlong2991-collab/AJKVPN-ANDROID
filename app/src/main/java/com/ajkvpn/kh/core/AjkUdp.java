package com.ajkvpn.kh.core;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The "UDP" server type: sockets, server ports, login and threads around one {@link UdpSession}.
 *
 * All connections of the phone share one session, so a new connection costs no round trip of its own: its first data leaves at once.
 * The server listens on a range of ports and packets go to many of them in turn (no single long, busy UDP connection that a mobile
 * network slows down); ports that get nothing through are found and left out by themselves. The session is known by a number inside the
 * packets, not by the phone's address: after Wi-Fi <-> mobile data it simply goes on, and so do the connections of the apps.
 */
public final class AjkUdp {
    // ------------------------------------------------------------------ settings (Settings > UDP transport), read at connect
    /** Mbit/s limits, 0 = automatic. */
    public static volatile int upMbps = 0, downMbps = 0;
    /** Largest IP packet, 0 = automatic. */
    public static volatile int mtu = 0;
    /** Port hopping: 0 = every packet, > 0 = every n seconds, -1 = off. */
    public static volatile int hop = 0;
    /** Receive window of one connection in MB, 0 = automatic. */
    public static volatile int windowMb = 0;
    /** Seconds without any answer after which the session is given up. */
    public static volatile int idleSec = 30;
    /** Path MTU discovery: larger packets when the network takes them. */
    public static volatile boolean pmtud = true;

    private static final int ACTIVE = 16, SOCKETS = 4;
    private static final long CONNECT_MS = 8000;
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final SecureRandom RND = new SecureRandom();

    /** One session with its handshake done. */
    private final class Live {
        UdpSession s;
        byte[] cid, rxKey;
        InetAddress ip;
    }

    private final Profile p;
    private final byte[] obfs;
    private final int[] obfsPad;                                 // guarded by lock, like everything below
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition timer = lock.newCondition(), change = lock.newCondition();
    private volatile Live live;
    private boolean connecting, closed;
    private IOException failure;
    private long failedAt;
    /**
     * Several source ports: phones give each socket only a small buffer (often 200 KB), which a fast 4G / 5G burst fills in a few ms; and
     * each has its own thread that decrypts.
     */
    private DatagramSocket[] socks;
    private int sockTurn;
    private final ArrayDeque<Object[]> old = new ArrayDeque<Object[]>();      // {socket, close at}
    private long armed;
    private boolean ticking;
    private int epoch;
    private long movedAt = Long.MIN_VALUE / 2, nudgeAt;
    private int moves;
    /** The handshake that is waiting for its answer. */
    private byte[] waitCid, waitNonce;
    private Object[] answer;
    private final Ports ports;
    private final DatagramPacket pkt = new DatagramPacket(new byte[0], 0);

    AjkUdp(Profile p) {
        this.p = p;
        try {
            obfs = java.security.MessageDigest.getInstance("SHA-256").digest(("AJK-UDP|" + p.obfs).getBytes(UTF8));
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
        obfsPad = FastChaPoly.maskKey(obfs);
        int[] r = p.portRange();
        ports = new Ports(r[0], r[1]);
    }

    private static long us() { return System.nanoTime() / 1000L; }

    // ============================================================================================ server ports

    /**
     * Which of the server's ports the next packet goes to. Only ports that have answered carry data; new ones are tried with a small
     * test packet first, so a port that a network blocks never costs a connection any time.
     */
    private static final class Ports implements UdpSession.PortWatch {
        final int lo, n, want;
        final int every = hop;
        final Random rnd = new Random();
        final java.util.ArrayList<Integer> good = new java.util.ArrayList<Integer>();
        final HashMap<Integer, Long> testing = new HashMap<Integer, Long>();
        final HashMap<Integer, Integer> misses = new HashMap<Integer, Integer>();
        final HashMap<Integer, Long> bad = new HashMap<Integer, Long>();
        int turn, slot;
        long moveAt;

        Ports(int lo, int hi) {
            this.lo = lo;
            this.n = hi - lo + 1;
            this.want = every == 0 ? Math.min(n, ACTIVE) : 1;
        }

        private int fresh(long now) {
            for (int i = 0; i < 60; i++) {
                int c = lo + rnd.nextInt(n);
                Long until = bad.get(c);
                if ((until == null || until < now) && !good.contains(c) && !testing.containsKey(c)) return c;
            }
            bad.clear();
            return lo + rnd.nextInt(n);
        }

        /** Nothing is known any more (another network, or silence). */
        void forget() { good.clear(); testing.clear(); misses.clear(); bad.clear(); }

        int next(long now) {
            if (n == 1) return lo;
            if (good.isEmpty()) return fresh(now);
            turn = (turn + 1) % good.size();
            return good.get(turn);
        }

        /** A port to try now, or -1. */
        int test(long now) {
            if (n == 1 || good.isEmpty() || n <= good.size()) return -1;
            for (java.util.Iterator<Long> it = testing.values().iterator(); it.hasNext(); ) if (it.next() + 3_000_000 < now) it.remove();
            boolean more = good.size() + testing.size() < want;
            // the set itself moves on over the whole range all the time
            boolean move = every >= 0 && now > moveAt && testing.isEmpty();
            if (!more && !move) return -1;
            if (!more) moveAt = now + (every > 0 ? every * 1_000_000L : 2_000_000);
            int c = fresh(now);
            testing.put(c, now);
            return c;
        }

        void proven(int port) {
            if (port < lo || port >= lo + n) return;
            misses.remove(port);
            boolean tested = testing.remove(port) != null;
            if (good.contains(port)) return;
            if (good.size() < want) good.add(port);
            else if (tested) { slot = (slot + 1) % good.size(); good.set(slot, port); }
        }

        @Override public void result(int port, boolean arrived) {
            if (n == 1) return;
            if (arrived) { proven(port); return; }
            if (testing.remove(port) != null) {
                // lost once is bad luck, twice is a closed port
                Integer m = misses.get(port);
                if (m != null || rnd.nextInt(3) > 0) bad.put(port, us() + 60_000_000L);
                else misses.put(port, 1);
                return;
            }
            Integer m = misses.get(port);
            misses.put(port, m == null ? 1 : m + 1);
            if (m != null && m >= 3 && good.size() > 1) {        // the others get through and this one stopped
                misses.remove(port);
                good.remove((Integer) port);
                bad.put(port, us() + 120_000_000L);
            }
        }
    }

    // ============================================================================================ login

    private static byte[] cat(byte[]... a) {
        int n = 0;
        for (byte[] b : a) n += b.length;
        byte[] r = new byte[n];
        n = 0;
        for (byte[] b : a) { System.arraycopy(b, 0, r, n, b.length); n += b.length; }
        return r;
    }

    private static byte[] be(long v, int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (v >>> (8 * (n - 1 - i)));
        return b;
    }

    private static long window() {
        long heap = Runtime.getRuntime().maxMemory();
        long w = (windowMb > 0 ? windowMb : 16) * (1L << 20);
        return Math.max(1L << 20, Math.min(w, heap / 4));
    }

    private static int maxPayload(InetAddress ip) {
        int m = !pmtud ? UdpSession.BASE + 28 : mtu > 0 ? Math.max(mtu, UdpSession.BASE + 28) : 1500;
        return Math.max(UdpSession.BASE, m - (ip instanceof java.net.Inet6Address ? 48 : 28));
    }

    /** The open session; opens one when there is none. Several callers at once share one login. */
    private Live session() throws IOException {
        lock.lock();
        try {
            long end = us() + (CONNECT_MS + 1500) * 1000L;
            while (true) {
                if (closed) throw new IOException("closed");
                if (live != null && live.s.dead < 0) return live;
                if (!connecting) break;
                long left = end - us();
                if (left <= 0) throw new IOException("Server did not answer in time (UDP)");
                change.await(left, TimeUnit.MICROSECONDS);
                if (!connecting && live == null && failure != null && us() - failedAt < 300_000) throw new IOException(failure.getMessage());
            }
            connecting = true;
            live = null;
            try {
                Live l = login();
                live = l;
                failure = null;
                nudgeAt = 0;
                moves = 0;
                startTimer();
                pump(us());
                return l;
            } catch (IOException e) {
                failure = e;
                failedAt = us();
                throw e;
            } finally {
                connecting = false;
                change.signalAll();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        } finally {
            lock.unlock();
        }
    }

    /** Holds the lock; lets go of it while it waits. */
    private Live login() throws IOException, InterruptedException {
        InetAddress[] ips;
        lock.unlock();
        try { ips = Transport.lookup(p.address); } finally { lock.lock(); }
        if (ips.length == 0) throw new java.net.UnknownHostException(p.address);
        byte[] secret = p.secret.getBytes(UTF8), nonce = new byte[16], cid = new byte[8];
        RND.nextBytes(nonce);
        RND.nextBytes(cid);
        byte[] body;
        InetAddress ip = ips[0];
        int pay = maxPayload(ip);
        long win = window();
        try {
            byte[] ts = be(System.currentTimeMillis() / 1000L, 8);
            byte[] tag = java.util.Arrays.copyOf(AjkChannel.hmac(secret, cat("AJK-auth".getBytes(UTF8), nonce, ts)), 16);
            byte[] cmd = AjkChannel.encodeCommand(AjkChannel.CMD_UDP, "0.0.0.0", 0, 0, AjkChannel.localIp());
            byte[] par = cat(new byte[]{1}, be(win >> 10, 4), be(downMbps * 125L, 4), be(pay, 2), be(idleSec, 2), be(cmd.length, 2), cmd);
            par = java.util.Arrays.copyOf(par, Math.max(par.length, UdpSession.BASE - UdpSession.OVERHEAD - 40));
            body = cat(nonce, ts, tag, new ChaCha20Poly1305(AjkChannel.hkdf(secret, nonce, "AJK udp init")).seal(0, par, 0, par.length));
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException("crypto init failed: " + e);
        }
        byte[] init = UdpSession.pack(cid, UdpSession.PN_INIT, body, obfsPad);
        waitCid = cid;
        waitNonce = nonce;
        answer = null;
        int my = epoch;
        long t0 = us(), wait = 250_000;
        HashMap<Integer, Long> at = new HashMap<Integer, Long>();
        openSocket();
        ports.forget();
        IOException io = null;
        try {
            for (int tries = 0; ; tries++) {
                if (closed) throw new IOException("closed");
                if (my != epoch) { my = epoch; openSocket(); }             // the network changed meanwhile
                ip = ips[tries < 3 ? 0 : tries % ips.length];
                // several ports at once: some may be closed on the way
                for (int k = 0; k < Math.min(ports.n, tries == 0 ? 4 : 3); k++) {
                    try { socks[k % socks.length].send(new DatagramPacket(init, init.length, ip, ports.next(us()))); }
                    catch (IOException e) { io = e; }
                }
                long end = us() + wait;
                while (answer == null && my == epoch && !closed) {
                    long left = end - us();
                    if (left <= 0) break;
                    change.await(left, TimeUnit.MICROSECONDS);
                }
                if (answer != null) break;
                if (us() - t0 > CONNECT_MS * 1000L)
                    throw new IOException(io != null ? "No network for UDP: " + io.getMessage()
                            : "Server did not answer in time (UDP port, secret or phone clock?)");
                wait = Math.min(1_200_000, wait * 3 / 2);
            }
        } finally {
            waitCid = null;
        }
        if (answer.length == 1) throw new IOException((String) answer[0]);
        byte[] a = (byte[]) answer[0];
        UdpSession.Cfg c = new UdpSession.Cfg();
        c.window = win;
        c.sessionCap = Math.max(win, Math.min(32L << 20, Runtime.getRuntime().maxMemory() / 4));
        c.peerWindow = UdpSession.u32(a, 17) << 10;
        long allowed = UdpSession.u32(a, 21) * 1000L, own = upMbps * 125_000L;
        c.rate = allowed == 0 ? own : own == 0 ? allowed : Math.min(own, allowed);
        c.maxPayload = Math.min(maxPayload(ip), (a[25] & 0xff) << 8 | a[26] & 0xff);
        c.idleUs = Math.max(10, idleSec) * 1_000_000L;
        c.rttUs = Math.min(us() - t0, 1_000_000);
        c.ports = ports;
        Live l = new Live();
        l.cid = cid;
        l.ip = (InetAddress) answer[1];
        ports.proven((Integer) answer[2]);
        try {
            byte[] salt = cat(nonce, java.util.Arrays.copyOfRange(a, 1, 17));
            l.s = new UdpSession(c, us(), cid, obfs, AjkChannel.hkdf(secret, salt, "AJK udp c2s"));
            l.rxKey = AjkChannel.hkdf(secret, salt, "AJK udp s2c");
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException("crypto init failed: " + e);
        }
        answer = null;
        return l;
    }

    private static String refused(int why) {
        switch (why) {
            case 1: return "Client disabled, expired or over its traffic limit";
            case 2: return "The phone's clock is wrong: set date and time to automatic";
            default: return "The server refused the login";
        }
    }

    /** The answer to a login: PN_ACCEPT = nonce8 | AEAD(version, random16, window KB, rate KB/s, max payload), PN_REFUSE = nonce8 | AEAD(reason). */
    private void loginAnswer(long pn, byte[] b, int len, InetAddress from, int port) {
        if (answer != null || len < UdpSession.HDR + 8 + UdpSession.TAG + 1) return;
        try {
            byte[] key = AjkChannel.hkdf(p.secret.getBytes(UTF8), waitNonce, "AJK udp accept");
            long n = 0;
            for (int i = 7; i >= 0; i--) n = n << 8 | b[UdpSession.HDR + i] & 0xff;
            byte[] a = new ChaCha20Poly1305(key).open(n, b, UdpSession.HDR + 8, len - UdpSession.HDR - 8);
            if (pn == UdpSession.PN_REFUSE) answer = new Object[]{refused(a[0])};
            else if (a.length >= 27 && a[0] == 1) answer = new Object[]{a, from, port};
            change.signalAll();
        } catch (IOException | java.security.GeneralSecurityException ignored) { }  // not from our server
    }

    // ============================================================================================ sockets and threads

    /** Holds the lock. New source ports; the old ones still listen for what is under way. */
    private void openSocket() throws IOException {
        DatagramSocket[] a = new DatagramSocket[hop < 0 ? 1 : SOCKETS];
        int n = 0;
        try {
            for (; n < a.length; n++) {
                DatagramSocket s = a[n] = new DatagramSocket();
                try { s.setReceiveBufferSize(Integer.getInteger("ajk.rcvbuf", 8 << 20)); } catch (Exception ignored) { }
                try { s.setSendBufferSize(4 << 20); } catch (Exception ignored) { }
                Thread t = new Thread(() -> receive(s), "ajk-udp-in");
                t.setDaemon(true);
                t.setPriority(Thread.MAX_PRIORITY);
                t.start();
            }
        } catch (IOException | Error e) {                        // no socket or no thread left: go on with what there is
            if (a[n] != null) a[n].close();
            if (n == 0) throw new IOException("no UDP socket: " + e.getMessage());
            a = java.util.Arrays.copyOf(a, n);
        }
        if (socks != null) for (DatagramSocket s : socks) old.addLast(new Object[]{s, us() + 3_000_000});
        while (old.size() > 3 * SOCKETS) ((DatagramSocket) old.pollFirst()[0]).close();
        socks = a;
    }

    private void receive(DatagramSocket s) {
        byte[] b = new byte[2048];
        DatagramPacket d = new DatagramPacket(b, b.length);
        int[] pad = obfsPad.clone();                             // this thread's own
        Live of = null;
        ChaCha20Poly1305 rx = null;
        int errors = 0;
        while (!s.isClosed()) {
            try {
                d.setLength(b.length);
                s.receive(d);
                errors = 0;
            } catch (IOException e) {
                if (s.isClosed() || ++errors > 20) return;
                try { Thread.sleep(20); } catch (InterruptedException x) { return; }
                continue;
            }
            try {
                int len = d.getLength();
                if (len < UdpSession.OVERHEAD) continue;
                FastChaPoly.mask(pad, b, len);
                long pn = UdpSession.u32(b, 8);
                Live l = live;
                if (pn <= UdpSession.PN_MAX) {
                    if (l == null || !same(b, l.cid)) continue;
                    if (l != of) { rx = new ChaCha20Poly1305(l.rxKey); of = l; }
                    byte[] plain = rx.open(pn, b, UdpSession.HDR, len - UdpSession.HDR);
                    lock.lock();
                    try {
                        long now = us();
                        if (l.s.onPacket(now, pn, plain)) { nudgeAt = 0; moves = 0; }
                        if (l == live) pump(now);
                    } finally { lock.unlock(); }
                } else {
                    lock.lock();
                    try { special(b, len, pn, d.getAddress(), d.getPort()); } finally { lock.unlock(); }
                }
            } catch (IOException | RuntimeException ignored) { }  // not genuine: keep listening
        }
    }

    /** Holds the lock: login answers and "I do not know you". */
    private void special(byte[] b, int len, long pn, InetAddress from, int port) {
        if (waitCid != null && same(b, waitCid) && (pn == UdpSession.PN_ACCEPT || pn == UdpSession.PN_REFUSE)) {
            loginAnswer(pn, b, len, from, port);
            return;
        }
        Live l = live;
        if (l == null || !same(b, l.cid) || pn != UdpSession.PN_RESET) return;
        try {                                                    // the server was restarted
            byte[] t = AjkChannel.hmac(obfs, cat("AJK-rst".getBytes(UTF8), l.cid, java.util.Arrays.copyOfRange(b, 12, 20)));
            int x = len == 36 ? 0 : 1;
            for (int i = 0; i < 16 && x == 0; i++) x |= t[i] ^ b[20 + i];
            if (x == 0) l.s.end(0);
        } catch (java.security.GeneralSecurityException ignored) { }
    }

    private static boolean same(byte[] b, byte[] cid) {
        for (int i = 0; i < 8; i++) if (b[i] != cid[i]) return false;
        return true;
    }

    /** Holds the lock: sends whatever may go now and sets the alarm. */
    private void pump(long now) {
        Live l = live;
        if (l == null) return;
        byte[] d;
        boolean busy = false;
        while ((d = l.s.poll(now)) != null) {
            busy = true;
            if (!send(l, d, ports.next(now))) break;             // no network right now: the repeats go on until there is one
        }
        int test;
        while (busy && l.s.dead < 0 && (test = ports.test(now)) >= 0) if (!send(l, l.s.test(now), test)) break;
        if (l.s.nextTimeout(now) < armed) timer.signal();
    }

    private boolean send(Live l, byte[] d, int port) {
        l.s.sentTo(port);
        try {
            pkt.setData(d);
            pkt.setAddress(l.ip);
            pkt.setPort(port);
            sockTurn = (sockTurn + 1) % socks.length;
            socks[sockTurn].send(pkt);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private void startTimer() {
        if (ticking) return;
        Thread t = new Thread(this::tick, "ajk-udp-out");
        t.setDaemon(true);
        t.setPriority(Thread.MAX_PRIORITY);
        t.start();
        ticking = true;
    }

    private void tick() {
        lock.lock();
        try {
            while (!closed && live != null && live.s.dead < 0) {
                long now = us();
                while (!old.isEmpty() && (Long) old.peekFirst()[1] <= now) ((DatagramSocket) old.pollFirst()[0]).close();
                long silent = live.s.silentFor(now);
                // Nothing comes back: another source port and other server ports often get through where the old ones do not
                if (silent > 2_500_000 && now >= nudgeAt) {
                    nudgeAt = now + Math.min(8_000_000, 2_500_000 + silent / 2);
                    ports.forget();
                    try { openSocket(); } catch (IOException ignored) { }
                    live.s.ask();
                }
                pump(now);
                long t = live.s.nextTimeout(us());
                if (silent > 0 || live.s.silentFor(now) > 0) t = Math.min(t, now + 500_000);
                if (!old.isEmpty()) t = Math.min(t, (Long) old.peekFirst()[1]);
                armed = t;
                long wait = t - us();
                if (wait > 0) timer.awaitNanos(Math.max(200_000, wait * 1000L));
                armed = 0;
            }
        } catch (InterruptedException ignored) {
        } finally {
            ticking = false;
            armed = 0;
            if (!connecting && socks != null && (closed || live == null || live.s.dead >= 0)) closeSockets();
            lock.unlock();
        }
    }

    private void closeSockets() {
        if (socks != null) for (DatagramSocket s : socks) s.close();
        socks = null;
        for (Object[] o : old) ((DatagramSocket) o[0]).close();
        old.clear();
    }

    /**
     * The phone is on another network, or nothing came through for a while. The session moves to a new socket and goes on; when that has
     * already been tried without an answer, it is given up and the next connection logs in anew.
     */
    void moved() {
        lock.lock();
        try {
            epoch++;
            change.signalAll();
            Live l = live;
            if (l == null || l.s.dead >= 0) return;
            long now = us();
            boolean unheard = l.s.lastRx < movedAt;
            if ((unheard && now - movedAt > 2_500_000) || ++moves > 6) {
                l.s.end(0);
                timer.signal();
                return;
            }
            if (!unheard) movedAt = now;
            nudgeAt = now + 2_500_000;
            ports.forget();
            try { openSocket(); } catch (IOException ignored) { }
            l.s.moved(now);
            pump(now);
        } finally {
            lock.unlock();
        }
    }

    /** On a thread and a socket of its own: this may be the app's main thread, where Android allows no network. */
    private static void goodbye(DatagramPacket d) {
        try {
            Thread t = new Thread(() -> {
                try (DatagramSocket s = new DatagramSocket()) { s.send(d); } catch (IOException | RuntimeException ignored) { }
            }, "ajk-udp-bye");
            t.setDaemon(true);
            t.start();
        } catch (Error ignored) { }                              // no thread left: the server notices by itself
    }

    /** Ends the session; the next connection logs in again. */
    void hangUp() {
        lock.lock();
        try {
            Live l = live;
            if (l == null || l.s.dead >= 0) return;
            l.s.close(0);
            byte[] bye = l.s.poll(us());                         // the server frees the session at once
            l.s.end(0);
            if (bye != null) goodbye(new DatagramPacket(bye, bye.length, l.ip, ports.next(us())));
            timer.signal();
        } finally {
            lock.unlock();
        }
    }

    void close() {
        lock.lock();
        try {
            if (closed) return;
            hangUp();
            closed = true;
            change.signalAll();
            timer.signal();
            if (!ticking) closeSockets();
        } finally {
            lock.unlock();
        }
    }

    /** Lowest round trip phone -> server -> phone in ms, as measured by the packets themselves. */
    long rtt() {
        lock.lock();
        try { return live == null ? -1 : Math.max(1, Math.round(live.s.minRtt / 1000.0)); } finally { lock.unlock(); }
    }

    String debug() {
        lock.lock();
        try { return live == null ? "-" : live.s.debug(us()); } finally { lock.unlock(); }
    }

    // ============================================================================================ connections

    private static byte[] host(String h) throws IOException {
        byte[] b = h.getBytes(UTF8);
        if (b.length == 0 || b.length > 250) throw new IOException("bad host");
        return b;
    }

    /** One TCP connection. Blocking. */
    final class Conn {
        private final Live l;
        private final UdpSession.Stream s;
        private byte[] rest;
        private boolean checked;

        private Conn(Live l, UdpSession.Stream s) { this.l = l; this.s = s; }

        void write(byte[] d, int off, int len) throws IOException {
            lock.lock();
            try {
                while (len > 0) {
                    long now = us();
                    int k = l.s.write(now, s, d, off, len);
                    if (k < 0) throw new IOException("connection closed");
                    if (k > 0) { pump(now); off += k; len -= k; } else s.cond.await();
                }
            } catch (InterruptedException e) {
                throw new java.io.InterruptedIOException();
            } finally {
                lock.unlock();
            }
        }

        void finish() {
            lock.lock();
            try { l.s.finish(s); pump(us()); } finally { lock.unlock(); }
        }

        /** Waits until the server has connected to the target. */
        void await() throws IOException {
            if (checked) return;
            byte[] d = next();
            if (d == null) throw new java.io.EOFException("connection closed");
            if (d[0] != 0) throw new IOException("remote connect failed");
            checked = true;
            if (d.length > 1) rest = java.util.Arrays.copyOfRange(d, 1, d.length);
        }

        /** null = the end. */
        byte[] read() throws IOException {
            await();
            byte[] r = rest;
            if (r != null) { rest = null; return r; }
            return next();
        }

        private byte[] next() throws IOException {
            lock.lock();
            try {
                while (true) {
                    byte[] d = l.s.read(s, AjkChannel.MAX_PAYLOAD * 4);
                    if (d == UdpSession.EOF) return null;
                    if (d == UdpSession.GONE) throw new IOException("connection closed");
                    if (d != null) { pump(us()); return d; }
                    s.cond.await();
                }
            } catch (InterruptedException e) {
                throw new java.io.InterruptedIOException();
            } finally {
                lock.unlock();
            }
        }

        void close() {
            lock.lock();
            try { l.s.closeStream(s); s.cond.signalAll(); pump(us()); } finally { lock.unlock(); }
        }
    }

    Conn openTcp(String host, int port) throws IOException {
        byte[] h = host(host);
        byte[] head = cat(new byte[]{(byte) h.length}, h, be(port, 2));
        Live l = session();
        lock.lock();
        try {
            UdpSession.Stream s = l.s.openStream();
            s.cond = lock.newCondition();
            if (l.s.write(us(), s, head, 0, head.length) < 0) throw new IOException("connection closed");
            // sent together with the app's first data when that comes within a moment, else by itself
            pump(us());
            return new Conn(l, s);
        } finally {
            lock.unlock();
        }
    }

    /** One UDP flow. */
    final class Dgrams {
        private final Live l;
        private final UdpSession.Flow f;

        private Dgrams(Live l, UdpSession.Flow f) { this.l = l; this.f = f; }

        void send(byte[] d, int off, int len) throws IOException {
            lock.lock();
            try {
                if (l.s.dead >= 0 || f.closed) throw new IOException("connection closed");
                long now = us();
                l.s.sendDgram(now, f, d, off, len);
                pump(now);
            } finally {
                lock.unlock();
            }
        }

        void sendMany(java.util.List<byte[]> many) throws IOException {
            lock.lock();
            try {
                if (l.s.dead >= 0 || f.closed) throw new IOException("connection closed");
                long now = us();
                for (byte[] d : many) l.s.sendDgram(now, f, d, 0, d.length);
                pump(now);
            } finally {
                lock.unlock();
            }
        }

        /** null = the end. */
        byte[] recv() throws IOException {
            lock.lock();
            try {
                while (true) {
                    byte[] d = f.take();
                    if (d != null) return d;
                    if (f.closed || l.s.dead >= 0) return null;
                    f.cond.await();
                }
            } catch (InterruptedException e) {
                throw new java.io.InterruptedIOException();
            } finally {
                lock.unlock();
            }
        }

        void close() {
            lock.lock();
            try { l.s.closeFlow(f); pump(us()); } finally { lock.unlock(); }
        }
    }

    Dgrams openUdp(String host, int port) throws IOException {
        byte[] h = host(host);
        Live l = session();
        lock.lock();
        try {
            UdpSession.Flow f = l.s.openFlow(h, port);
            f.cond = lock.newCondition();
            return new Dgrams(l, f);
        } finally {
            lock.unlock();
        }
    }
}
