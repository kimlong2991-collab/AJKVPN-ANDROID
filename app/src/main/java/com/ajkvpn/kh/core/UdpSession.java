package com.ajkvpn.kh.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * The engine of the "UDP" server type: one encrypted UDP session carries all connections of the phone as reliable streams (a lost packet
 * only holds up its own stream) and game / call UDP as datagrams that are sent at once and never wait behind a download.
 *
 * No sockets, no threads, no clock in here: {@link AjkUdp} owns them, holds its lock around every call and passes the time in
 * microseconds. The same engine in Rust is rpanel's src/ajk/udpcore.rs; change both together.
 *
 * Packet: mask( cid[8] pn[4] ) | AEAD( frames ). Every byte on the wire looks random.
 */
final class UdpSession {
    static final int HDR = 12, TAG = 16, OVERHEAD = HDR + TAG;
    /** UDP payload that passes every network; larger ones are tried first. */
    static final int BASE = 1200;
    private static final int[] STEPS = {1252, 1322, 1372, 1392, 1432, 1472};
    static final long PN_MAX = 0xF0000000L, PN_INIT = 0xFFFFFFFFL, PN_ACCEPT = 0xFFFFFFFDL, PN_REFUSE = 0xFFFFFFFCL, PN_RESET = 0xFFFFFFFEL;

    private static final int F_PAD = 0, F_PING = 1, F_ACK = 2, F_DATA = 3, F_FIN = 4, F_MAX = 5, F_RESET = 6, F_DGRAM = 7, F_DCLOSE = 8, F_CLOSE = 9;
    private static final int DG_ADDR = 1, DG_FRAG = 2;
    private static final int MAX_RANGES = 32, ACK_EVERY = 8;
    private static final long ACK_DATA_US = 2_000, ACK_DGRAM_US = 20_000, BURST_US = 2_000, HOT_BYTES = 64 * 1024, MIN_CWND = 8 * 1452;
    private static final long NEVER = Long.MAX_VALUE;

    /** Which server ports get through. */
    interface PortWatch { void result(int port, boolean arrived); }

    static final class Cfg {
        int maxPayload = 1472;
        /** Receive window of a connection: what it starts with, and what it may grow to when the speed needs it. */
        long window = 4 << 20, windowMax = 16 << 20;
        long peerWindow = 4 << 20, sessionCap = 32 << 20;
        /** Bytes per second, 0 = only the automatic control. */
        long rate;
        long idleUs = 30_000_000;
        long rttUs = 100_000;
        PortWatch ports;
    }

    // ------------------------------------------------------------------ what a packet carried
    private static final int I_DATA = 0, I_MAX = 1, I_RESET = 2, I_ADDR = 3, I_DCLOSE = 4, I_PROBE = 5, I_TEST = 6;

    private static final class Item {
        final int kind, id, len;
        final long off;
        final boolean fin;
        Item(int kind, int id, long off, int len, boolean fin) { this.kind = kind; this.id = id; this.off = off; this.len = len; this.fin = fin; }
        Item(int kind, int id) { this(kind, id, 0, 0, false); }
    }

    private static final int S_FLY = 0, S_ACKED = 1, S_LOST = 2, S_QUIET = 3;

    private static final class Sent {
        long time, delivered, deliveredAt, firstAt, ackUpto;
        int size, state, port;
        boolean appLimited;
        ArrayList<Item> items;
    }

    /** One TCP connection of an app. */
    static final class Stream {
        final int id;
        // ---- out: a ring of the bytes base .. base + n
        private byte[] ring = new byte[4096];
        private int head, n;
        private long base, next, peerMax;
        private final TreeMap<Long, Long> acked = new TreeMap<Long, Long>();
        private final ArrayDeque<long[]> lost = new ArrayDeque<long[]>();
        private boolean fin, finSent, finAcked, queued;
        private long hot;
        // ---- in
        private final TreeMap<Long, byte[]> seg = new TreeMap<Long, byte[]>();
        private final ArrayDeque<byte[]> ready = new ArrayDeque<byte[]>();
        private long inNext, read, given, end = -1;
        private long win, grownAt = Long.MIN_VALUE / 2;
        private boolean eofRead, maxQueued, dead;
        /** Signalled when there is something to read, room to write, or the end. */
        java.util.concurrent.locks.Condition cond;

        Stream(int id) { this.id = id; }

        private long endOff() { return base + n; }

        private boolean wants() {
            return !lost.isEmpty() || next < Math.min(endOff(), peerMax) || (fin && !finSent && next == endOff());
        }

        private void append(byte[] d, int off, int len) {
            if (n + len > ring.length) {
                int c = ring.length;
                while (c < n + len) c *= 2;
                byte[] r = new byte[c];
                copy(0, n, r, 0);
                ring = r;
                head = 0;
            }
            int at = (head + n) & (ring.length - 1), first = Math.min(len, ring.length - at);
            System.arraycopy(d, off, ring, at, first);
            System.arraycopy(d, off + first, ring, 0, len - first);
            n += len;
        }

        private void copy(int from, int len, byte[] to, int off) {
            int at = (head + from) & (ring.length - 1), first = Math.min(len, ring.length - at);
            System.arraycopy(ring, at, to, off, first);
            System.arraycopy(ring, 0, to, off + first, len - first);
        }

        private void drop(int k) {
            k = Math.min(k, n);
            head = (head + k) & (ring.length - 1);
            n -= k;
            if (n == 0) {
                head = 0;
                if (ring.length > 65536) ring = new byte[4096];          // an upload is over: hand the memory back
            }
        }
    }

    /** One UDP flow of an app (app port -> one destination). */
    static final class Flow {
        final int id;
        final byte[] host;
        final int port;
        private int seq, last;
        private boolean known, any;
        private long bits;
        private final ArrayList<Object[]> frags = new ArrayList<Object[]>();     // {seq, byte[][]}
        final ArrayDeque<byte[]> in = new ArrayDeque<byte[]>();
        private int inBytes;
        boolean closed;
        java.util.concurrent.locks.Condition cond;
        Flow(int id, byte[] host, int port) { this.id = id; this.host = host; this.port = port; }

