package com.ajkvpn.kh.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Proxies DNS-over-UDP through one long-lived AJK UDP association per resolver address.
 * Replies are matched to queries by (transaction id + question). Oversized answers are truncated (TC bit) so the
 * resolver retries over TCP, which goes through a normal TCP flow.
 *
 * DNS cache: answers are kept for their TTL (clamped), NXDOMAIN / NODATA briefly. Expired positive answers are
 * served instantly while a refresh runs in the background (also keeps browsing alive if the resolver is slow or
 * unreachable). Identical questions in flight are coalesced into one upstream query.
 */
final class DnsProxy {
    /** The engine the lookups come from: {@link NetStack} (built-in) or {@link LocalSocks} (hev-socks5-tunnel). */
    interface Host {
        Upstream upstream();
        void execute(Runnable task);
        void addDown(long n);
        /** An answer for the client (toIp, toPort) that asked the resolver fromIp:fromPort. */
        void sendUdp(int fromIp, int fromPort, int toIp, int toPort, byte[] data);
    }

    // ---- timers. A DNS tunnel (dns / dns2) answers much slower than a WebSocket / XHTTP one (every lookup is a DNS query
    // across a recursive resolver plus the server's long-poll hold), so on those transports the timers are looser. With
    // the fast ones a lookup that merely took 1-2 s made the proxy declare the tunnel dead and REBUILD it, throwing away
    // every lookup in flight -- and apps such as Facebook / TikTok fire dozens of lookups at once when they start.
    //                                    fast (ws / xhttp)   slow (dns / dns2)
    private final long pendingMs;      //  8000                10000   lookup older than this: answered SERVFAIL
    private final long hedgeMs;        //  800                 2500    slow answer: ask the other resolver (DNS 2) too
    private final long retryMs;        //  1200                4000    still nothing: send the same question again once
    private final long suspectMs;      //  1200                6000    nothing came back at all for this long: probe the tunnel
    private final long probeFailMs;    //  1000                5000    probe unanswered for this long: tunnel is dead, rebuild it
    private final boolean slow;        // dns / dns2 transport
    private final long keepaliveMs;    //  12000               25000   idle tunnel: tiny query so NAT / CDN / server never time it out
    // (servers end a quiet DNS association after 15-20 s; without the shorter one every lookup after a short pause had
    // to build a new tunnel first). Only while the phone is in use: no lookup for this long = the tunnel may go.
    private static final long KEEP_WHILE_USED_MS = 90000;
    private volatile long lastQuery = System.currentTimeMillis();
    private static final int MAX_TRIES = 3;
    private static final byte[] PROBE_Q = probeQuery();                                          // "a.root-servers.net IN A"

    private static byte[] probeQuery() {
        String[] labels = {"a", "root-servers", "net"};
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        b.write(0); b.write(0); b.write(1); b.write(0); b.write(0); b.write(1);
        for (int i = 0; i < 6; i++) b.write(0);
        for (String l : labels) { b.write(l.length()); for (int i = 0; i < l.length(); i++) b.write(l.charAt(i)); }
        b.write(0); b.write(0); b.write(1); b.write(0); b.write(1);
        return b.toByteArray();
    }
    private static final int MAX_REPLY = 1392;       // MTU 1420 - IP / UDP headers

    private static final int MAX_ENTRIES = 1500;
    private static final long MIN_TTL_S = 20, MAX_TTL_S = 1800;
    private static final long NEG_MIN_S = 10, NEG_MAX_S = 60;
    private static final long STALE_MS = 10 * 60 * 1000L;
    private static final java.security.SecureRandom RND = new java.security.SecureRandom();

    private final Host st;
    private final ConcurrentHashMap<Integer, Chan> chans = new ConcurrentHashMap<Integer, Chan>();
    private volatile boolean stopped;
    volatile boolean cacheOn = true;
    /** QUIC is refused, so the hints of an HTTPS / SVCB record (mostly "use HTTP/3") only cost a round trip: answered "none". */
    volatile boolean noHttpsRecords;

