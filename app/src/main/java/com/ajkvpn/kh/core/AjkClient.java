package com.ajkvpn.kh.core;

import java.io.IOException;

/** Opens tunnels to a server described by a {@link Profile}. Thread-safe; holds no connection itself. */
public final class AjkClient implements Upstream {
    private final Profile profile;
    /**
     * WebSocket was refused (a CDN stripped it) AND the server answered XHTTP on the same path: later connections use XHTTP directly.
     * Before, one refusal was enough. A CDN's short 502 or a restart of the server then sent every connection of the session to
     * XHTTP, which a WebSocket inbound does not answer: "connected" without internet until the VPN was connected again.
     */
    private volatile boolean wsRefused;

    /** Congestion control asked of the server for this client's connections: 0 = server default, 1 = BBR, 2 = CUBIC. */
    private volatile int cc;

    // ---- pre-warmed WebSocket pool: TCP (+TLS) + HTTP upgrade done before the first byte is needed (saves 2-3 RTT)
    private static final long POOL_TTL_MS = 6000;       // the server drops an idle un-authenticated socket after 15 s
    private static final long POOL_TTL_V2_MS = 3000;    // V2Ray: Xray waits only 4 s for the request (rpanel 10 s)
    private static final long POOL_ACTIVE_V2_MS = 30000;
    private static final int POOL_TARGET = 2;
    /** While pages with many pictures are opened: more are kept ready, each one saves 2-4 round trips. */
    private static final int POOL_BUSY = 8;
    private static final long POOL_BUSY_MS = 10000;
    private static final long JOIN_MS = 3000;
    private static final boolean POOL_XHTTP = true;
    private static final long POOL_ACTIVE_MS = 120000;  // keep the pool topped up while a flow was opened in the last 2 minutes
    private static final java.util.concurrent.ExecutorService WARM = java.util.concurrent.Executors.newCachedThreadPool(
            new java.util.concurrent.ThreadFactory() {
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "ajk-warm");
                    t.setDaemon(true);
                    return t;
                }
            });
    private static final class Warm {
        final Stream s; final long at;
        Warm(Stream s, long at) { this.s = s; this.at = at; }
    }
    /** A V2Ray connection waiting for its request; only {@link #openV2} uses it as a connection. */
    private static final class V2Stream implements Stream {
        final V2Conn c;
        V2Stream(V2Conn c) { this.c = c; }
        public void readFully(byte[] b, int off, int len) throws IOException { throw new IOException("not started"); }
        public void write(byte[] b, int off, int len) throws IOException { throw new IOException("not started"); }
        public void close() { c.close(); }
    }

    private long ttl() { return profile.isV2ray() ? POOL_TTL_V2_MS : POOL_TTL_MS; }

    private final java.util.ArrayDeque<Warm> pool = new java.util.ArrayDeque<Warm>();
    private int filling;
    private int want = POOL_TARGET;                     // guarded by pool
    private long missedAt;
    private int waiting;                                // guarded by pool
    /** Counts resets: a connection whose opening began before the last one belongs to the old network. */
    private int gen;
    private final java.util.concurrent.atomic.AtomicInteger fails = new java.util.concurrent.atomic.AtomicInteger();

    /** The last connections to the server all failed. */
    public boolean failing() { return fails.get() >= 3; }

    private static void closeSoon(final Stream s) {
        try {
            WARM.execute(new Runnable() { public void run() { s.close(); } });   // an XHTTP one flushes for up to 3 s
        } catch (Throwable e) { /* no thread left */ }
    }
    private long noFillUntil;
    private volatile boolean poolOn;
    private volatile long lastUse;
    private java.util.concurrent.ScheduledExecutorService keeper;

    public AjkClient(Profile p) {
        Profile c = p.copy();
        c.validate();
        this.profile = c;
        this.link = c.isUdp() ? new AjkUdp(c) : null;
    }

    /** UDP server: the one session all connections share. */
    private final AjkUdp link;

    @Override public boolean survivesNetworkChange() { return link != null; }

    public Profile profile() { return profile; }

    /** 0 = server default, 1 = BBR, 2 = CUBIC (anything else = default). */
    public void setCongestion(int id) { cc = (id >= 1 && id <= 4) ? id : 0; }   // 1 BBR, 2 CUBIC, 3 BBR v2, 4 BBR v3

    /** Keep a couple of ready-to-use connections (WebSocket only). Call [shutdown] when done. */
    public void enablePool(boolean on) {
        poolOn = on;
        Mux.Pool m = mux;
        if (on && m != null) m.warm();                 // first mux tunnel is ready before the first app connection
        if (on) {
            lastUse = System.currentTimeMillis();
            startKeeper();
            refill();
        } else {
            stopKeeper();
            closePool();
        }
    }

    // ---- AJK-MUX (XTCP / XUDP): app connections share a few warm, pinged tunnels instead of one tunnel each
    private volatile Mux.Pool mux;

    /** Turns mux on (sessions = parallel tunnels, 1..8). Only for AJK stream transports; VAYDNS has its own smux. */
    public void setMux(boolean on, int sessions) {
        Mux.Pool old = mux;
        if (!on || !muxable()) {
            mux = null;
            if (old != null) old.close();
            return;
        }
        if (old != null) { old.setMax(sessions); return; }
        final boolean slow = profile.isDnsLike();
        mux = new Mux.Pool(new Mux.Pool.Dialer() {
            public Mux.Session dial() throws IOException { return dialMux(slow); }
        }, sessions, slow ? 25000 : 8000);
    }

    /** Forgets path measurements of earlier networks / connections (dns / dns2 RTT and loss scale, shared UDP sockets). */
    public static void resetPathState() { DnsStream.resetPath(); }

    /** True while connections really go through mux (the server supports it). */
    public boolean muxActive() {
        Mux.Pool p = mux;
        return p != null && !p.unsupported;
    }

    private boolean muxable() {
        return !(profile.isVayDns() || profile.isSocks5() || profile.isV2ray() || profile.isUdp());
    }

    private Mux.Session dialMux(boolean slow) throws IOException {
        Stream s = openStream(false);
        byte[] c = AjkChannel.encodeCommand(AjkChannel.CMD_MUX, "0.0.0.0", 0, cc, AjkChannel.localIp());
        return Mux.Session.open(s, profile.secret, c, slow ? 20000 : 10000);
    }

    public void shutdown() {
        poolOn = false;
        Mux.Pool m = mux;
        mux = null;
        if (m != null) m.close();
        stopKeeper();
        closePool();
        if (link != null) link.close();
        if (profile.isVayDns() && vayOwner == this) VayDns.reset();
    }

    /** VDNS tunnels are shared by server: the clean-up of the last session must not close the one of the next. */
    private static volatile AjkClient vayOwner;

    /**
     * Throws away every idle connection and the cached server addresses. Called when the phone changes network:
     * sockets of the old network are dead but would not fail for minutes.
     */
    public void resetConnections() {
        Transport.dropAll();
        synchronized (pool) { gen++; filling = 0; pool.notifyAll(); }
        fails.set(0);
        wsRefused = false;
        Mux.Pool m = mux;
        if (m != null) m.killAll("network changed");    // streams on it fail now: apps reconnect at once
        closePool();
        if (profile.isVayDns()) VayDns.reset();         // the tunnel's UDP/TLS sockets belong to the old network
        if (profile.isDnsLike()) DnsStream.resetPath();  // DNS / DNS2 share UDP sockets: also bound to the old network
        Transport.forgetAll();
        if (link != null) link.moved();
        synchronized (pool) { noFillUntil = 0; }
        if (poolOn) { lastUse = System.currentTimeMillis(); refill(); }
        if (m != null && poolOn) m.warm();
    }

    /** Replaces pooled connections before they expire, so a new flow always finds a fresh one (while the VPN is in use). */
    private synchronized void startKeeper() {
        if (keeper != null) return;
        java.util.concurrent.ScheduledThreadPoolExecutor k = new java.util.concurrent.ScheduledThreadPoolExecutor(1,
                new java.util.concurrent.ThreadFactory() {
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "ajk-pool-keeper");
                        t.setDaemon(true);
                        return t;
                    }
                });
        k.scheduleWithFixedDelay(new Runnable() {
            public void run() {
                try {
                    if (!poolOn) return;
                    purgeExpired();
                    synchronized (pool) {
                        if (want > POOL_TARGET && System.currentTimeMillis() - missedAt > POOL_BUSY_MS) want = POOL_TARGET;
                    }
                    if (System.currentTimeMillis() - lastUse < (profile.isV2ray() ? POOL_ACTIVE_V2_MS : POOL_ACTIVE_MS)) refill();
                } catch (Throwable ignored) { }
            }
        }, 1, profile.isV2ray() ? 1 : 2, java.util.concurrent.TimeUnit.SECONDS);
        keeper = k;
    }

    private synchronized void stopKeeper() {
        if (keeper != null) { keeper.shutdownNow(); keeper = null; }
    }

    private void purgeExpired() {
        long now = System.currentTimeMillis();
        java.util.ArrayList<Stream> dead = new java.util.ArrayList<Stream>();
        synchronized (pool) {
            for (java.util.Iterator<Warm> it = pool.iterator(); it.hasNext(); ) {
                Warm w = it.next();
                if (now - w.at > ttl() || !alive(w.s)) { it.remove(); dead.add(w.s); }
            }
        }
        for (Stream s : dead) closeSoon(s);
    }

    private static boolean alive(Stream s) {
        return !(s instanceof XhttpStream) || ((XhttpStream) s).isAlive();
    }

    private boolean poolable() {
        if (muxActive()) return false;                 // mux keeps its own warm tunnels
        if (profile.isDnsLike() || profile.isVayDns() || profile.isSocks5() || link != null) return false;
        // V2Ray, gRPC and HTTPUpgrade too: without it every new connection (each picture, each game login) first paid
        // TCP + TLS + the transport's own handshake = 3-4 round trips.
        if (profile.isV2ray() || Profile.TYPE_GRPC.equals(profile.type) || Profile.TYPE_HTTPUPGRADE.equals(profile.type)) return true;
        // XHTTP is pooled too: without it every new flow paid two extra TCP+TLS handshakes plus the GET/POST round
        // trips before its first byte moved, which is what made XHTTP feel slow. Set POOL_XHTTP = false to go back.
        boolean ws = Profile.TYPE_WS.equals(profile.type) && !wsRefused;
        return ws || (POOL_XHTTP && (Profile.TYPE_XHTTP.equals(profile.type) || (Profile.TYPE_WS.equals(profile.type) && wsRefused)));
    }

    private Stream openWarm() throws IOException {
        if (profile.isV2ray()) return new V2Stream(V2Conn.dial(profile));
        if (Profile.TYPE_HTTPUPGRADE.equals(profile.type)) return HttpUpgradeStream.open(profile);
        if (Profile.TYPE_GRPC.equals(profile.type)) return GrpcStream.open(profile);
        if (Profile.TYPE_WS.equals(profile.type) && !wsRefused) return WsStream.open(profile);
        XhttpStream x = new XhttpStream(profile);
        if (!x.awaitReady(8000)) { x.close(); throw new IOException("xhttp warm-up timed out"); }
        return x;
    }

    /** Ready connections currently waiting in the pool (tests). */
    int warmCount() { synchronized (pool) { return pool.size(); } }

    private void closePool() {
        java.util.ArrayList<Warm> all;
        synchronized (pool) { all = new java.util.ArrayList<Warm>(pool); pool.clear(); pool.notifyAll(); }
        for (Warm w : all) closeSoon(w.s);
    }

    private Stream takeWarm() {
        long now = System.currentTimeMillis();
        lastUse = now;
        Stream got = null;
        synchronized (pool) {
            got = pollWarm();
            if (got == null && poolable()) {
                want = Math.min(POOL_BUSY, want + 2);
                missedAt = now;
                if (filling > waiting) got = awaitWarm();
            }
        }
        refill();
        return got;
    }

    /** Holds pool. */
    private Stream pollWarm() {
        while (!pool.isEmpty()) {
            Warm w = pool.pollFirst();
            if (System.currentTimeMillis() - w.at <= ttl() && alive(w.s)) return w.s;
            closeSoon(w.s);
        }
        return null;
    }

    /**
     * Holds pool. A connection that is already half open is ready before one that would only start now (a page with many pictures).
     * Each waiting one counts on one that is being opened; null = none is left for it: open one of its own.
     */
    private Stream awaitWarm() {
        long end = System.currentTimeMillis() + JOIN_MS;
        waiting++;
        try {
            while (true) {
                Stream s = pollWarm();
                if (s != null) return s;
                long left = end - System.currentTimeMillis();
                if (left <= 0 || filling < waiting || !poolOn) return null;
                pool.wait(left);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            waiting--;
        }
    }

    private void refill() {
        if (!poolOn || !poolable()) return;
        int n;
        final int g;
        synchronized (pool) {
            g = gen;
            if (System.currentTimeMillis() < noFillUntil) return;
            n = want + waiting - pool.size() - filling;
            if (n <= 0) return;
            filling += n;
        }
        for (int i = 0; i < n; i++) {
            try { WARM.execute(new Runnable() {
                public void run() {
                    Stream s = null;
                    try {
                        s = openWarm();
                    } catch (Throwable e) {                     // a refused upgrade too: openStream finds out what works
                        synchronized (pool) { if (g == gen) noFillUntil = System.currentTimeMillis() + 3000; }
                    }
                    boolean keep;
                    synchronized (pool) {
                        if (g == gen) filling--;
                        keep = s != null && poolOn && g == gen;
                        if (keep) pool.addLast(new Warm(s, System.currentTimeMillis()));
                        pool.notifyAll();
                    }
                    if (s != null && !keep) s.close();
                }
            }); } catch (Throwable e) {                          // no thread left
                synchronized (pool) { if (g == gen) filling--; pool.notifyAll(); }
            }
        }
    }

    /** Virtual DNS address of the tun when the DNS switch is off. */
    public static final String VDNS = "10.233.0.1";
    private volatile java.util.concurrent.Callable<java.util.List<java.net.InetAddress>> localDns;

    /** The phone network's own resolvers; used by V2RAY / SOCKS5 servers, which cannot answer [VDNS]. */
    public void setLocalDns(java.util.concurrent.Callable<java.util.List<java.net.InetAddress>> c) {
        localDns = c;
        if (profile.isVayDns()) {                                // the VPN's client, not one of a ping test
            vayOwner = this;
            VayDns.keep(profile);
        }
    }

    private boolean isLocalDns(String host, int port) {
        return port == 53 && VDNS.equals(host) && (profile.isSocks5() || profile.isV2ray());
    }

    private java.util.List<java.net.InetAddress> resolvers() throws IOException {
        java.util.concurrent.Callable<java.util.List<java.net.InetAddress>> c = localDns;
        try {
            java.util.List<java.net.InetAddress> l = c == null ? null : c.call();
            if (l != null && !l.isEmpty()) return l;
        } catch (Exception ignored) { }
        throw new IOException("no local DNS server");
    }

    @Override public Tunnel openTcp(String host, int port) throws IOException {
        try {
            Tunnel t = openTcpNow(host, port);
            fails.set(0);
            return t;
        } catch (IOException e) {
            fails.incrementAndGet();
            throw e;
        }
    }

    private Tunnel openTcpNow(String host, int port) throws IOException {
        if (isLocalDns(host, port)) {                       // direct: the app itself is excluded from the VPN
            java.net.Socket s = new java.net.Socket();
            try { s.connect(new java.net.InetSocketAddress(resolvers().get(0), 53), 4000); }
            catch (IOException e) { s.close(); throw e; }
            return new Tunnel(s);
        }
        if (profile.isSocks5()) return Socks5.openTcp(profile, host, port);
        if (profile.isV2ray()) return Tunnel.v2(openV2(false, host, port));
        if (link != null) return Tunnel.udp(link.openTcp(host, port));
        Mux.Pool m = mux;
        if (m != null && !m.unsupported) {
            try { return Tunnel.mux(m.open(false, host, port)); }
            catch (IOException e) { /* no mux session right now (or an old server): one tunnel for this connection */ }
        }
        AjkChannel ch = begin(AjkChannel.CMD_TCP, host, port);
        return new Tunnel(ch);
    }

    @Override public UdpTunnel openUdp(String host, int port) throws IOException {
        if (isLocalDns(host, port)) return new UdpTunnel(new java.net.DatagramSocket(), resolvers());
        if (profile.isSocks5()) return Socks5.openUdp(profile, host, port);
        if (profile.isV2ray()) return UdpTunnel.v2(openV2(true, host, port));
        if (link != null) return UdpTunnel.udp(link.openUdp(host, port));
        Mux.Pool m = mux;
        if (m != null && !m.unsupported) {
            try { return UdpTunnel.mux(m.open(true, host, port)); }
            catch (IOException e) { /* fall back to one tunnel */ }
        }
        AjkChannel ch = begin(AjkChannel.CMD_UDP, host, port);
        return new UdpTunnel(ch);
    }

    /** A V2Ray connection to host:port, on a ready one when there is one. */
    private V2Conn openV2(boolean udp, String host, int port) throws IOException {
        if (poolOn) {
            Stream w = takeWarm();
            if (w instanceof V2Stream) {
                V2Conn c = ((V2Stream) w).c;
                try {
                    c.begin(udp, host, port);
                    return c;
                } catch (IOException e) { /* went stale while idle: a fresh one */ }
            }
        }
        return V2Conn.open(profile, udp, host, port);
    }

    private AjkChannel begin(int cmd, String host, int port) throws IOException {
        byte[] c = AjkChannel.encodeCommand(cmd, host, port, cc, AjkChannel.localIp());
        if (poolOn) {
            Stream w = takeWarm();
            if (w != null) {
                try {
                    AjkChannel ch = AjkChannel.client(w, profile.secret);
                    ch.send(c, 0, c.length);
                    return ch;
                } catch (IOException e) {
                    w.close();                                  // went stale while idle: fall through to a fresh one
                }
            }
        }
        Stream s = openStream(cmd == AjkChannel.CMD_UDP);
        try {
            AjkChannel ch = AjkChannel.client(s, profile.secret);
            ch.send(c, 0, c.length);
            return ch;
        } catch (IOException e) {
            s.close();
            throw e;
        }
    }

    /** Actual transport name in use (may differ from profile type when WS fell back to XHTTP). */
    public String transportInUse() {
        if (profile.isDnsLike() || profile.isVayDns() || profile.isSocks5() || profile.isV2ray() || link != null) return profile.type;
        String t = Profile.TYPE_WS.equals(profile.type) && wsRefused ? Profile.TYPE_XHTTP : profile.type;
        return muxActive() ? t + "+mux" : t;
    }

    private Stream openStream(boolean udp) throws IOException {
        if (profile.isSocks5() || profile.isV2ray() || link != null) throw new IOException("This server type has no AJK stream");
        if (profile.isVayDns()) return new VayStream(VayDns.open(profile));
        if (profile.isDnsLike()) return new DnsStream(profile, udp);
        if (Profile.TYPE_HTTPUPGRADE.equals(profile.type)) return HttpUpgradeStream.open(profile);
        if (Profile.TYPE_GRPC.equals(profile.type)) return GrpcStream.open(profile);
        if (Profile.TYPE_XHTTP.equals(profile.type)) return new XhttpStream(profile);
        if (Profile.TYPE_WS.equals(profile.type) && !wsRefused) {
            try {
                return WsStream.open(profile);
            } catch (WsStream.UpgradeRefused e) {
                if (profile.hasProxy()) throw e;    // proxy mode is WS only: no XHTTP fallback
                XhttpStream x = new XhttpStream(profile);
                if (!x.awaitAccepted(6000)) { closeSoon(x); throw e; }
                wsRefused = true;      // this server speaks XHTTP on the same path
                return x;
            }
        }
        return new XhttpStream(profile);
    }

    /**
     * End-to-end check: connects, authenticates and asks the server to reach host:port.
     * Returns the elapsed milliseconds, throws IOException with a readable reason on failure.
     */
    public long probe(String host, int port, final int timeoutMs) throws IOException {
        long t0 = System.nanoTime();
        final Tunnel t = openTcp(host, port);
        final boolean[] done = {false};
        Thread dog = new Thread(new Runnable() {
            public void run() {
                try { Thread.sleep(timeoutMs); } catch (InterruptedException e) { return; }
                synchronized (done) { if (!done[0]) t.close(); }
            }
        }, "ajk-probe-watchdog");
        dog.setDaemon(true);
        dog.start();
        try {
            t.awaitConnected();
        } catch (java.io.EOFException e) {
            throw new IOException(profile.isSocks5() ? "SOCKS5 server closed the connection"
                : "Server closed the connection (wrong secret, path, or phone clock?)");
        } catch (IOException e) {
            throw new IOException("Server did not answer in time (" + e.getMessage() + ")");
        } finally {
            synchronized (done) { done[0] = true; }
            dog.interrupt();
            t.close();
        }
        return (System.nanoTime() - t0) / 1000000L;
    }

    /**
     * Latency as a speed test shows it ("ping"): the round trip phone -> server -> phone on an OPEN connection, best of a
     * few. Before, the shown value was the whole setup (TCP + TLS + WebSocket / XHTTP + AJK auth + the server's connect to
     * 1.1.1.1 = 4-6 round trips), so a 50 ms link showed 200-300 ms.
     *
     * The server is still checked end to end first (auth + it reaches the internet), so a dead server never shows a value.
     *  - servers with mux: one mux tunnel, a stream to 1.1.1.1:443 as the check, then 4 PING / PONG on the open tunnel;
     *  - older servers / VAYDNS / SOCKS5 / V2RAY: the normal end-to-end check, then the best of 3 TCP connects to the server
     *    (a TCP connect is exactly one round trip); VAYDNS: a second check on the already open tunnel; dns / dns2 on an
     *    old server: the check itself (no TCP port to time).
     */
    public long latency(final int timeoutMs) throws IOException {
        final long[] res = {-1};
        final IOException[] err = {null};
        final Mux.Session[] held = {null};
        Thread t = new Thread(new Runnable() {
            public void run() {
                try { res[0] = latencyNow(timeoutMs, held); }
                catch (IOException e) { err[0] = e; }
                catch (Throwable e) { err[0] = new IOException(String.valueOf(e.getMessage())); }
            }
        }, "ajk-latency");
        t.setDaemon(true);
        t.start();
        try { t.join(timeoutMs); } catch (InterruptedException e) { throw new IOException("interrupted"); }
        if (t.isAlive()) {
            synchronized (held) { if (held[0] != null) held[0].kill("latency test timed out"); }
            throw new IOException("Server did not answer in time");
        }
        if (err[0] != null) throw err[0];
        return res[0];
    }

    private long latencyNow(int timeoutMs, Mux.Session[] held) throws IOException {
        if (muxable()) {
            try {
                Mux.Session s = dialMux(profile.isDnsLike());
                synchronized (held) { held[0] = s; }
                try {
                    Mux.MStream m = s.openStream(false, "1.1.1.1", 443);
                    m.awaitStatus();                              // end to end: the server reaches the internet
                    m.close();
                    double best = Double.MAX_VALUE;
                    for (int i = 0; i < 4; i++) best = Math.min(best, s.rtt(timeoutMs));
                    return Math.max(1L, Math.round(best));
                } finally {
                    s.kill("latency test done");
                }
            } catch (Mux.Unsupported e) {
                // older server: measured the old way below
            }
        }
        if (link != null) {
            try {
                long all = probe("1.1.1.1", 443, timeoutMs), rtt = link.rtt();
                return Math.max(1L, rtt > 0 ? Math.min(rtt, all) : all);
            } finally {
                if (!poolOn) link.hangUp();                         // a ping test's own client: no session stays open
            }
        }
        long full = probe("1.1.1.1", 443, timeoutMs);
        if (!(profile.isDns() || profile.isDns2() || profile.isVayDns())) {
            try {
                long best = Long.MAX_VALUE;
                for (int i = 0; i < 3; i++) best = Math.min(best, tcpPing());
                return Math.max(1L, Math.min(best, full));
            } catch (IOException ignored) { }
        }
        if (profile.isVayDns()) {
            try { return Math.max(1L, Math.min(full, probe("1.1.1.1", 443, timeoutMs))); } catch (IOException ignored) { }
        }
        return Math.max(1L, full);
    }

    /**
     * Reachability only: time to open a plain TCP connection to the server (or its SOCKS5 proxy). Used when another VPN (V2Box ...) carries
     * this app's traffic and the full end-to-end probe does not get through it. UDP based types (DNS / DNS2 / VAYDNS) have no TCP port: they throw.
     */
    public long tcpPing() throws IOException {
        if (profile.isDns() || profile.isDns2() || profile.isVayDns() || profile.isUdp())
            throw new IOException("no TCP port to test");
        long t0 = System.nanoTime();
        java.net.Socket s = profile.isSocks5() ? Transport.tcpToHost(profile.proxyHost(), profile.proxyPort())
                                               : Transport.tcpToHost(profile.address, profile.port);
        long ms = (System.nanoTime() - t0) / 1000000L;
        try { s.close(); } catch (IOException ignored) { }
        return ms;
    }
}