        byte[] take() {
            byte[] d = in.pollFirst();
            if (d != null) inBytes -= d.length;
            return d;
        }
    }

    private static final class DOut {
        final Flow f;
        final int seq, idx, cnt, off, len;
        final byte[] d;
        DOut(Flow f, int seq, int idx, int cnt, byte[] d, int off, int len) {
            this.f = f; this.seq = seq; this.idx = idx; this.cnt = cnt; this.d = d; this.off = off; this.len = len;
        }
    }

    final Cfg cfg;
    private final byte[] cid;
    private final int[] maskKey;
    private final ChaCha20Poly1305 tx;
    // ---- packets in: ranges {hi, lo}, newest first
    private final ArrayList<long[]> ranges = new ArrayList<long[]>();
    private long floor, largestAt;
    private int pending, acksAlone;
    private long ackDue = NEVER;
    long lastRx;
    /** Data came and nothing of ours is under way: when it stops, ask once whether the server is still there. */
    private boolean heard;
    // ---- packets out
    private long pn = 1, sentBase = 1;
    private Sent[] sent = new Sent[1024];
    private int sentHead, sentN;
    private long inflight, largestAcked, lossAt = NEVER, lastEl, silentSince = NEVER;
    private int ptoCount, probes;
    private boolean ping;
    /** A keep-alive is due: AjkUdp sends some on the other paths too, each is a NAT entry of its own. */
    boolean kept;
    private final ArrayDeque<Item> ctrl = new ArrayDeque<Item>();
    private int closing = -1;
    /** The session is over: the reason byte, -1 = alive. */
    int dead = -1;
    // ---- round trip
    long srtt, minRtt;
    private long rttvar, latest, minRttAt, reorder = 2_000;
    // ---- speed (BBR: the measured delivery rate, not loss, decides)
    private static final int STARTUP = 0, DRAIN = 1, CRUISE = 2, PROBE_RTT = 3;
    /** Lowest round trip of this and the last quarter second: above minRtt = a queue; the rest is the radio's own jumping. */
    private long low, lowBefore, lowAt;
    /** Average delivery rate: the peak is too much for a link whose speed changes all the time while a game runs. */
    private double avg;
    private int mode = STARTUP;
    private long delivered, deliveredAt, firstAt, appLimit, round, roundEnd, fullBw, roundRtt = NEVER, cycleAt, probeRttEnd, pace;
    private int fullN, cycle = 2;
    private final ArrayDeque<long[]> bw = new ArrayDeque<long[]>();           // {round, bytes/s, time}, falling
    private double loss;
    private long gameUntil, gameT;
    private int gameN;
    // ---- packet size
    private int mss, step, stepFail, bigLost;
    private long stepAt;
    private boolean stepOut;
    // ---- streams and flows
    private final HashMap<Integer, Stream> streams = new HashMap<Integer, Stream>();
    private final HashMap<Integer, Flow> flows = new HashMap<Integer, Flow>();
    private int nextId = 1, nextFlow = 1;
    private final ArrayDeque<Stream> hot = new ArrayDeque<Stream>(), bulk = new ArrayDeque<Stream>();
    private long held;
    private ArrayList<Integer> starved = new ArrayList<Integer>();
    private final ArrayDeque<DOut> dq = new ArrayDeque<DOut>();
    private final ArrayDeque<Object[]> again = new ArrayDeque<Object[]>();     // {due, DOut}
    // ---- the packet being made
    private final byte[] out = new byte[2048];
    private int at;

    UdpSession(Cfg cfg, long now, byte[] cid, byte[] maskKey, byte[] txKey) {
        this.cfg = cfg;
        this.cid = cid;
        this.maskKey = FastChaPoly.maskKey(maskKey);
        this.tx = new ChaCha20Poly1305(txKey);
        long rtt = Math.max(1_000, Math.min(1_000_000, cfg.rttUs));
        srtt = latest = minRtt = low = lowBefore = rtt;
        lowAt = now;
        rttvar = rtt / 4;
        largestAt = lastRx = lastEl = minRttAt = deliveredAt = firstAt = cycleAt = gameT = now;
        mss = Math.min(BASE, cfg.maxPayload);
        stepAt = now + rtt;
    }

    // ============================================================================================ packets in

    /** [b] is the packet's decrypted content (done by the receiving threads, outside the lock). False = seen before. */
    boolean onPacket(long now, long num, byte[] b) {
        if (dead >= 0 || num == 0 || num > PN_MAX || num <= floor) return false;
        for (int i = 0; i < ranges.size(); i++) {
            long[] r = ranges.get(i);
            if (num > r[0]) break;
            if (num >= r[1]) return false;
        }
        if (num > (ranges.isEmpty() ? floor : ranges.get(0)[0])) largestAt = now;
        note(num);
        lastRx = now;
        long delay;
        try { delay = frames(now, b); } catch (IndexOutOfBoundsException e) { delay = ACK_DATA_US; }
        if (delay != NEVER) {
            heard = true;
            pending++;
            ackDue = Math.min(ackDue, pending >= ACK_EVERY ? now : now + delay);
        }
        return true;
    }

    private void note(long num) {
        int i = 0;
        while (i < ranges.size() && ranges.get(i)[1] > num) i++;
        boolean up = i > 0 && ranges.get(i - 1)[1] == num + 1, down = i < ranges.size() && ranges.get(i)[0] + 1 == num;
        if (up && down) {
            ranges.get(i - 1)[1] = ranges.get(i)[1];
            ranges.remove(i);
        } else if (up) ranges.get(i - 1)[1] = num;
        else if (down) ranges.get(i)[0] = num;
        else ranges.add(i, new long[]{num, num});
        while (ranges.size() > 256) floor = Math.max(floor, ranges.remove(ranges.size() - 1)[0]);
    }

    private static int u16(byte[] b, int o) { return (b[o] & 0xff) << 8 | b[o + 1] & 0xff; }
    static long u32(byte[] b, int o) { return ((long) u16(b, o) << 16) | u16(b, o + 2); }
    private static long u64(byte[] b, int o) { return u32(b, o) << 32 | u32(b, o + 4); }

