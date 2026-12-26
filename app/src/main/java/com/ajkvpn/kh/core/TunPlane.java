package com.ajkvpn.kh.core;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The phone's traffic on our own TUN engine ({@link AjakTun}, libajaktun.so): every TCP connection and UDP flow of the apps is carried
 * by the client ({@link Upstream}), so every server type (AJK WS / XHTTP / DNS / VDNS, V2Ray, SOCKS5 ...) works.
 *
 * It took the place of hev-socks5-tunnel + a SOCKS5 server on 127.0.0.1. There each connection cost two more trips through the phone's
 * loopback, and each UDP socket of an app (also each single DNS lookup) a TCP connection, a UDP socket and two threads of its own.
 *
 * UDP: every flow is a {@link UdpFlow} (never waits for another one). DNS (UDP 53) goes through the shared {@link DnsProxy}: cache + one
 * open tunnel per resolver.
 */
public final class TunPlane implements DataPlane, DnsProxy.Host {
    /** Relay threads run above normal (Android: nice -5) so a busy UI or download does not delay small packets (ping, games). */
    private static final int RELAY_PRIORITY = 8;
    /** An app that has hung up while the server's side stays silent. */
    static final long LINGER_MS = 30000;
    /** All open game / call flows; the longest unused one goes when there are too many (peer to peer apps open hundreds). */
    private static final int MAX_UDP_FLOWS = 128;

