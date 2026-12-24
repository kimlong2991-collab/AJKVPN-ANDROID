package com.ajkvpn.kh.core;

import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Carries the app's UDP (games such as Roblox, voice / video calls) through the server: one UDP association per
 * (app port, destination). DNS (port 53) stays in {@link DnsProxy}; QUIC (443) is still refused by {@link NetStack}.
 */
final class UdpRelay {
    private static final int MAX_ASSOC = 128;         // the least recently used one is closed beyond this
    private static final int QUEUE = 1024;            // datagrams waiting for a slow tunnel (QUIC bursts); more are dropped (it is UDP)
    private static final long IDLE_MS = 60000;
    private static final long RETRY_MS = 2000;        // after a failed open: do not reconnect for every datagram

    private final NetStack stack;
    private final Map<NetStack.Key, Assoc> map = new ConcurrentHashMap<NetStack.Key, Assoc>();

    UdpRelay(NetStack stack) { this.stack = stack; }

    private final class Assoc {
        final NetStack.Key key;
        final int src, sport, dst, dport;
        final ArrayBlockingQueue<byte[]> out = new ArrayBlockingQueue<byte[]>(QUEUE);
        volatile long lastUse = System.currentTimeMillis();
        volatile long failedAt = 0;
        volatile boolean closed;
        private UdpTunnel tunnel;                     // guarded by this

        Assoc(NetStack.Key key, int src, int sport, int dst, int dport) {
            this.key = key; this.src = src; this.sport = sport; this.dst = dst; this.dport = dport;
        }

        /** Opens the tunnel, then sends whatever the app queues. */
        void run() {
            try {
                final UdpTunnel t = stack.upstream.openUdp(Pkt.ip(dst), dport);
                t.lowLatency();
                synchronized (this) {
                    if (closed) { t.close(); return; }
                    tunnel = t;
                }
                stack.execute(new Runnable() { public void run() { receive(t); } });
                while (!closed) {
                    byte[] d = out.poll(1, TimeUnit.SECONDS);
                    if (d == null) continue;
                    t.send(d, 0, d.length);
                    stack.addUp(d.length);
                }
            } catch (Exception e) {
                if (tunnel == null) {                 // never opened: keep the entry for a moment so we do not hammer
                    failedAt = System.currentTimeMillis();
                    out.clear();
                } else close();
            }
        }

        private void receive(UdpTunnel t) {
            try {
                byte[] d;
                while (!closed && (d = t.recv()) != null) {
                    if (d.length > 65507) continue;
                    lastUse = System.currentTimeMillis();
                    stack.addDown(d.length);
                    stack.sendUdp(dst, dport, src, sport, d);
                }
            } catch (Exception ignored) {
            } finally {
                close();                              // the next datagram from the app opens a fresh one
            }
        }

        void close() {
            UdpTunnel t;
            synchronized (this) {
                closed = true;
                t = tunnel;
            }
            map.remove(key, this);
            if (t != null) t.close();
        }
    }

    /** One datagram from the app. Called on the TUN reader thread: never blocks. */
    void send(int src, int sport, int dst, int dport, byte[] data) {
        NetStack.Key k = new NetStack.Key(src, sport, dst, dport);
        Assoc a = map.get(k);
        if (a == null) {
            if (map.size() >= MAX_ASSOC) evictOldest();
            final Assoc n = new Assoc(k, src, sport, dst, dport);
            map.put(k, n);
            n.out.offer(data);
            stack.execute(new Runnable() { public void run() { n.run(); } });
            return;
        }
        a.lastUse = System.currentTimeMillis();
        if (a.failedAt == 0) a.out.offer(data);
    }

    private void evictOldest() {
        Assoc victim = null;
        for (Assoc a : map.values()) if (victim == null || a.lastUse < victim.lastUse) victim = a;
        if (victim != null) victim.close();
    }

    void tick(long now) {
        for (Assoc a : map.values()) {
            if (now - a.lastUse > IDLE_MS || (a.failedAt != 0 && now - a.failedAt > RETRY_MS)) a.close();
        }
    }

    void closeAll() {
        for (Assoc a : map.values()) a.close();
    }
}