    /** How long the ACK may wait; NEVER = none is wanted. */
    private long frames(long now, byte[] b) {
        long want = NEVER;
        int p = 0;
        while (p < b.length) {
            int t = b[p++];
            switch (t) {
                case F_PAD: return want;
                case F_PING: want = Math.min(want, ACK_DATA_US); break;
                case F_ACK: {
                    long delay = u16(b, p + 4) * 100L;
                    int n = b[p + 6] & 0xff;
                    p += 7;
                    long[] rs = new long[2 * n];
                    for (int i = 0; i < 2 * n; i++, p += 4) rs[i] = u32(b, p);
                    onAck(now, delay, rs);
                    break;
                }
                case F_DATA: case F_FIN: {
                    int id = (int) u32(b, p), len = u16(b, p + 12);
                    long off = u64(b, p + 4);
                    p += 14;
                    if (p + len > b.length) return want;
                    want = ACK_DATA_US;
                    onData(id, off, b, p, len, t == F_FIN);
                    p += len;
                    break;
                }
                case F_MAX: {
                    Stream s = streams.get((int) u32(b, p));
                    long m = u64(b, p + 4);
                    p += 12;
                    want = ACK_DATA_US;
                    if (s != null) { s.peerMax = Math.max(s.peerMax, m); queue(s); }
                    break;
                }
                case F_RESET: {
                    Stream s = streams.get((int) u32(b, p));
                    p += 4;
                    want = ACK_DATA_US;
                    if (s != null) { s.dead = true; wake(s); }
                    break;
                }
                case F_DGRAM:
                    want = Math.min(want, ACK_DGRAM_US);
                    p = onDgram(now, b, p);
                    break;
                case F_DCLOSE: {
                    // the server forgot this flow (long pause): say the address again with the next datagram
                    Flow f = flows.get((int) u32(b, p));
                    p += 4;
                    want = ACK_DATA_US;
                    if (f != null) f.known = false;
                    break;
                }
                case F_CLOSE:
                    end(p < b.length ? b[p] & 0xff : 0);
                    return NEVER;
                default: return want;
            }
        }
        return want;
    }

    private static void wake(Stream s) { if (s.cond != null) s.cond.signalAll(); }

    /** The session is over now: whoever waits is woken. */
    void end(int reason) {
        if (dead >= 0) return;
        dead = reason;
        for (Stream s : streams.values()) wake(s);
        for (Flow f : flows.values()) if (f.cond != null) f.cond.signalAll();
    }

    // ============================================================================================ acknowledgements, loss, speed

    private Sent at(long num) { return sent[(sentHead + (int) (num - sentBase)) & (sent.length - 1)]; }

    private void onAck(long now, long delay, long[] rs) {
        Sent newest = null;
        long newestPn = 0, got = 0, upto = 0;
        boolean spurious = false;
        for (int i = 0; i + 1 < rs.length; i += 2) {
            long a = Math.max(rs[i + 1], sentBase), b = Math.min(rs[i], sentBase + sentN - 1);
            if (sentN == 0 || a > b) continue;
            largestAcked = Math.max(largestAcked, b);
            for (long num = a; num <= b; num++) {
                Sent p = at(num);
                upto = Math.max(upto, p.ackUpto);
                if (p.state == S_ACKED) continue;
                if (p.state == S_QUIET) { p.state = S_ACKED; continue; }
                if (p.state == S_LOST) spurious = true;
                else inflight -= p.size;
                p.state = S_ACKED;
                got += p.size;
                if (num > newestPn) { newestPn = num; newest = p; }
                if (p.size > BASE + 28) bigLost = 0;
                if (cfg.ports != null) cfg.ports.result(p.port, true);
                ArrayList<Item> items = p.items;
                p.items = null;
                if (items != null) for (int k = 0; k < items.size(); k++) itemAcked(now, items.get(k));
            }
        }
        // the server has our ACKs up to here: older ranges need not be repeated
        if (upto > floor) {
            floor = upto;
            while (!ranges.isEmpty() && ranges.get(ranges.size() - 1)[0] <= upto) ranges.remove(ranges.size() - 1);
            if (!ranges.isEmpty()) { long[] l = ranges.get(ranges.size() - 1); l[1] = Math.max(l[1], upto + 1); }
        }
        if (newest == null) return;
        if (spurious) reorder = Math.min(reorder + 2_000 + srtt / 16, srtt / 2 + 4_000);
        ptoCount = 0;
        // Only this is a sign of life: the server got something. Packets that merely arrive say nothing about the way there.
        silentSince = NEVER;
        delivered += got;
        deliveredAt = now;
        loss *= Math.pow(0.98, Math.max(1, Math.min(50, got / 1200)));
        if (rs.length > 0 && rs[0] == newestPn) {
            long raw = Math.max(1, now - newest.time);
            long r = raw > delay + minRtt ? raw - delay : Math.min(raw, Math.max(raw - delay, minRtt));
            latest = r;
            rttvar = (rttvar * 3 + Math.abs(srtt - r)) / 4;
            srtt = (srtt * 7 + r) / 8;
            roundRtt = Math.min(roundRtt, r);
            if (now > lowAt + 250_000) { lowBefore = low; low = r; lowAt = now; }
            low = Math.min(low, r);
            if (r <= minRtt) { minRtt = r; minRttAt = now; }
        }
        long took = Math.max(1, Math.max(now - newest.deliveredAt, newest.time - newest.firstAt));
        firstAt = newest.time;
        boolean newRound = newest.delivered >= roundEnd;
        if (newRound) {
            round++;
            reorder = Math.max(2_000, reorder * 31 / 32);
            roundEnd = delivered;
        }
        if (took >= minRtt / 2) {
            long rate = (long) ((delivered - newest.delivered) * 1e6 / took);
            if (!newest.appLimited || rate > maxBw()) {
                avg = avg == 0 ? rate : avg + (rate - avg) * Math.min(1, got / Math.max(1, avg / 4));   // over about a quarter second
                while (!bw.isEmpty() && bw.peekLast()[1] <= rate) bw.pollLast();
                bw.addLast(new long[]{round, rate, now});
            }
        }
        while (bw.size() > 1 && bw.peekFirst()[0] + 10 < round && bw.peekFirst()[2] + 2_000_000 < now) bw.pollFirst();
        control(now, newRound, newest.appLimited);
        detect(now);
    }

