package com.ajkvpn.kh.core;

import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps the ping of a game or call low while something downloads or uploads on the same phone.
 *
 * On 4G / 5G (and most Wi-Fi) what is sent too fast waits in ONE long queue at the antenna / in the modem, and the game's packets wait
 * behind it: ping 60 -> 300 ms and more. No VPN engine can overtake there; the only cure is not to fill the queue. While a game runs, the
 * windows of the other connections are kept at what the link really needs. The delay itself comes from the game's own connection to the
 * server (the kernel measures its round trip all the time), so it costs no extra traffic.
 *
 * No game, no limit: then everything runs at full speed.
 */
final class GameGuard {
    /** A game / call sends small packets steadily. */
    private static final int GAME_PER_SEC = 8, GAME_SIZE = 600;
    private static final long GAME_OVER_MS = 4000;
    static final long TICK_MS = 100;
    private static final int START = 160 * 1024, FLOOR = 24 * 1024;
    private static final double MAX_WINDOW = 4 * 1024 * 1024;
    private static final int SO_SNDBUF = 7, SO_RCVBUF = 8, TCP_WINDOW_CLAMP = 10, TCP_NOTSENT_LOWAT = 25;
    /**
     * A smaller receive buffer makes the window smaller on every kernel, but ends the automatic sizing of that connection, and phones
     * with a small rmem_max could never make it large again. Those get TCP_WINDOW_CLAMP if it works on a running connection.
     */
    private static boolean clamp() {
        String t = System.getProperty("ajk.clamp");              // tests
        return t != null ? t.equals("1") : !Transport.bigReceive() && kernelAtLeast(System.getProperty("os.version"), 5, 15);
    }
    private final boolean clamp = clamp();