    private final Upstream up;
    private final int engine;
    private volatile boolean running = true;
    private final AtomicLong upBytes = new AtomicLong(), downBytes = new AtomicLong();
    private final AtomicLong dnsUp = new AtomicLong(), dnsDown = new AtomicLong();
    /** Open tunnels, closed by stop() / networkChanged(). */
    private final Set<Tunnel> tunnels = ConcurrentHashMap.newKeySet();
    private final Map<NetStack.Key, Udp> udp = new ConcurrentHashMap<>();
    private final DnsProxy dns;
    private final GameGuard guard = new GameGuard();

    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "ajk-tun-io");
        t.setDaemon(true);
        t.setPriority(RELAY_PRIORITY);
        return t;
    });
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ajk-tun-timer");
        t.setDaemon(true);
        return t;
    });

    /** Starts on the VPN interface [tunFd] with the address [tunIp]; the caller keeps and closes its own descriptor. */
    public TunPlane(Upstream up, int tunFd, String tunIp, int mtu, boolean quic, boolean dnsCache) throws IOException {
        this.up = up;
        this.dns = new DnsProxy(this);
        this.dns.noHttpsRecords = !quic;                         // QUIC is refused by the engine: browsers use TCP at once
        this.dns.cacheOn = dnsCache;
        this.engine = AjakTun.start(tunFd, mtu, quic, Pkt.i32(AjkChannel.parseIPv4(tunIp), 0));
        thread(this::acceptLoop, "ajk-tun-accept", RELAY_PRIORITY);
        thread(this::udpLoop, "ajk-tun-udp", Thread.MAX_PRIORITY);
    }

    private static void thread(Runnable r, String name, int priority) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.setPriority(priority);
        t.start();
    }

    /** Opens the DNS tunnel to these resolvers now, so the first lookup does not wait for it. */
    public void warmDns(List<String> resolvers) {
        for (String r : resolvers) {
            byte[] b = AjkChannel.parseIPv4(r);
            if (b != null) dns.warm(Pkt.i32(b, 0));
        }
        dnsTimer();
    }

    @Override public long flowUp() { return upBytes.get() - dnsUp.get(); }
    @Override public long flowDown() { return downBytes.get() - dnsDown.get(); }
    @Override public boolean trouble() { return dns.failedInARow() >= 2; }
    @Override public long bytesUp() { return upBytes.get(); }
    @Override public long bytesDown() { return downBytes.get(); }

    /** Network switched: every running flow rides on the old path - reset them, the apps connect again at once. */
    @Override public void networkChanged(boolean hard) {
        if (!running) return;
        if (up.survivesNetworkChange()) return;                  // UDP servers: games, calls and downloads simply go on
        AjakTun.nativeResetAll(engine);
        closeAll();
        guard.reset();
        dns.resetAll();
        dnsTimer();
    }

    @Override public void stop() {
        synchronized (this) {
            if (!running) return;
            running = false;
        }
        AjakTun.nativeStop(engine);                              // the interface is free when this returns
        closeAll();
        timer.shutdownNow();
        pool.execute(dns::shutdown);
        pool.shutdown();                                         // what is already queued (the closes) still runs
    }

    /**
     * All at once: closing a tunnel can wait (an XHTTP one flushes for up to 3 s, a socket of a dead network blocks), and one
     * after the other kept the phone without internet for many seconds after every Wi-Fi <-> mobile switch.
     */
    private void closeAll() {
        for (Tunnel t : tunnels.toArray(new Tunnel[0])) run(t::close);
        for (Udp u : udp.values().toArray(new Udp[0])) run(u.flow::close);
    }

    /** False = stopped, or the phone has no thread left (an Error that must not end the accept loop: "connected", no internet). */
    private boolean run(Runnable task) {
        try {
            pool.execute(() -> {
                try { task.run(); } catch (Throwable ignored) { }                   // one connection must not end the app
            });
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ TCP

    private void acceptLoop() {
        int id;
        while ((id = AjakTun.nativeAccept(engine)) > 0) {
            final int flow = id;
            if (!run(() -> serve(flow))) AjakTun.nativeClose(engine, flow, true);
        }
    }

    private void serve(int flow) {
        boolean clean = false;
        Tunnel t = null;
        GameGuard.Bulk load = null;
        try {
            long to = AjakTun.nativeTarget(engine, flow);
            if (to < 0) return;
            t = up.openTcp(Pkt.ip((int) (to >> 16)), (int) to & 0xffff);
            tunnels.add(t);
            if (!running) return;
            final Tunnel tn = t;
            final GameGuard.Bulk ld = load = guard.open(t);
            final long[] seen = {UdpFlow.now()};
            final CountDownLatch sent = new CountDownLatch(1);
            if (!run(() -> {
                try { upload(flow, tn, seen, ld); } finally { sent.countDown(); }
            })) return;
            byte[] d;
            while ((d = t.read()) != null) {
                seen[0] = UdpFlow.now();
                ld.down += d.length;
                if (!AjakTun.nativeWrite(engine, flow, d, 0, d.length)) return;
                downBytes.addAndGet(d.length);
            }
            clean = true;
            AjakTun.nativeFinish(engine, flow);
            sent.await(15, TimeUnit.SECONDS);
        } catch (IOException | InterruptedException ignored) {
            // no server, or either side broke off: the app gets a reset
        } finally {
            AjakTun.nativeClose(engine, flow, !clean);
            guard.close(load);
            if (t != null) {
                tunnels.remove(t);
                t.close();
            }
        }
    }

    private void upload(int flow, Tunnel t, long[] seen, GameGuard.Bulk load) {
        byte[] b = new byte[16300];                              // + AEAD and WS overhead still fits one 16 KB TLS record
        try {
            int n;
            while ((n = AjakTun.nativeRead(engine, flow, b, b.length)) > 0) {
                t.write(b, 0, n);
                load.up += n;
                upBytes.addAndGet(n);
            }
            if (n < 0) {                                         // the app has broken off
                t.close();
                return;
            }
            t.shutdownOutput();
            linger(t, seen);
        } catch (IOException e) {
            t.close();
        }
    }

    /**
     * The app has hung up. V2RAY has no way to tell the server, and a dead path never answers: such a connection stayed with two
     * threads and its sockets for good, hundreds after a day of use, until the phone had none left for new ones.
     */
    private void linger(Tunnel t, long[] seen) {
        try {
            timer.schedule(() -> {
                if (!tunnels.contains(t)) return;
                if (UdpFlow.now() - seen[0] < LINGER_MS) linger(t, seen);
                else run(t::close);
            }, LINGER_MS / 3, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) { }
    }

    // ------------------------------------------------------------------ UDP

    /** One UDP flow: an app's port -> one destination. */
    private final class Udp implements UdpFlow.Owner {
        final NetStack.Key key;
        final int src, sport, dst, dport;
        final UdpFlow flow;
        final GameGuard.Game game = guard.game();

        Udp(NetStack.Key key, int src, int sport, int dst, int dport) {
            this.key = key;
            this.src = src; this.sport = sport; this.dst = dst; this.dport = dport;
            this.flow = new UdpFlow(up, TunPlane.this::execute, Pkt.ip(dst), dport, this);
        }

        @Override public void received(UdpFlow f, byte[] d) {
            AjakTun.nativeUdpWrite(engine, dst, dport, src, sport, d, d.length);
            downBytes.addAndGet(d.length);
        }

        @Override public void sent(int n) { upBytes.addAndGet(n); }

        @Override public void opened(UdpTunnel t) { game.tunnel = t; }

        @Override public void closed(UdpFlow f) {
            udp.remove(key, this);
            guard.close(game);
        }
    }

    /** Takes what the apps send. Nothing in here waits for the network. */
    private void udpLoop() {
        byte[] b = new byte[AjakTun.UDP_BUFFER];
        int n;
        while ((n = AjakTun.nativeUdpRead(engine, b, b.length)) > 0) {
            for (int at = 0; at < n; ) {
                int len = Pkt.u16(b, at), src = Pkt.i32(b, at + 2), dst = Pkt.i32(b, at + 6);
                int sport = Pkt.u16(b, at + 10), dport = Pkt.u16(b, at + 12);
                at += AjakTun.UDP_HEAD;
                byte[] d = java.util.Arrays.copyOfRange(b, at, at + len);
                at += len;
                try {
                    datagram(src, sport, dst, dport, d);
                } catch (Throwable ignored) { }                  // no thread left ...: this datagram is lost, not the engine
            }
        }
    }

    private void datagram(int src, int sport, int dst, int dport, byte[] d) {
        if (dport == 53) {
            if (d.length < 12) return;
            dnsUp.addAndGet(d.length);
            upBytes.addAndGet(d.length);
            dns.query(src, sport, dst, d);
            dnsTimer();
            return;
        }
        NetStack.Key k = new NetStack.Key(src, sport, dst, dport);
        Udp u = udp.get(k);
        if (u == null) {
            if (udp.size() >= MAX_UDP_FLOWS) evictOldest();
            u = new Udp(k, src, sport, dst, dport);
            udp.put(k, u);
            u.flow.start();
            guardTimer();
        }
        u.game.packets++;
        u.game.bytes += d.length;
        u.flow.offer(d);
    }

    private void evictOldest() {
        Udp old = null;
        for (Udp u : udp.values()) if (old == null || u.flow.lastUse < old.flow.lastUse) old = u;
        if (old == null) return;
        udp.remove(old.key, old);
        run(old.flow::close);
    }

    // ------------------------------------------------------------------ DnsProxy.Host

    @Override public Upstream upstream() { return up; }

    @Override public void execute(Runnable task) { run(task); }

    @Override public void addDown(long n) { dnsDown.addAndGet(n); downBytes.addAndGet(n); }

    @Override public void sendUdp(int fromIp, int fromPort, int toIp, int toPort, byte[] d) {
        AjakTun.nativeUdpWrite(engine, fromIp, fromPort, toIp, toPort, d, d.length);
    }

    /** Runs only while there is a UDP flow (a game, a call). */
    private final java.util.concurrent.atomic.AtomicBoolean guarding = new java.util.concurrent.atomic.AtomicBoolean();

    private void guardTimer() {
        if (guarding.compareAndSet(false, true)) guardTick(500);
    }

    private void guardTick(long ms) {
        try {
            timer.schedule(() -> {
                long next = 500;
                try { next = guard.tick(UdpFlow.now()); } catch (Throwable ignored) { }
                if (guard.idle()) {
                    guarding.set(false);
                    if (guard.idle() || !guarding.compareAndSet(false, true)) return;   // a flow that came just now
                }
                guardTick(next);
            }, ms, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) { }          // stopped
    }

    /** Retries / keepalive of the DNS tunnels: every 250 ms while lookups come, slower after, off when the phone is quiet. */
    private boolean dnsTicking;                                  // guarded by timer

    private void dnsTimer() {
        synchronized (timer) {
            if (dnsTicking || !running) return;
            dnsTicking = true;
        }
        nextTick(250);
    }

    private void nextTick(long ms) {
        try {
            timer.schedule(() -> {
                try { dns.tick(System.currentTimeMillis()); } catch (Throwable ignored) { }
                long quiet = System.currentTimeMillis() - dns.lastQueryAt();
                synchronized (timer) {
                    if (quiet > 100_000) { dnsTicking = false; return; }
                }
                nextTick(quiet < 12_000 ? 250 : 2000);
            }, ms, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) { }          // stopped
    }
}