    private long maxBw() { return bw.isEmpty() ? 0 : bw.peekFirst()[1]; }
    /** The rate to work with now. */
    private long speed(long now) { return careful(now) ? Math.min(maxBw(), (long) (avg * 1.1)) : maxBw(); }
    private long bdp() { return (long) (maxBw() * (double) minRtt / 1e6); }

    /** Bytes for how far the round trip jumps by itself on a mobile link (blocks, repeats at the antenna), without the queue. */
    private long jumps(long now) {
        long l = Math.min(low, lowBefore), queue = Math.max(0, l - minRtt);
        long j = Math.max(0, Math.min(150_000, srtt + 2 * rttvar - l));
        // a game runs: what already waits in the queue counts. Otherwise speed goes first.
        j = gaming(now) ? Math.min(j, 60_000) - 2 * queue : j - queue / 2;
        return (long) (speed(now) * (double) Math.max(0, j) / 1e6);
    }

    private void control(long now, boolean newRound, boolean app) {
        switch (mode) {
            case STARTUP:
                if (newRound) {
                    boolean q = roundRtt != NEVER && roundRtt > (gaming(now) ? minRtt * 3 / 2 + 15_000 : minRtt * 2 + 50_000);
                    roundRtt = NEVER;
                    if (!app) {
                        if (maxBw() > fullBw * 5 / 4) { fullBw = maxBw(); fullN = 0; } else fullN++;
                    }
                    if (fullN >= 3 || (q && fullBw > 0)) mode = DRAIN;
                }
                break;
            case CRUISE: {
                long len = Math.max(minRtt, 10_000);
                if (now >= cycleAt + len && (cycle != 1 || inflight <= bdp() || now >= cycleAt + 3 * len)) {
                    cycle = (cycle + 1) % 8;
                    cycleAt = now;
                }
                if (newRound) roundRtt = NEVER;
                break;
            }
            case PROBE_RTT:
                // the time counts from when the queue is really empty: measured too early, a queue would pass for the distance
                if (probeRttEnd == 0) {
                    if (inflight <= cwnd(now) || now > minRttAt + 12_000_000) {
                        probeRttEnd = now + 60_000 + minRtt;
                        roundRtt = NEVER;
                    }
                } else if (now >= probeRttEnd) {
                    minRtt = Math.max(1, Math.min(roundRtt, latest));
                    minRttAt = now;
                    mode = fullBw > 0 ? CRUISE : STARTUP;
                    cycle = 2;
                    cycleAt = now;
                }
                break;
            default:
        }
        if (mode == DRAIN && inflight <= Math.max(bdp(), MIN_CWND)) {
            mode = CRUISE;
            cycle = 2;
            cycleAt = now;
        }
        if (mode == CRUISE && now > minRttAt + 10_000_000) {
            if (app) {
                minRtt = Math.min(low, lowBefore);
                minRttAt = now;
            } else {
                mode = PROBE_RTT;
                roundRtt = NEVER;
                probeRttEnd = 0;
            }
        }
    }

    private boolean gaming(long now) { return now < gameUntil; }

    /** A game or call runs and something waits in the queue: hold back. With an empty queue there is no reason to. */
    private boolean careful(long now) { return gaming(now) && Math.min(low, lowBefore) > minRtt + 6_000; }

    private long rate(long now) {
        long first = 32L * 1200 * 1_000_000 / Math.max(1_000, srtt), m = speed(now), r;
        if (m == 0) r = first;
        else {
            boolean game = careful(now);
            double g = mode == STARTUP ? (gaming(now) ? 1.8 : 2.77) : mode == DRAIN ? 0.4 : mode == PROBE_RTT ? 1
                    : cycle == 0 ? (game ? 1.1 : 1.25) : cycle == 1 ? (game ? 0.85 : 0.75) : 1;
            r = (long) (m * g);
            if (mode == STARTUP) r = Math.max(r, first);
        }
        r = Math.max(r, 20_000);
        return cfg.rate > 0 ? Math.min(r, cfg.rate) : r;
    }

    private long cwnd(long now) {
        if (ptoCount >= 2) return 2 * 1452;                      // nothing comes back: only ask, do not flood
        long m = speed(now);
        if (m == 0) return 32 * 1452;
        long b = (long) (m * (double) minRtt / 1e6), w;
        if (mode == PROBE_RTT) w = b / 2;
        else if (mode == STARTUP) w = Math.max(b * 29 / 10 + 2 * jumps(now), 32 * 1452) + 16 * 1452;
        // a game or a call runs: hardly anything may wait in the queue at the antenna
        else if (careful(now)) w = b * 9 / 8 + jumps(now) + 6 * 1452;
        else if (gaming(now)) w = b * 5 / 4 + jumps(now) + 8 * 1452;
        else w = b * 2 + 2 * jumps(now) + 16 * 1452;
        return Math.max(w, MIN_CWND);
    }

    private void detect(long now) {
        lossAt = NEVER;
        long wait = Math.max(srtt, latest) + Math.max(srtt / 8, reorder);
        for (int i = 0; i < sentN; i++) {
            long num = sentBase + i;
            if (num + 3 > largestAcked) break;
            Sent p = at(num);
            if (p.state != S_FLY) continue;
            if (p.time + wait > now) { lossAt = p.time + wait; break; }
            lose(now, p, true);
        }
        // records of lost packets stay a while: an ACK may still come for them
        long keep = 2 * srtt + 100_000;
        while (sentN > 0) {
            Sent p = sent[sentHead];
            if (p.state == S_FLY || (p.state == S_LOST && p.time + keep > now) || (p.state == S_QUIET && sentBase >= largestAcked)) break;
            sent[sentHead] = null;
            sentHead = (sentHead + 1) & (sent.length - 1);
            sentN--;
            sentBase++;
        }
    }