    private static final class CacheEntry {
        final byte[] resp; final long at, expire, staleUntil, extS;   // extS: seconds added by the minimum-TTL clamp
        CacheEntry(byte[] r, long at, long expire, long staleUntil, long extS) { resp = r; this.at = at; this.expire = expire; this.staleUntil = staleUntil; this.extS = extS; }
    }
    private static final class Waiter {
        final int ip, port, dIp, id0, id1, rd;
        Waiter(int ip, int port, int dIp, byte[] q) { this.ip = ip; this.port = port; this.dIp = dIp; id0 = q[0]; id1 = q[1]; rd = q[2] & 1; }
    }
    private static final class Flight {
        final long at;
        final ArrayList<Waiter> extra = new ArrayList<Waiter>();
        Flight(long at) { this.at = at; }
    }
    private final LinkedHashMap<String, CacheEntry> cache = new LinkedHashMap<String, CacheEntry>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> e) { return size() > MAX_ENTRIES; }
    };
    private final ConcurrentHashMap<String, Flight> flights = new ConcurrentHashMap<String, Flight>();
    private final ConcurrentHashMap<String, Long> refreshing = new ConcurrentHashMap<String, Long>();
    final AtomicInteger hits = new AtomicInteger(), misses = new AtomicInteger();

    DnsProxy(Host st) {
        this.st = st;
        slow = st.upstream() instanceof AjkClient && (((AjkClient) st.upstream()).profile().isDnsLike() || ((AjkClient) st.upstream()).profile().isVayDns());
        pendingMs = slow ? 10000 : 8000;
        hedgeMs = slow ? 2500 : 800;
        retryMs = slow ? 4000 : 1200;
        suspectMs = slow ? 6000 : 1200;
        keepaliveMs = slow ? 25000 : 12000;
        probeFailMs = slow ? 5000 : 1000;
    }

    private final AtomicInteger failed = new AtomicInteger();

    /** Lookups in a row without any answer. */
    int failedInARow() { return failed.get(); }

    /** When the last lookup of an app came in (System.currentTimeMillis()). */
    long lastQueryAt() { return lastQuery; }

    void clearCache() { synchronized (cache) { cache.clear(); } }

    /** Opens the upstream association to a resolver ahead of the first query. */
    void warm(int dIp) {
        if (stopped) return;
        Chan ch = chans.get(dIp);
        if (ch == null) {
            ch = new Chan(dIp);
            Chan prev = chans.putIfAbsent(dIp, ch);
            if (prev != null) ch = prev;
        }
        ch.warm();
    }

    /** Short reply built from a query: same id and question, no answers, the given rcode (0 = NODATA, 2 = SERVFAIL). */
    private static byte[] shortReply(byte[] q, int rcode) {
        int qe = questionEnd(q);
        byte[] r = Arrays.copyOf(q, qe);
        r[2] = (byte) (0x80 | (q[2] & 0x01));                  // QR, opcode 0, RD copied
        r[3] = (byte) (0x80 | rcode);                          // RA + rcode
        for (int i = 6; i < 12; i++) r[i] = 0;
        return r;
    }

    /** Query type of the (single) question, or -1. */
    private static int qtypeOf(byte[] q) {
        int pos = 12;
        while (pos < q.length) {
            int l = q[pos] & 0xff;
            if (l == 0) { pos++; break; }
            if (l > 63) return -1;
            pos += l + 1;
        }
        return pos + 2 <= q.length ? u16(q, pos) : -1;
    }

    /**
     * A lookup that ran out of time is answered with SERVFAIL right away. Before, it was just forgotten, so the app's
     * resolver sat out its whole timeout and TikTok & co. reported "no internet" although the next try would have worked.
     */
    private void failPending(Pending p) {
        if (p.probe || p.ip == 0) return;
        if (!p.done.compareAndSet(false, true)) return;
        failed.incrementAndGet();
        st.sendUdp(p.from, 53, p.ip, p.port, shortReply(p.q, 2));
        if (p.qk == null) return;
        refreshing.remove(p.qk);
        Flight f = flights.remove(p.qk);
        if (f == null) return;
        ArrayList<Waiter> ws;
        synchronized (f) { ws = new ArrayList<Waiter>(f.extra); f.extra.clear(); }
        for (Waiter w : ws) {
            byte[] c = shortReply(p.q, 2);
            c[0] = (byte) w.id0; c[1] = (byte) w.id1;
            c[2] = (byte) ((c[2] & ~1) | w.rd);
            st.sendUdp(w.dIp, 53, w.ip, w.port, c);
        }
    }

    void query(int cIp, int cPort, int dIp, byte[] q) {
        if (stopped || q.length < 12) return;
        lastQuery = System.currentTimeMillis();
        // IPv6 is not carried through this VPN, so an AAAA question gets an instant "no such record": apps then use IPv4
        // at once instead of trying (and waiting on) an address that can never connect.
        if ((q[2] & 0x80) == 0 && ((q[2] >> 3) & 0xf) == 0 && u16(q, 4) == 1) {
            int qt = qtypeOf(q);
            // dns / dns2 transports: apps (Chrome, TikTok, Facebook ...) send an HTTPS / SVCB record lookup next to every A lookup.
            // Their only use is optional hints (ALPN / ECH) and every one costs a round trip across the slow DNS tunnel, so they
            // get an instant "no such record" too: the app just uses the A answer.
            if (qt == 28 || ((slow || noHttpsRecords) && (qt == 65 || qt == 64))) {
                st.sendUdp(dIp, 53, cIp, cPort, shortReply(q, 0));
                return;
            }
        }
        String qk = null;
        if (cacheOn) {
            qk = keyFor(q);
        }
        long now = System.currentTimeMillis();
        if (qk != null) {
            CacheEntry e;
            synchronized (cache) { e = cache.get(qk); }
            if (e != null) {
                if (now < e.expire) {
                    hits.incrementAndGet();
                    st.sendUdp(dIp, 53, cIp, cPort, fromCache(e, q, now, false));
                    return;
                }
                if (now < e.staleUntil) {                      // expired: answer now, refresh behind the scenes
                    hits.incrementAndGet();
                    st.sendUdp(dIp, 53, cIp, cPort, fromCache(e, q, now, true));
                    refresh(qk, dIp, q, now);
                    return;
                }
                synchronized (cache) { cache.remove(qk); }
            }
            misses.incrementAndGet();
            Flight nf = new Flight(now);
            Flight old = flights.putIfAbsent(qk, nf);
            if (old != null) {
                if (now - old.at < pendingMs) {                 // same question already asked upstream
                    synchronized (old) { old.extra.add(new Waiter(cIp, cPort, dIp, q)); }
                    return;
                }
                flights.put(qk, nf);
            }
        }
        chan(dIp).query(cIp, cPort, q, qk);
    }

    private Chan chan(int dIp) {
        Chan ch = chans.get(dIp);
        if (ch == null) {
            ch = new Chan(dIp);
            Chan prev = chans.putIfAbsent(dIp, ch);
            if (prev != null) ch = prev;
        }
        return ch;
    }

    private void refresh(String qk, int dIp, byte[] q, long now) {
        Long t = refreshing.get(qk);
        if (t != null && now - t < pendingMs) return;
        refreshing.put(qk, now);
        byte[] c = q.clone();
        c[0] = (byte) RND.nextInt(256);
        c[1] = (byte) RND.nextInt(256);
        chan(dIp).query(0, 0, c, qk);
    }

    /** Called every 250 ms by the stack: retries, hedging, dead-tunnel detection, keepalive. */
    void tick(long now) {
        if (stopped) return;
        for (Chan c : chans.values()) {
            for (Pending p : c.collectHedge(now)) {
                Chan alt = null;
                for (Chan o : chans.values()) if (o != c && o.isUp()) { alt = o; break; }
                if (alt != null && alt.submitHedge(p, now)) p.hedged = true;
            }
            c.tick(now);
        }
    }

    /** The phone changed network (Wi-Fi <-> mobile): every DNS tunnel is dead, rebuild them now. */
    void resetAll() {
        if (stopped) return;
        refreshing.clear();
        flights.clear();
        failed.set(0);
        for (Chan c : chans.values()) c.rebuild(false);
    }

    void shutdown() {
        stopped = true;
        for (Chan c : chans.values()) c.closeNow();
        chans.clear();
    }

    private static final class Pending {
        final int ip, port, from;            // client ip/port, and the resolver address the answer must appear to come from
        final long at;                       // first time asked (expiry)
        long sentAt;                         // last time written to a tunnel
        int tries;
        volatile boolean retried, hedged;
        final boolean probe;
        final String qk;
        final byte[] q;
        final java.util.concurrent.atomic.AtomicBoolean done;
        Pending(int ip, int port, int from, long at, String qk, byte[] q, boolean probe, java.util.concurrent.atomic.AtomicBoolean done) {
            this.ip = ip; this.port = port; this.from = from; this.at = at; this.sentAt = at; this.qk = qk; this.q = q;
            this.probe = probe; this.done = done;
        }
    }

    /** id + question section, used to pair a reply with its query. */
    static String keyOf(byte[] d) {
        int pos = 12;
        while (pos < d.length) {
            int l = d[pos] & 0xff;
            if (l == 0) { pos++; break; }
            if (l >= 0xc0) { pos += 2; break; }
            pos += l + 1;
        }
        int end = Math.min(d.length, pos + 4);
        if (end < 12) end = Math.min(d.length, 12);
        try {
            return ((d[0] & 0xff) << 8 | (d[1] & 0xff)) + ":" + new String(d, 12, Math.max(0, end - 12), "ISO-8859-1");
        } catch (java.io.UnsupportedEncodingException e) {
            return String.valueOf(((d[0] & 0xff) << 8) | (d[1] & 0xff));
        }
    }

    private static int questionEnd(byte[] d) {
        int pos = 12;
        while (pos < d.length) {
            int l = d[pos] & 0xff;
            if (l == 0) { pos++; break; }
            if (l >= 0xc0) { pos += 2; break; }
            pos += l + 1;
        }
        return Math.min(d.length, pos + 4);
    }

    // ------------------------------------------------------------------ cache helpers
    private static int u16(byte[] d, int o) { return ((d[o] & 0xff) << 8) | (d[o + 1] & 0xff); }

    private static long u32(byte[] d, int o) {
        return ((long) (d[o] & 0xff) << 24) | ((d[o + 1] & 0xff) << 16) | ((d[o + 2] & 0xff) << 8) | (d[o + 3] & 0xff);
    }

    private static void p32(byte[] d, int o, long v) {
        d[o] = (byte) (v >> 24); d[o + 1] = (byte) (v >> 16); d[o + 2] = (byte) (v >> 8); d[o + 3] = (byte) v;
    }

    /** Position after a (possibly compressed) name, or -1. */
    private static int skipName(byte[] d, int pos) {
        while (pos < d.length) {
            int l = d[pos] & 0xff;
            if (l == 0) return pos + 1;
            if ((l & 0xc0) == 0xc0) return pos + 2 <= d.length ? pos + 2 : -1;
            if (l > 63) return -1;
            pos += l + 1;
        }
        return -1;
    }

    /** Non-zero if q is a plain single-question query we can cache. */
    private static int questionKey(byte[] q) {
        if (q.length < 17 || (q[2] & 0x80) != 0 || ((q[2] >> 3) & 0xf) != 0) return 0;
        if (u16(q, 4) != 1 || u16(q, 6) != 0 || u16(q, 8) != 0) return 0;
        int pos = 12;
        while (true) {
            if (pos >= q.length) return 0;
            int l = q[pos] & 0xff;
            if (l == 0) { pos++; break; }
            if (l > 63) return 0;                     // no compression in a question
            pos += l + 1;
        }
        if (pos + 4 > q.length) return 0;
        int type = u16(q, pos);
        if (type == 251 || type == 252 || type == 255) return 0;     // IXFR / AXFR / ANY
        return pos + 4;
    }

    private static String keyFor(byte[] q) {
        int end = questionKey(q);
        if (end == 0) return null;
        StringBuilder sb = new StringBuilder(end - 12 + 4);
        for (int i = 12; i < end; i++) {
            int c = q[i] & 0xff;
            if (c >= 'A' && c <= 'Z') c += 32;
            sb.append((char) c);
        }
        sb.append(u16(q, 10) > 0 ? 'e' : 'n');          // EDNS or not
        return sb.toString();
    }

    private void store(String qk, byte[] d, long now) {
        if (d.length < 12 || d.length > MAX_REPLY || (d[2] & 0x80) == 0 || (d[2] & 0x02) != 0) return;
        int rcode = d[3] & 0xf;
        if (rcode != 0 && rcode != 3) return;                       // never cache SERVFAIL / REFUSED
        if (u16(d, 4) != 1) return;
        int an = u16(d, 6), ns = u16(d, 8), ar = u16(d, 10);
        int pos = skipName(d, 12);
        if (pos < 0) return;
        pos += 4;
        long posMin = Long.MAX_VALUE, negMin = Long.MAX_VALUE;
        for (int i = 0; i < an + ns + ar; i++) {
            pos = skipName(d, pos);
            if (pos < 0 || pos + 10 > d.length) return;
            int type = u16(d, pos);
            long ttl = u32(d, pos + 4);
            if (ttl > 0x7fffffffL) ttl = 0;
            int rd = u16(d, pos + 8);
            pos += 10 + rd;
            if (pos > d.length) return;
            if (type == 41) continue;                               // OPT pseudo-record
            if (i < an) posMin = Math.min(posMin, ttl);
            else if (i < an + ns) negMin = Math.min(negMin, ttl);
        }
        boolean positive = rcode == 0 && an > 0;
        long ttl;
        if (positive) ttl = Math.max(MIN_TTL_S, Math.min(MAX_TTL_S, posMin == Long.MAX_VALUE ? MIN_TTL_S : posMin));
        else ttl = Math.max(NEG_MIN_S, Math.min(NEG_MAX_S, negMin == Long.MAX_VALUE ? NEG_MAX_S : negMin));
        long exp = now + ttl * 1000L;
        long base = positive ? posMin : negMin;
        long ext = base == Long.MAX_VALUE ? 0 : Math.max(0, ttl - base);
        CacheEntry e = new CacheEntry(d.clone(), now, exp, positive ? exp + STALE_MS : exp, ext);
        synchronized (cache) { cache.put(qk, e); }
    }

    /** A cached answer for query q: new id, RD, original question case, TTLs counted down. */
    private static byte[] fromCache(CacheEntry e, byte[] q, long now, boolean stale) {
        byte[] r = e.resp.clone();
        r[0] = q[0]; r[1] = q[1];
        r[2] = (byte) ((r[2] & ~1) | (q[2] & 1));
        int qe = questionKey(q);
        if (qe > 0 && qe <= r.length) System.arraycopy(q, 12, r, 12, qe - 12);   // keep 0x20 case of this client
        long elapsed = Math.max(0, (now - e.at) / 1000L);
        int an = u16(r, 6), ns = u16(r, 8), ar = u16(r, 10);
        int pos = skipName(r, 12);
        if (pos < 0) return r;
        pos += 4;
        for (int i = 0; i < an + ns + ar; i++) {
            pos = skipName(r, pos);
            if (pos < 0 || pos + 10 > r.length) break;
            int type = u16(r, pos);
            if (type != 41) {
                long ttl = u32(r, pos + 4);
                long left = stale ? 5 : Math.min(Math.max(1, ttl + e.extS - elapsed), Math.max(1, (e.expire - now) / 1000L));
                p32(r, pos + 4, left);
            }
            pos += 10 + u16(r, pos + 8);
        }
        return r;
    }

    private final class Chan {
        private final int dIp;
        private UdpTunnel tunnel;
        private boolean opening;
        private int openNo;                      // the newest opening; an older one that still comes back is thrown away
        private long openAt;

        /** Caller holds the lock. */
        private void startOpen() {
            opening = true;
            openAt = System.currentTimeMillis();
            final int no = ++openNo;
            st.execute(new Runnable() { public void run() { openAndRead(no); } });
        }

        private long lastRx, lastTx;
        private int probeFails;
        private final ArrayList<byte[]> queued = new ArrayList<byte[]>();
        private final HashMap<String, Pending> pending = new HashMap<String, Pending>();

        Chan(int dIp) { this.dIp = dIp; lastRx = lastTx = System.currentTimeMillis(); }

        synchronized boolean isUp() { return tunnel != null; }

        void warm() {
            synchronized (this) {
                if (tunnel != null || opening) return;
                startOpen();
            }
        }

        void query(int cIp, int cPort, byte[] q, String qk) {
            long now = System.currentTimeMillis();
            submit(new Pending(cIp, cPort, dIp, now, qk, q, false, new java.util.concurrent.atomic.AtomicBoolean()));
        }

        /** The same question already asked on another resolver's tunnel: ask here too, first answer wins. */
        boolean submitHedge(Pending o, long now) {
            Pending p = new Pending(o.ip, o.port, o.from, o.at, o.qk, o.q, false, o.done);
            p.hedged = true;
            synchronized (this) {
                if (pending.containsKey(keyOf(p.q))) return false;
            }
            submit(p);
            return true;
        }

        private void prune(long now) {      // caller holds the lock
            for (Iterator<Map.Entry<String, Pending>> it = pending.entrySet().iterator(); it.hasNext(); ) {
                Pending p = it.next().getValue();
                if (now - p.at > pendingMs) { it.remove(); failPending(p); }
            }
        }

        private void submit(Pending p) {
            UdpTunnel t;
            long now = System.currentTimeMillis();
            synchronized (this) {
                prune(now);
                p.sentAt = now;
                p.tries++;
                pending.put(keyOf(p.q), p);
                t = tunnel;
                if (t == null) {
                    queued.add(p.q);
                    if (!opening) startOpen();
                    return;
                }
                lastTx = now;
            }
            try {
                t.send(p.q, 0, p.q.length);
            } catch (IOException e) {
                dropped(t);
            }
        }

        /** Pending queries older than hedgeMs that have a client waiting and were not asked elsewhere yet. */
        ArrayList<Pending> collectHedge(long now) {
            ArrayList<Pending> r = new ArrayList<Pending>();
            synchronized (this) {
                for (Pending p : pending.values())
                    if (!p.probe && p.ip != 0 && !p.hedged && !p.done.get() && now - p.sentAt >= hedgeMs) r.add(p);
            }
            return r;
        }

        void tick(long now) {
            ArrayList<Pending> resend = new ArrayList<Pending>();
            boolean dead = false;
            synchronized (this) {
                prune(now);
                if (tunnel == null) {
                    // Opening failed earlier, or hangs (a server or network that swallows everything): lookups are still
                    // wanted. One that hung blocked every lookup of the phone until it gave up, up to half a minute.
                    if ((!opening || now - openAt > (slow ? 20000 : 6000)) && !pending.isEmpty()) {
                        queued.clear();
                        for (Pending p : pending.values()) { queued.add(p.q); p.sentAt = now; }
                        startOpen();
                    }
                    return;
                }
                Pending probe = null;
                boolean suspect = false;
                for (Pending p : pending.values()) {
                    if (p.probe) { probe = p; continue; }
                    if (lastRx < p.sentAt && now - p.sentAt >= suspectMs) suspect = true;
                    if (!p.retried && !p.done.get() && now - p.sentAt >= retryMs) resend.add(p);
                }
                if (probe != null) {
                    if (lastRx < probe.sentAt && now - probe.sentAt >= probeFailMs) {
                        // a tunnel is only declared dead when real lookups are stuck too, or two keepalives in a row got nothing
                        pending.remove(keyOf(probe.q));
                        probeFails++;
                        if (suspect || probeFails >= 2) dead = true;
                    }
                } else if (suspect || (pending.isEmpty() && now - Math.max(lastRx, lastTx) >= keepaliveMs
                        && (slow || now - lastQuery < KEEP_WHILE_USED_MS))) {
                    byte[] q = PROBE_Q.clone();
                    q[0] = (byte) RND.nextInt(256); q[1] = (byte) RND.nextInt(256);
                    resend.add(null);                                // marker: send a probe after the lock is released
                }
            }
            if (dead) { rebuild(true); return; }
            for (Pending p : resend) {
                if (p == null) {
                    byte[] q = PROBE_Q.clone();
                    q[0] = (byte) RND.nextInt(256); q[1] = (byte) RND.nextInt(256);
                    submit(new Pending(0, 0, dIp, now, null, q, true, new java.util.concurrent.atomic.AtomicBoolean()));
                } else {
                    p.retried = true;
                    resubmit(p);
                }
            }
        }

        private void resubmit(Pending p) {
            UdpTunnel t;
            long now = System.currentTimeMillis();
            synchronized (this) {
                t = tunnel;
                if (t == null) return;
                p.sentAt = now; p.tries++; lastTx = now;
            }
            try { t.send(p.q, 0, p.q.length); } catch (IOException e) { dropped(t); }
        }

        /** Throws the current tunnel away and opens a new one; queries that are still wanted are sent again on it. */
        void rebuild(boolean keepQueries) {
            UdpTunnel t;
            long now = System.currentTimeMillis();
            synchronized (this) {
                t = tunnel;
                tunnel = null;
                queued.clear();
                for (Iterator<Map.Entry<String, Pending>> it = pending.entrySet().iterator(); it.hasNext(); ) {
                    Pending p = it.next().getValue();
                    if (!keepQueries || p.probe || p.tries >= MAX_TRIES || now - p.at > pendingMs) { it.remove(); failPending(p); if (p.qk != null && p.ip != 0) { flights.remove(p.qk); refreshing.remove(p.qk); } continue; }
                    p.sentAt = now; p.retried = false;
                    queued.add(p.q);
                }
                lastRx = lastTx = now;
                probeFails = 0;
                // after a network change also when one is being opened: that one belongs to the old network
                if (!stopped && (!keepQueries || !opening && !queued.isEmpty())) startOpen();
            }
            if (t != null) {
                final UdpTunnel old = t;
                st.execute(new Runnable() { public void run() { old.close(); } });      // can wait seconds on a dead path
            }
        }

        /** Writing to / reading from the current tunnel failed. */
        private void dropped(UdpTunnel t) {
            boolean cur;
            synchronized (this) { cur = tunnel == t; }
            if (cur) rebuild(true); else t.close();
        }

        private void openAndRead(int no) {
            UdpTunnel t;
            try {
                t = st.upstream().openUdp(Pkt.ip(dIp), 53);
            } catch (Throwable e) {
                synchronized (this) { if (no == openNo) { opening = false; queued.clear(); } }
                return;                                  // tick() tries again while queries are still wanted
            }
            ArrayList<byte[]> q;
            synchronized (this) {
                if (stopped || no != openNo) {
                    if (no == openNo) opening = false;
                    final UdpTunnel late = t;
                    st.execute(new Runnable() { public void run() { late.close(); } });
                    return;
                }
                tunnel = t;
                opening = false;
                lastRx = lastTx = System.currentTimeMillis();
                q = new ArrayList<byte[]>(queued);
                queued.clear();
            }
            try {
                for (byte[] d : q) t.send(d, 0, d.length);
                byte[] d;
                while ((d = t.recv()) != null) deliver(d);
            } catch (Throwable ignored) {
            } finally {
                boolean cur;
                synchronized (this) { cur = tunnel == t; }
                if (cur && !stopped) rebuild(true); else t.close();
            }
        }

        private void deliver(byte[] d) {
            if (d.length < 12) return;
            Pending p;
            synchronized (this) {
                lastRx = System.currentTimeMillis();
                probeFails = 0;
                failed.set(0);
                p = pending.remove(keyOf(d));
            }
            if (p == null) return;
            if (!p.done.compareAndSet(false, true)) return;       // the other resolver answered first
            long now = System.currentTimeMillis();
            boolean cut = false;
            if (d.length > MAX_REPLY) {
                int qe = questionEnd(d);
                byte[] tr = Arrays.copyOf(d, qe);
                tr[2] |= 0x02;                       // TC
                for (int i = 6; i < 12; i++) tr[i] = 0;
                tr[6] = 0; tr[7] = 0;
                d = tr;
                cut = true;
            }
            if (p.qk != null) {
                if (!cut && cacheOn) store(p.qk, d, now);
                refreshing.remove(p.qk);
                Flight f = flights.remove(p.qk);
                if (f != null) {
                    ArrayList<Waiter> ws;
                    synchronized (f) { ws = new ArrayList<Waiter>(f.extra); f.extra.clear(); }
                    for (Waiter w : ws) {
                        byte[] c = d.clone();
                        c[0] = (byte) w.id0; c[1] = (byte) w.id1;
                        c[2] = (byte) ((c[2] & ~1) | w.rd);
                        st.addDown(c.length);
                        st.sendUdp(w.dIp, 53, w.ip, w.port, c);
                    }
                }
            }
            if (p.ip == 0) return;                   // background refresh / probe: nobody is waiting
            st.addDown(d.length);
            st.sendUdp(p.from, 53, p.ip, p.port, d);
        }

        void closeNow() {
            UdpTunnel t;
            synchronized (this) { t = tunnel; tunnel = null; }
            if (t != null) t.close();
        }
    }
}