    static boolean kernelAtLeast(String v, int major, int minor) {
        try {
            String[] p = v.split("[^0-9]+", 3);
            int a = Integer.parseInt(p[0]), b = Integer.parseInt(p[1]);
            return a > major || a == major && b >= minor;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** One TCP connection of an app. */
    static final class Bulk {
        private final Tunnel t;
        /** Written by one thread each. */
        volatile long up, down;
        private long lastUp, lastDown;
        private double upRate, downRate;                         // bytes per second
        private int upSet, downSet;                              // what the socket has now, 0 = never touched

        Bulk(Tunnel t) { this.t = t; }
    }

    /** One UDP flow of an app. */
    static final class Game {
        volatile UdpTunnel tunnel;
        volatile int packets;
        volatile long bytes;
        private int lastPackets;
        private long lastBytes, lastLook;
        private int rttPackets;
        private double rttWas;
        private volatile long playedAt = Long.MIN_VALUE / 2;
    }

    private final Set<Bulk> bulks = ConcurrentHashMap.newKeySet();
    private final Set<Game> games = ConcurrentHashMap.newKeySet();
    private volatile boolean on;
    /** All connections together may have this much under way. */
    private double downWin, upWin;
    private double base;                                         // round trip with an empty queue, ms
    private final double[] lows = new double[12];                // the lowest of each 5 s
    private long slotAt, turnAt, floorSince;
    /** Nothing has waited in the queue yet: grow fast. */
    private boolean fresh = true;
    /** The kernel's lowest round trip is from another place / signal: not used any more. */
    private boolean oldLow;
    private double kernelLow;
    private long ratesAt;

    Bulk open(Tunnel t) {
        Bulk b = new Bulk(t);
        // not megabytes that wait in the phone: the app sees how far its upload really is, and the window below can work at once
        opt(t.socket(true), 6, TCP_NOTSENT_LOWAT, 128 * 1024);
        if (on) {
            int n = bulks.size() + 1;
            synchronized (this) {
                setDown(b, Math.max(FLOOR, downWin / n));
                setUp(b, Math.max(FLOOR, upWin / n));
            }
        }
        bulks.add(b);
        return b;
    }

    void close(Bulk b) { if (b != null) bulks.remove(b); }

    Game game() {
        Game g = new Game();
        games.add(g);
        return g;
    }

    void close(Game g) { games.remove(g); }

    /** Nothing to watch: no need to look before the next UDP flow. */
    boolean idle() { return games.isEmpty() && !on; }

    /** Another network: other delay, other speed. */
    synchronized void reset() {
        base = 0;
        java.util.Arrays.fill(lows, 0);
        downWin = upWin = START;
        floorSince = 0;
        fresh = true;
        oldLow = false;
    }

    /** Every {@link #TICK_MS} while a game runs, twice a second while there is any UDP flow. Returns when to come again. */
    synchronized long tick(long now) {
        rates(now);
        boolean play = false;
        double rtt = 0, lowest = 1e9;
        for (Game g : games) {
            if (now - g.lastLook >= 500) {
                int p = g.packets - g.lastPackets;
                long b = g.bytes - g.lastBytes, ms = now - g.lastLook;
                if (g.lastLook != 0 && p * 1000L >= GAME_PER_SEC * ms && b <= (long) p * GAME_SIZE) g.playedAt = now;
                g.lastPackets = g.packets;
                g.lastBytes = g.bytes;
                g.lastLook = now;
            }
            if (now - g.playedAt > GAME_OVER_MS) continue;
            long both = rtt(g.tunnel);
            double r = (both & 0xffffffffL) / 1000.0, low = (both >>> 32) / 1000.0;
            if (r <= 0) continue;                                // this phone / server type cannot tell: no limits
            play = true;
            double e = fresher(g, r);
            if (rtt == 0 || e < rtt) rtt = e;
            if (low > 0 && low < lowest) lowest = low;
        }
        kernelLow = lowest < 1e9 ? lowest : 0;
        if (!play) {
            if (on) release();
            return 500;
        }
        if (!on) {
            on = true;
            fresh = true;
            turnAt = now;
            double d = 0, u = 0;
            for (Bulk b : bulks) { d += b.downRate; u += b.upRate; }
            downWin = Math.max(START, d * rtt / 1000);           // a download that already runs: from where it is
            upWin = Math.max(START, u * rtt / 1000);
        }
        learnBase(now, rtt);
        // not before it shows what the last change did
        if (now - turnAt >= Math.max(150, rtt + 60)) {
            turnAt = now;
            turn(now, rtt);
        }
        share();
        return TICK_MS;
    }

    /**
     * The kernel's value is an average in which every new packet counts 1/8. From two of them and the number of packets in between
     * comes what the newest packets really needed: half a second less delay before a full queue is noticed.
     */
    private static double fresher(Game g, double r) {
        int p = g.packets, n = Math.min(12, p - g.rttPackets);
        double was = g.rttWas, e = r;
        g.rttPackets = p;
        g.rttWas = r;
        if (was > 0 && n > 0) e = Math.max(r * 0.6, Math.min(r * 2, was + (r - was) / (1 - Math.pow(0.875, n))));
        return e;
    }

    private void learnBase(long now, double rtt) {
        if (now - slotAt > 5000) {
            slotAt = now;
            System.arraycopy(lows, 0, lows, 1, lows.length - 1);
            lows[0] = rtt;
        }
        if (lows[0] == 0 || rtt < lows[0]) lows[0] = rtt;
        base = lows[0];
        for (double l : lows) if (l > 0 && l < base) base = l;
        // from the opening of the connection, maybe before the download began; an average is always a little above the lowest
        if (kernelLow > 0 && !oldLow) base = Math.min(base, kernelLow * 1.1 + 4);
    }

    private void turn(long now, double rtt) {
        double room = Math.max(8, Math.min(20, base * 0.2));     // ms that may wait in the queue: enough to keep the link busy
        double f = (base + room) / rtt;                          // what is under way / round trip = speed of the link
        if (rtt > base + 2 * room) fresh = false;
        f = Math.max(0.5, fresh ? 2 : Math.min(1.25, f));
        double d = 0, u = 0;
        for (Bulk b : bulks) { d += b.downRate; u += b.upRate; }
        downWin = next(downWin, f, d, rtt, base + room);
        upWin = next(upWin, f, u, rtt, base + room);
        // the lowest windows and the delay stays: it is not our traffic (weak signal, a longer way). Learn it anew.
        if (f < 0.8 && downWin <= 2 * FLOOR && upWin <= 2 * FLOOR) {
            if (floorSince == 0) floorSince = now;
            else if (now - floorSince > 5000) {
                reset();
                oldLow = true;
                lows[0] = rtt;
                slotAt = now;
            }
        } else floorSince = 0;
    }

    private static double next(double win, double f, double rate, double rtt, double aim) {
        if (rate * rtt / 1000 < win * 0.3) return win;           // hardly used: neither the reason for the queue nor held up by us
        // a window that was promised before cannot be taken back: wait until it is used up, or it ends far too small
        if (f < 1 && rate * rtt / 1000 > win * 2.5) return win;
        double w = win * f;
        // while something waits in the queue the link is busy, so this is its speed: less than that much is never needed
        if (f < 1) w = Math.min(win, Math.max(w, 0.85 * rate * aim / 1000));
        return Math.max(FLOOR, Math.min(MAX_WINDOW, w));
    }

    private void rates(long now) {
        long ms = Math.max(1, now - ratesAt);
        ratesAt = now;
        double k = Math.min(1, ms / 400.0);
        for (Bulk b : bulks) {
            long u = b.up, d = b.down;
            b.upRate += ((u - b.lastUp) * 1000.0 / ms - b.upRate) * k;
            b.downRate += ((d - b.lastDown) * 1000.0 / ms - b.downRate) * k;
            b.lastUp = u;
            b.lastDown = d;
        }
    }

    /** Half in equal parts, half by what each one uses. */
    private void share() {
        double d = 0, u = 0;
        int nd = 0, nu = 0;
        for (Bulk b : bulks) {
            d += b.downRate;
            u += b.upRate;
            if (b.downRate > 8000) nd++;
            if (b.upRate > 8000) nu++;
        }
        for (Bulk b : bulks) {
            setDown(b, downWin * (0.5 / Math.max(1, nd) + (d > 0 ? 0.5 * b.downRate / d : 0.5)));
            setUp(b, upWin * (0.5 / Math.max(1, nu) + (u > 0 ? 0.5 * b.upRate / u : 0.5)));
        }
    }

    private void release() {
        on = false;
        for (Bulk b : bulks) {
            if (b.downSet != 0) {
                b.downSet = 0;
                if (clamp) opt(b.t.socket(false), 6, TCP_WINDOW_CLAMP, 1 << 30);
                else buffer(b, Transport.SOCK_BUF);
            }
            if (b.upSet != 0) {
                b.upSet = 0;
                opt(b.t.socket(true), 1, SO_SNDBUF, Transport.SOCK_BUF);
            }
        }
    }

    /** Not every small step, and hardly any for a connection that is quiet: phones have a hundred of those. */
    private static boolean same(int want, int has, double rate) { return Math.abs(want - has) < want / (rate > 8000 ? 32 : 3); }

    private void setDown(Bulk b, double w) {
        int v = (int) w;
        if (same(v, b.downSet, b.downRate)) return;
        b.downSet = v;
        if (clamp) opt(b.t.socket(false), 6, TCP_WINDOW_CLAMP, v);
        else buffer(b, v);
    }

    private static void buffer(Bulk b, int v) {
        Socket s = b.t.socket(false);
        opt(s, 1, SO_RCVBUF, v);
        opt(s, 6, TCP_WINDOW_CLAMP, 1 << 30);                    // newer kernels lower this one with the buffer, but never raise it again
    }

    private static void setUp(Bulk b, double w) {
        int v = (int) w;
        if (same(v, b.upSet, b.upRate)) return;
        b.upSet = v;
        opt(b.t.socket(true), 1, SO_SNDBUF, v);
    }

    // ------------------------------------------------------------------ the kernel's side

    private static void opt(Socket s, int level, int name, int value) {
        if (s == null || s.isClosed()) return;
        try (android.os.ParcelFileDescriptor d = android.os.ParcelFileDescriptor.fromSocket(s)) {
            AjakTun.nativeSetOpt(d.getFd(), level, name, value);
        } catch (Throwable ignored) { }                          // just closed, or not possible on this phone
    }

    /** Round trip of this connection now and (upper half) its lowest, in microseconds; 0 = unknown. */
    private static long rtt(UdpTunnel t) {
        Socket s = t == null ? null : t.socket();
        if (s == null || s.isClosed()) return 0;
        try (android.os.ParcelFileDescriptor d = android.os.ParcelFileDescriptor.fromSocket(s)) {
            return AjakTun.nativeRtt(d.getFd());
        } catch (Throwable e) {
            return 0;
        }
    }
}