    private void lose(long now, Sent p, boolean count) {
        p.state = S_LOST;
        inflight -= p.size;
        ArrayList<Item> items = p.items;
        p.items = null;
        int first = items == null || items.isEmpty() ? -1 : items.get(0).kind;
        boolean probe = first == I_PROBE;
        if (first == I_TEST) {                                   // its port is closed: that says nothing about the link
            if (cfg.ports != null) cfg.ports.result(p.port, false);
            return;
        }
        if (!probe && cfg.ports != null) cfg.ports.result(p.port, false);
        if (count && !probe) {
            loss += (1 - loss) * 0.02;
            if (p.size > BASE + 28 && ++bigLost >= 12 && mss > BASE) {
                // large packets stopped getting through (another path): back to the size that always does
                mss = Math.min(BASE, cfg.maxPayload);
                step = stepFail = bigLost = 0;
                stepAt = now + 30_000_000;
            }
        }
        if (items == null) return;
        for (int k = 0; k < items.size(); k++) {
            Item it = items.get(k);
            switch (it.kind) {
                case I_DATA: {
                    Stream s = streams.get(it.id);
                    if (s == null) break;
                    if (it.fin && !s.finAcked) s.finSent = false;
                    long end = it.off + it.len, from = Math.max(it.off, s.base);
                    if (from < end) {
                        Map.Entry<Long, Long> e = s.acked.floorEntry(from);
                        if (e == null || e.getValue() < end) s.lost.addLast(new long[]{from, end});
                    }
                    queue(s);
                    break;
                }
                case I_PROBE:
                    stepOut = false;
                    if (++stepFail >= 3) { stepFail = 0; stepAt = now + 600_000_000; } else stepAt = now + srtt;
                    break;
                case I_ADDR: break;
                default: ctrl.addLast(it);
            }
        }
    }

    private void itemAcked(long now, Item it) {
        switch (it.kind) {
            case I_DATA: {
                Stream s = streams.get(it.id);
                if (s == null) return;
                if (it.fin) s.finAcked = true;
                long end = it.off + it.len;
                if (end > s.base && it.len > 0) {
                    long a = Math.max(it.off, s.base), b = end;
                    Map.Entry<Long, Long> e;
                    while ((e = s.acked.floorEntry(b)) != null && e.getValue() >= a) {
                        a = Math.min(a, e.getKey());
                        b = Math.max(b, e.getValue());
                        s.acked.remove(e.getKey());
                    }
                    if (a <= s.base) {
                        s.drop((int) (b - s.base));
                        s.base = b;
                        wake(s);
                    } else s.acked.put(a, b);
                }
                reap(s);
                break;
            }
            case I_ADDR: {
                Flow f = flows.get(it.id);
                if (f != null) f.known = true;
                break;
            }
            case I_PROBE:
                stepOut = false;
                stepFail = 0;
                mss = Math.max(mss, it.len);
                step++;
                stepAt = now;
                break;
            default:
        }
    }

    // ============================================================================================ streams

    private void forget(Stream s) {
        if (streams.remove(s.id) == null) return;
        for (byte[] d : s.ready) held -= d.length;
        for (byte[] d : s.seg.values()) held -= d.length;
        s.dead = true;                                           // it may still stand in a send queue
        wake(s);
    }

    /** Both directions finished: nothing is left to do for it. */
    private void reap(Stream s) { if (s.finAcked && s.eofRead && s.n == 0) forget(s); }

    private void onData(int id, long off, byte[] d, int from, int len, boolean fin) {
        Stream s = streams.get(id);
        if (s == null || s.dead) return;
        long end = off + len;
        if (end > s.given + 65536) return;
        if (fin) s.end = end;
        boolean news = fin;
        if (end > s.inNext && len > 0) {
            if (off <= s.inNext) {
                byte[] v = java.util.Arrays.copyOfRange(d, from + (int) (s.inNext - off), from + len);
                held += v.length;
                s.inNext = end;
                s.ready.addLast(v);
                while (!s.seg.isEmpty() && s.seg.firstKey() <= s.inNext) {
                    Map.Entry<Long, byte[]> e = s.seg.pollFirstEntry();
                    v = e.getValue();
                    long stop = e.getKey() + v.length;
                    if (stop <= s.inNext) { held -= v.length; continue; }
                    int cut = (int) (s.inNext - e.getKey());
                    if (cut > 0) { v = java.util.Arrays.copyOfRange(v, cut, v.length); held -= cut; }
                    s.inNext = stop;
                    s.ready.addLast(v);
                }
                news = true;
            } else {
                byte[] old = s.seg.get(off);
                if (old == null || old.length < len) {
                    s.seg.put(off, java.util.Arrays.copyOfRange(d, from, from + len));
                    held += len - (old == null ? 0 : old.length);
                }
            }
        }
        if (news) wake(s);
    }

    Stream openStream() {
        Stream s = new Stream(nextId++);
        s.peerMax = cfg.peerWindow;
        s.given = s.win = cfg.window;
        streams.put(s.id, s);
        return s;
    }

    /** How much is taken; 0 = full, wait. -1 = the stream is gone. */
    int write(long now, Stream s, byte[] d, int off, int len) {
        if (dead >= 0 || s.dead || s.fin) return -1;
        long cap = Math.max(256 * 1024, Math.min(8 << 20, 4 * cwnd(now)));
        int k = (int) Math.max(0, Math.min(len, cap - s.n));
        if (s.n == 0) s.hot = 0;
        s.append(d, off, k);
        queue(s);
        return k;
    }

    void finish(Stream s) { s.fin = true; queue(s); }

    static final byte[] EOF = new byte[0], GONE = new byte[0];

