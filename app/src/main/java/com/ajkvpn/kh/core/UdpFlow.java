package com.ajkvpn.kh.core;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.Executor;

/**
 * One UDP flow of an app (app port -> one destination) through the server, for {@link TunPlane}. Made for games and calls:
 * <ul>
 * <li>{@link #offer} never waits. Opening a tunnel or a slow one holds up nobody else's packets.</li>
 * <li>After a stall of the link (mobile loss, Wi-Fi roam) packets that already waited {@link #STALE_MS} are dropped: a game
 *     needs its newest state, and a burst of old packets is exactly the "ping 60 -> 800 -> 60" and rubber banding.</li>
 * <li>What is waiting leaves in one write; a lone packet leaves at once.</li>
 * </ul>
 */
final class UdpFlow {
    interface Owner {
        void received(UdpFlow f, byte[] d) throws IOException;
        void sent(int bytes);
        void closed(UdpFlow f);
        /** Open: the connection its packets travel on. */
        default void opened(UdpTunnel t) { }
    }

    static final long STALE_MS = 400;
    private static final int MAX_BYTES = 192 * 1024, MAX_PACKETS = 512;
    private static final int BATCH = 14 * 1024;               // one TLS record / WebSocket frame
    private static final int OPEN_TRIES = 3;

    private static final class Item {
        final byte[] d;
        final long at;
        Item(byte[] d, long at) { this.d = d; this.at = at; }
    }

    private final Upstream up;
    private final Executor pool;
    private final Owner owner;
    private final String host;
    private final int port;
    private final ArrayDeque<Item> q = new ArrayDeque<Item>();
    private int bytes;
    private UdpTunnel tunnel;                                  // guarded by this, like everything above
    private boolean closed;
    private long openedAt;
    volatile long lastUse = now();
    volatile long dropped;

    UdpFlow(Upstream up, Executor pool, String host, int port, Owner owner) {
        this.up = up; this.pool = pool; this.host = host; this.port = port; this.owner = owner;
    }

    static long now() { return System.nanoTime() / 1000000L; }

    void start() { pool.execute(this::run); }

    /** A datagram from the app. Never blocks. */
    synchronized void offer(byte[] d) {
        if (closed || d.length == 0 || d.length > AjkChannel.MAX_PAYLOAD) return;
        lastUse = now();
        q.addLast(new Item(d, lastUse));
        bytes += d.length;
        while (q.size() > 1 && (bytes > MAX_BYTES || q.size() > MAX_PACKETS)) drop();
        notifyAll();
    }

    private void drop() {
        bytes -= q.pollFirst().d.length;
        dropped++;
    }

    /** Waits for packets; null = closed. */
    private synchronized ArrayList<byte[]> next() throws InterruptedException {
        while (!closed && q.isEmpty()) wait();
        if (closed) return null;
        long now = now();
        // the time the tunnel needed to open does not count: the first packets are the login / handshake
        while (q.size() > 1 && now - Math.max(q.peekFirst().at, openedAt) > STALE_MS) drop();
        ArrayList<byte[]> l = new ArrayList<byte[]>();
        int n = 0;
        while (!q.isEmpty() && (l.isEmpty() || n + q.peekFirst().d.length <= BATCH)) {
            byte[] d = q.pollFirst().d;
            bytes -= d.length;
            n += d.length;
            l.add(d);
        }
        return l;
    }

    private void run() {
        try {
            UdpTunnel t = open();
            if (t == null) return;
            pool.execute(() -> receive(t));
            ArrayList<byte[]> l;
            while ((l = next()) != null) {
                int n = 0;
                for (byte[] d : l) n += d.length;
                if (l.size() == 1) t.send(l.get(0), 0, n);
                else t.sendMany(l);
                owner.sent(n);
            }
        } catch (Exception ignored) {
        } finally {
            close();
        }
    }

    private UdpTunnel open() throws InterruptedException {
        for (int i = 0; ; i++) {
            try {
                UdpTunnel t = up.openUdp(host, port);
                t.lowLatency();
                synchronized (this) {
                    if (!closed) {
                        tunnel = t;
                        openedAt = now();
                        owner.opened(t);
                        return t;
                    }
                }
                t.close();
                return null;
            } catch (IOException e) {
                synchronized (this) {
                    if (closed || i + 1 >= OPEN_TRIES) return null;
                    wait(300L * (i + 1));                      // a moment, so a dead server is not hammered
                }
            }
        }
    }

    private void receive(UdpTunnel t) {
        try {
            byte[] d;
            while ((d = t.recv()) != null) {
                lastUse = now();
                owner.received(this, d);
            }
        } catch (Exception ignored) {
        } finally {
            close();                                           // the app's next packet opens a new flow
        }
    }

    void close() {
        UdpTunnel t;
        synchronized (this) {
            if (closed) return;
            closed = true;
            t = tunnel;
            q.clear();
            notifyAll();
        }
        owner.closed(this);
        if (t != null) t.close();
    }
}
