package com.ajkvpn.kh.core;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.ArrayDeque;

/**
 * The UDP side of the DNS server types (DNS, DNS2, VDNS): queries leave from several ports in turn, and the ports are changed all the
 * time, like the queries of a normal DNS client do.
 *
 * All traffic used to go through ONE port for as long as the VPN was on. Many mobile networks slow such a long, busy UDP connection
 * down to almost nothing after some megabytes or minutes. It then stayed slow whatever the app did, until airplane mode gave it new
 * ports. An answer always comes back to the port its query left from, and the server knows its client by the number inside the packets,
 * not by the port, so a change is not noticed by the connections of the apps.
 */
final class UdpPorts {
    interface Receiver { void received(byte[] d, int n); }

    private static final int PORTS = 4;
    private static final long MAX_AGE_MS = 30_000, MAX_BYTES = 8L << 20, MIN_BYTES = 2L << 20, LINGER_MS = 4000;
    /** Answers are missing: not more often than this (it may simply be a weak signal), longer each time it did not help. */
    private static final long AGAIN_MIN_MS = 2000, AGAIN_MAX_MS = 30_000;

    private final InetSocketAddress to;
    private final Receiver in;
    private final String name;
    private final Port[] ports = new Port[PORTS];               // guarded by this, like all below
    private final ArrayDeque<Port> leaving = new ArrayDeque<Port>();
    private int turn;
    private boolean closed;
    private long renewedAt, again = AGAIN_MIN_MS;
    /** Seconds without trouble since the last change. */
    private int good;
    /** What one port may carry; learned when a network slows ports down earlier. */
    private long most = MAX_BYTES;
    private long windowAt;
    private int sent, sentBefore;
    private volatile int answered;
    private int answeredAt;
    private volatile long heardAt = now();
    private int sinceHeard;

    private final class Port {
        final DatagramSocket s;
        final long until;
        volatile long bytes;
        long closeAt;

        Port(long life) throws IOException {
            s = new DatagramSocket();
            until = now() + life;
            try { s.setReceiveBufferSize(8 << 20); } catch (Exception ignored) { }
            try { s.setSendBufferSize(4 << 20); } catch (Exception ignored) { }
            Thread t = new Thread(new Runnable() { public void run() { loop(); } }, name);
            t.setDaemon(true);
            try {
                t.start();
            } catch (Error e) {                                  // no thread left
                s.close();
                throw new IOException("no thread for a DNS port");
            }
        }

        private void loop() {
            byte[] buf = new byte[8192];
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            int errors = 0;
            while (!s.isClosed()) {
                try {
                    p.setLength(buf.length);
                    s.receive(p);
                    errors = 0;
                    bytes += p.getLength();
                    answered++;                                  // several threads: a rough count is enough
                    heardAt = now();
                    in.received(buf, p.getLength());
                } catch (IOException e) {
                    if (s.isClosed()) return;
                    if (++errors > 3) { broken(this); return; }   // its network is gone: the next query opens another
                    try { Thread.sleep(50); } catch (InterruptedException x) { return; }
                } catch (RuntimeException ignored) {
                    // junk from somewhere: keep listening
                }
            }
        }
    }

    UdpPorts(InetSocketAddress to, String name, Receiver in) throws IOException {
        this.to = to;
        this.name = name;
        this.in = in;
        ports[0] = new Port(MAX_AGE_MS);                         // no socket at all: say so now
    }

    private static long now() { return System.nanoTime() / 1000000L; }

    void send(byte[] d, int n) throws IOException {
        Port p;
        synchronized (this) {
            if (closed) throw new IOException("DNS port closed");
            long t = now();
            watch(t);
            while (!leaving.isEmpty() && leaving.peekFirst().closeAt <= t) leaving.pollFirst().s.close();
            int i = turn;
            turn = (turn + 1) % PORTS;
            p = ports[i];
            if (p == null || t >= p.until || p.bytes > most) {
                try {
                    Port q = new Port(MAX_AGE_MS + i * (MAX_AGE_MS / PORTS));   // not all in the same moment
                    leave(p, t);
                    ports[i] = p = q;
                } catch (IOException e) {
                    for (int k = 0; p == null && k < PORTS; k++) p = ports[k];
                    if (p == null) throw e;
                }
            }
            sent++;
            sinceHeard++;
        }
        p.bytes += n;
        try {
            p.s.send(new DatagramPacket(d, n, to));
        } catch (IOException e) {
            broken(p);
            throw e;
        }
    }

    /** Holds this. Queries without answers: once a second. */
    private void watch(long t) {
        if (t - windowAt < 1000) return;
        int got = answered - answeredAt;
        answeredAt = answered;
        // an answer may be held for ~0.6 s: compare with what was sent a second earlier as well
        boolean few = Math.min(sent, sentBefore) >= 30 && got < Math.min(sent, sentBefore) * 0.6;
        boolean silent = sinceHeard >= 4 && t - heardAt > 2500;
        sentBefore = t - windowAt < 2000 ? sent : 0;
        sent = 0;
        windowAt = t;
        if (t - heardAt < 1000) sinceHeard = 0;
        if (few || silent) lossy(t);
        else good++;
    }

    /** Many packets are lost: from other ports it may work. */
    synchronized void lossy() { lossy(now()); }

    private void lossy(long t) {
        if (closed || t - renewedAt < again) return;
        if (good >= 3) {                                         // the last change helped, for a while
            again = AGAIN_MIN_MS;
            long b = 0;
            for (Port p : ports) if (p != null) b = Math.max(b, p.bytes);
            if (b > MIN_BYTES) most = Math.max(MIN_BYTES, Math.min(most, b * 7 / 10));
        } else {
            again = Math.min(AGAIN_MAX_MS, again * 2);
            most = MAX_BYTES;
        }
        renewAll(t);
    }

    /** Another network, or a new VPN connection. */
    synchronized void renew() {
        again = AGAIN_MIN_MS;
        most = MAX_BYTES;
        if (!closed) renewAll(now());
    }

    private void renewAll(long t) {
        renewedAt = t;
        good = 0;
        for (int i = 0; i < PORTS; i++) { leave(ports[i], t); ports[i] = null; }
        sentBefore = 0;
        sinceHeard = 0;
        heardAt = t;
    }

    /** Answers under way still arrive for a moment. */
    private void leave(Port p, long t) {
        if (p == null) return;
        p.closeAt = t + LINGER_MS;
        leaving.addLast(p);
        while (leaving.size() > 24) leaving.pollFirst().s.close();
    }

    private synchronized void broken(Port p) {
        for (int i = 0; i < PORTS; i++) if (ports[i] == p) ports[i] = null;
        p.s.close();
    }

    synchronized void close() {
        closed = true;
        for (int i = 0; i < PORTS; i++) { if (ports[i] != null) ports[i].s.close(); ports[i] = null; }
        for (Port p : leaving) p.s.close();
        leaving.clear();
    }
}