    /** Data, null = wait, {@link #EOF}, or {@link #GONE}. */
    byte[] read(Stream s, int max) {
        byte[] v = s.ready.pollFirst();
        if (v != null) {
            int n = v.length;
            if (!s.ready.isEmpty() && n + s.ready.peekFirst().length <= max) {
                int k = 0, sum = n;
                for (byte[] x : s.ready) { if (sum + x.length > max) break; sum += x.length; k++; }
                byte[] all = java.util.Arrays.copyOf(v, sum);
                while (k-- > 0) { byte[] x = s.ready.pollFirst(); System.arraycopy(x, 0, all, n, x.length); n += x.length; }
                v = all;
            }
            s.read += v.length;
            held -= v.length;
            if (s.end < 0 && !s.maxQueued && s.read + s.win >= s.given + s.win / 4) {
                s.maxQueued = true;
                if (held > cfg.sessionCap) starved.add(s.id); else ctrl.addLast(new Item(I_MAX, s.id));
            }
            if (held <= cfg.sessionCap / 2 && !starved.isEmpty()) {
                for (int id : starved) ctrl.addLast(new Item(I_MAX, id));
                starved = new ArrayList<Integer>();
            }
            return v;
        }
        if (s.end >= 0 && s.end == s.inNext) {
            s.eofRead = true;
            reap(s);
            return EOF;
        }
        return s.dead || dead >= 0 ? GONE : null;
    }

    /** The app is done with it. What was finished cleanly still goes out; anything else is broken off. */
    void closeStream(Stream s) {
        if (!streams.containsKey(s.id)) return;
        if (s.fin && s.eofRead && !s.dead) { reap(s); return; }
        if (!s.dead) ctrl.addLast(new Item(I_RESET, s.id));
        forget(s);
    }

    private void queue(Stream s) {
        if (!s.queued && !s.dead && s.wants()) {
            s.queued = true;
            (s.hot < HOT_BYTES ? hot : bulk).addLast(s);
        }
    }

    // ============================================================================================ datagrams

    Flow openFlow(byte[] host, int port) {
        Flow f = new Flow(nextFlow++, host, port);
        flows.put(f.id, f);
        return f;
    }

    void sendDgram(long now, Flow f, byte[] d, int off, int len) {
        if (dead >= 0 || f.closed || dq.size() >= 1024) return;
        f.seq = (f.seq + 1) & 0xffff;
        d = java.util.Arrays.copyOfRange(d, off, off + len);
        int room = mss - OVERHEAD - 10 - (f.known ? 0 : f.host.length + 3);
        if (len <= room) {
            DOut o = new DOut(f, f.seq, 0, 0, d, 0, len);
            // a small packet (game, voice) on a link that loses some: the same once more a moment later. The receiver takes whichever
            // comes first, so a single lost packet is not noticed.
            if (loss > 0.01 && len <= 400 && again.size() < 256)
                again.addLast(new Object[]{now + Math.max(3_000, Math.min(12_000, srtt / 8)), o});
            dq.addLast(o);
        } else {
            int part = room - 2, n = (len + part - 1) / part;
            if (n > 60) return;
            for (int i = 0; i < n; i++) dq.addLast(new DOut(f, f.seq, i, n, d, i * part, Math.min(part, len - i * part)));
        }
        game(now, len);
    }

    /** Steady small packets = a game or a call is running. */
    private void game(long now, int len) {
        if (len > 600) return;
        if (now > gameT + 1_000_000) {
            if (gameN >= 16) gameUntil = now + 4_000_000;
            gameN = 0;
            gameT = now;
        }
        gameN++;
    }

    void closeFlow(Flow f) {
        f.closed = true;
        if (f.cond != null) f.cond.signalAll();
        if (flows.remove(f.id) != null) ctrl.addLast(new Item(I_DCLOSE, f.id));
    }

    private int onDgram(long now, byte[] b, int p) {
        Flow f = flows.get((int) u32(b, p));
        int seq = u16(b, p + 4), flags = b[p + 6], idx = 0, cnt = 0;
        p += 7;
        if ((flags & DG_ADDR) != 0) p += (b[p] & 0xff) + 3;
        if ((flags & DG_FRAG) != 0) { idx = b[p] & 0xff; cnt = b[p + 1] & 0xff; p += 2; }
        int len = u16(b, p), from = p + 2, next = from + len;
        if (next > b.length) throw new IndexOutOfBoundsException();
        if (f == null) return next;
        int ahead = (short) (seq - f.last);
        if (f.any && ahead <= 0 && (-ahead >= 64 || (f.bits >>> -ahead & 1) == 1)) return next;    // the repeated copy
        byte[] d = java.util.Arrays.copyOfRange(b, from, next);
        if ((flags & DG_FRAG) != 0) {
            if (cnt == 0 || idx >= cnt) return next;
            byte[][] parts = null;
            int k = 0;
            for (; k < f.frags.size(); k++) {
                Object[] x = f.frags.get(k);
                if ((Integer) x[0] == seq && ((byte[][]) x[1]).length == cnt) { parts = (byte[][]) x[1]; break; }
            }
            if (parts == null) {
                if (f.frags.size() >= 8) f.frags.remove(0);
                parts = new byte[cnt][];
                k = f.frags.size();
                f.frags.add(new Object[]{seq, parts});
            }
            parts[idx] = d;
            int sum = 0;
            for (byte[] x : parts) { if (x == null) return next; sum += x.length; }
            f.frags.remove(k);
            d = new byte[sum];
            sum = 0;
            for (byte[] x : parts) { System.arraycopy(x, 0, d, sum, x.length); sum += x.length; }
        }
        if (!f.any || ahead > 0) {
            f.bits = !f.any || ahead >= 64 ? 1 : f.bits << ahead | 1;
            f.last = seq;
            f.any = true;
        } else f.bits |= 1L << -ahead;
        game(now, len);
        f.in.addLast(d);
        f.inBytes += d.length;
        while (f.in.size() > 1 && f.inBytes > 512 * 1024) f.take();      // the oldest go: a game needs its newest state
        if (f.cond != null) f.cond.signal();
        return next;
    }

    // ============================================================================================ packets out

    private void p8(int v) { out[at++] = (byte) v; }
    private void p16(int v) { out[at++] = (byte) (v >> 8); out[at++] = (byte) v; }
    private void p32(long v) { p16((int) (v >>> 16)); p16((int) v); }
    private void p64(long v) { p32(v >>> 32); p32(v); }

    private long putAck(long now) {
        if (ranges.isEmpty()) { ackDue = NEVER; pending = 0; return 0; }
        long hi = ranges.get(0)[0];
        p8(F_ACK);
        p32(hi);
        p16((int) Math.min(65535, (now - largestAt) / 100));
        int n = Math.min(MAX_RANGES, ranges.size());
        p8(n);
        for (int i = 0; i < n; i++) { p32(ranges.get(i)[0]); p32(ranges.get(i)[1]); }
        pending = 0;
        ackDue = NEVER;
        return hi;                                               // the older ones were told many times already
    }

    private static int dgramLen(DOut o) { return 10 + (o.f.known ? 0 : o.f.host.length + 3) + (o.cnt > 0 ? 2 : 0) + o.len; }

    /** The next packet to send, or null. Call again until null, then sleep until {@link #nextTimeout}. */
    byte[] poll(long now) {
        if (dead >= 0) return null;
        at = HDR;
        if (closing >= 0) {
            p8(F_CLOSE);
            p8(closing);
            byte[] r = seal(now, null, false, 0);
            end(closing);
            return r;
        }
        timers(now);
        if (dead >= 0) return null;
        while (!again.isEmpty() && (Long) again.peekFirst()[0] <= now) dq.addLast((DOut) again.pollFirst()[1]);
        boolean ack = ackDue <= now, urgent = !ctrl.isEmpty() || !dq.isEmpty() || probes > 0 || ping;
        boolean work = !hot.isEmpty() || !bulk.isEmpty(), may = work && inflight < cwnd(now) && pace <= now;
        if (!(ack || urgent || may)) {
            if (!work) appLimit = delivered + Math.max(1, inflight);
            return probe(now);
        }
        int limit = mss - TAG;
        ArrayList<Item> items = new ArrayList<Item>(2);
        long upto = pending > 0 || ack ? putAck(now) : 0;
        int base = at;
        if (ping) { ping = false; p8(F_PING); }
        while (at + 13 <= limit && !ctrl.isEmpty()) {
            Item it = ctrl.pollFirst();
            if (it.kind == I_MAX) {
                Stream s = streams.get(it.id);
                if (s == null) continue;
                s.maxQueued = false;
                // a quarter of it used up in less than a round trip (or the first time): too small for this speed
                if (s.win < cfg.windowMax && (s.grownAt < 0 || now - s.grownAt < srtt) && held <= cfg.sessionCap / 2)
                    s.win = Math.min(cfg.windowMax, s.win * 2);
                s.grownAt = now;
                s.given = Math.max(s.given, s.read + s.win);
                p8(F_MAX);
                p32(it.id);
                p64(s.given);
            } else {
                p8(it.kind == I_RESET ? F_RESET : F_DCLOSE);
                p32(it.id);
            }
            items.add(it);
        }
        while (!dq.isEmpty()) {
            DOut o = dq.peekFirst();
            if (at + dgramLen(o) > limit) {
                if (at <= HDR) { dq.pollFirst(); continue; }     // the packet size went down meanwhile: it can never fit
                break;
            }
            dq.pollFirst();
            p8(F_DGRAM);
            p32(o.f.id);
            p16(o.seq);
            p8((o.f.known ? 0 : DG_ADDR) | (o.cnt > 0 ? DG_FRAG : 0));
            if (!o.f.known) {
                p8(o.f.host.length);
                System.arraycopy(o.f.host, 0, out, at, o.f.host.length);
                at += o.f.host.length;
                p16(o.f.port);
                items.add(new Item(I_ADDR, o.f.id));
            }
            if (o.cnt > 0) { p8(o.idx); p8(o.cnt); }
            p16(o.len);
            System.arraycopy(o.d, o.off, out, at, o.len);
            at += o.len;
        }
        boolean forced = probes > 0, data = false;
        if ((may || forced) && dq.isEmpty()) while (at + 40 <= limit && putStream(limit, items)) data = true;
        if (forced) {
            probes--;
            if (at == base) p8(F_PING);
        }
        boolean el = at > base;
        if (!el && upto != 0 && ++acksAlone >= 24) {
            // ACKs alone are never acknowledged: now and then ask for it, so old ranges can be forgotten
            acksAlone = 0;
            p8(F_PING);
            el = true;
        }
        if (at == HDR) return null;
        byte[] r = seal(now, items, el, upto);
        if (data) pace = Math.max(pace, now - BURST_US) + r.length * 1_000_000L / rate(now);
        return r;
    }

    /** One piece of one stream: repeats first, then new data. New and small streams go before downloads. */
    private boolean putStream(int limit, ArrayList<Item> items) {
        while (true) {
            boolean first = !hot.isEmpty();
            Stream s = first ? hot.pollFirst() : bulk.pollFirst();
            if (s == null) return false;
            s.queued = false;
            if (s.dead || !s.wants()) continue;
            int room = limit - at - 15;
            long off, end;
            long[] l = s.lost.pollFirst();
            if (l != null) {
                off = Math.max(l[0], s.base);
                if (off >= l[1]) { queue(s); continue; }
                end = Math.min(l[1], off + room);
                if (end < l[1]) s.lost.addFirst(new long[]{end, l[1]});
            } else {
                off = s.next;
                end = Math.min(Math.min(s.endOff(), s.peerMax), off + room);
                s.next = end;
            }
            boolean fin = s.fin && end == s.endOff() && s.next == end;
            if (fin) s.finSent = true;
            int len = (int) (end - off);
            p8(fin ? F_FIN : F_DATA);
            p32(s.id);
            p64(off);
            p16(len);
            s.copy((int) (off - s.base), len, out, at);
            at += len;
            items.add(new Item(I_DATA, s.id, off, len, fin));
            s.hot += len;
            // a stream that is still short stays in front until it is empty; downloads take turns
            if (first && s.hot < HOT_BYTES && s.wants()) { s.queued = true; hot.addFirst(s); } else queue(s);
            return true;
        }
    }

    /** Tries the next larger packet size; it carries nothing, so a network that drops it costs nothing. */
    private byte[] probe(long now) {
        while (step < STEPS.length && STEPS[step] <= mss) step++;
        if (stepOut || step >= STEPS.length || STEPS[step] > cfg.maxPayload || now < stepAt) return null;
        stepOut = true;
        at = HDR;
        p8(F_PING);
        java.util.Arrays.fill(out, at, STEPS[step] - TAG, (byte) F_PAD);
        at = STEPS[step] - TAG;
        ArrayList<Item> l = new ArrayList<Item>(1);
        l.add(new Item(I_PROBE, 0, 0, STEPS[step], false));
        return seal(now, l, true, 0);
    }

    /** A small packet for a port that is not in use yet. */
    byte[] test(long now) {
        at = HDR;
        p8(F_PING);
        ArrayList<Item> l = new ArrayList<Item>(1);
        l.add(new Item(I_TEST, 0));
        return seal(now, l, true, 0);
    }

    private Sent last;

    /** The server port the last packet went to. */
    void sentTo(int port) { if (last != null) last.port = port; }

    private byte[] seal(long now, ArrayList<Item> items, boolean eliciting, long upto) {
        long num = pn++;
        byte[] p = pack(cid, num, tx.seal(num, out, HDR, at - HDR), maskKey);
        Sent s = new Sent();
        if (inflight == 0) firstAt = deliveredAt = now;
        s.time = now;
        s.size = p.length + 28;
        s.state = eliciting ? S_FLY : S_QUIET;
        s.appLimited = appLimit > delivered;
        s.delivered = delivered;
        s.deliveredAt = deliveredAt;
        s.firstAt = firstAt;
        s.ackUpto = upto;
        s.items = items;
        if (sentN == sent.length) {
            Sent[] n = new Sent[sent.length * 2];
            for (int i = 0; i < sentN; i++) n[i] = sent[(sentHead + i) & (sent.length - 1)];
            sent = n;
            sentHead = 0;
        }
        sent[(sentHead + sentN++) & (sent.length - 1)] = s;
        last = s;
        if (eliciting) {
            inflight += s.size;
            lastEl = now;
            if (silentSince == NEVER) silentSince = now;
        }
        if (num >= PN_MAX) closing = 0;
        if (sentN > 200_000) end(0);
        return p;
    }

    /** cid | pn | body, with the header hidden. */
    static byte[] pack(byte[] cid, long num, byte[] body, int[] maskKey) {
        byte[] p = new byte[HDR + body.length];
        System.arraycopy(cid, 0, p, 0, 8);
        for (int i = 0; i < 4; i++) p[8 + i] = (byte) (num >>> (24 - 8 * i));
        System.arraycopy(body, 0, p, HDR, body.length);
        FastChaPoly.mask(maskKey, p, p.length);
        return p;
    }

    // ============================================================================================ time

    private long pto() {
        return Math.min(2_000_000, (srtt + Math.max(5_000, 4 * rttvar) + 25_000) << Math.min(6, ptoCount));
    }

    private void timers(long now) {
        if (lossAt <= now) detect(now);
        if (inflight > 0 && now >= lastEl + pto()) {
            // everything under way may be gone (dead spot, new network): send the oldest data again
            boolean all = ++ptoCount >= 2;
            int n = 0;
            for (int i = 0; i < sentN; i++) {
                Sent p = sent[(sentHead + i) & (sent.length - 1)];
                if (p.state != S_FLY) continue;
                lose(now, p, false);
                if (++n >= 2 && !all) break;
            }
            probes = all ? 4 : 2;                                // one for every way
            lastEl = now;
        }
        if (silentSince != NEVER && now > silentSince + cfg.idleUs) end(0);
        if (heard && now > lastRx + 1_000_000) {
            heard = false;
            if (inflight == 0) ping = true;
        }
        // the address translation of a mobile network forgets a silent UDP port after ~30 s
        if (now > lastEl + 20_000_000) ping = kept = true;
    }

    long nextTimeout(long now) {
        long t = Math.min(lastEl + 20_000_001, Math.min(ackDue, lossAt));
        if (heard) t = Math.min(t, lastRx + 1_000_001);
        if (inflight > 0 || probes > 0) t = Math.min(t, lastEl + pto());
        if (!again.isEmpty()) t = Math.min(t, (Long) again.peekFirst()[0]);
        if ((!hot.isEmpty() || !bulk.isEmpty()) && inflight < cwnd(now)) t = Math.min(t, pace);
        if (!stepOut && step < STEPS.length && STEPS[step] <= cfg.maxPayload) t = Math.min(t, stepAt);
        if (silentSince != NEVER) t = Math.min(t, silentSince + cfg.idleUs + 1);
        return t;
    }

    /** Microseconds since the first packet after the last confirmed one; 0 = all is well. */
    long silentFor(long now) { return silentSince == NEVER ? 0 : now - silentSince; }

    /** Other ports are used from now on: ask again at once. */
    void ask() { ptoCount = 0; probes = Math.max(probes, 2); }

    void close(int reason) { if (dead < 0) closing = reason; }

    /** Another network: nothing learned on the old path is true any more, but every stream goes on. */
    void moved(long now) {
        for (int i = 0; i < sentN; i++) {
            Sent p = sent[(sentHead + i) & (sent.length - 1)];
            if (p.state == S_FLY) lose(now, p, false);
        }
        bw.clear();
        avg = 0;
        fullBw = 0;
        fullN = 0;
        mode = STARTUP;
        minRtt = 1_000_000;
        minRttAt = now;
        roundRtt = NEVER;
        mss = Math.min(BASE, cfg.maxPayload);
        step = stepFail = 0;
        stepOut = false;
        stepAt = now + 1_000_000;
        pace = 0;
        silentSince = NEVER;
        ask();
    }

    String debug(long now) {
        return "mode=" + mode + " pto=" + ptoCount + " probes=" + probes + " pn=" + pn + " acked=" + largestAcked + " bw=" + maxBw() + " min=" + minRtt + " srtt=" + srtt + " inflight=" + inflight + " cwnd=" + cwnd(now)
                + " mss=" + mss + " loss=" + (int) (loss * 1000) + " low=" + low + "/" + lowBefore + " var=" + rttvar + " avg=" + (long) avg + " game=" + gaming(now) + " careful=" + careful(now) + " streams=" + streams.size() + " flows=" + flows.size();
    }
}
