package com.ajkvpn.kh.core;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * AJKDNS / AJKDNS2 client stream: the AJK handshake/framing are unchanged, only the byte stream is DNS.
 * Wire-compatible with ajk/dns.py + ajk/dns2.py. Both transports share the same reliable engine below --
 * only the query name framing differs:
 *
 * <pre>
 *   AJKDNS  (type=dns)   query  &lt;base32(sid|seq|ack|flags|data) split into labels&gt;.t.&lt;zone&gt;        TXT, DNSKEY or NULL
 *   AJKDNS2 (type=dns2)  query  &lt;base32(sid|seq|ack|flags|data) split into labels&gt;.&lt;tag&gt;.&lt;decoy&gt;    TXT, DNSKEY or NULL
 *   answer               TXT "base64(...)" or DNSKEY flags(2)|protocol(1)|algorithm(253)|base64(...) or NULL raw(...)
 * </pre>
 *
 * AJKDNS2 needs no owned domain and no NS delegation: the client dials the server's own IP directly on UDP and
 * the trailing two labels are a decoy domain (never read by the server).
 *
 * Reliable engine (mirror of ajk/dns.py {@code Reliable}, same behaviour, same constants):
 * <ul>
 *   <li>cumulative ACK + selective ACK ranges (FLAG_SACK on ack-only packets; peers that predate it ignore them);</li>
 *   <li>RACK-style loss detection (a chunk is lost when one sent a reordering window LATER was acknowledged), tail
 *       loss probes, RTO only as a last resort -- a loss is repaired in about one RTT and the window keeps sliding;</li>
 *   <li>RTT sampled per chunk (never from chunks that merely waited behind a hole), so one loss cannot inflate the RTO;</li>
 *   <li>window shrinks only on a high measured loss rate or a standing queue, never for isolated random drops;</li>
 *   <li>downlink poll pipe sized from the measured rate x path RTT, polls tracked exactly by DNS transaction id.</li>
 * </ul>
 */
final class DnsStream implements Stream {
    private static final int WINDOW = 512;           // per-session ceiling for chunks in flight (the window starts small and ramps)
    private static final int CWND0 = 24;
    private static final double CWND_MIN = 16.0;
    private static final int BURST = 32;             // max packets per send round (uplink)
    private static final int PIPE = 1024;            // per-session ceiling for polls in flight; the real value adapts to the link
    // ---- ONE budget for the whole app. VayDNS carries every app connection inside a single session with at most 16 polls
    // in flight, so it can never flood the resolver. Here every app connection is its own session, and Facebook / TikTok open
    // dozens at once: with per-session ceilings only, 10 busy sessions asked for 10 x 1000+ queries per round trip, the resolver
    // (or the carrier in front of it) rate-limited, answers vanished, every session retransmitted and all of them crawled.
    // The sessions that are actually moving data now SHARE these totals (see shareOfPipe / shareOfWindow).
    // The totals below are the most the whole app may have in flight. They are multiplied by a common factor (G_SCALE) that
    // follows the loss seen by ALL sessions: it backs off fast when polls / chunks start to vanish (resolver or carrier rate
    // limit) and creeps back up while everything is answered. So the app finds the capacity of the path by itself, whatever
    // resolver or operator is in front of it, instead of every session probing it separately.
    private static final int TOTAL_PIPE = 768;       // downlink polls in flight, all sessions together (at scale 1.0)
    private static final int TOTAL_WINDOW = 768;     // uplink data queries in flight, all sessions together (at scale 1.0)
    private static final double SCALE0 = 1.0, SCALE_MIN = 0.15;   // was 0.06: 46 polls for the whole app, far too few to recover
    /** Seconds after the last cut before the common factor creeps back up even when there is little traffic to judge by. */
    private static final double SCALE_HEAL_S = 3.0;
    /** The shared UDP socket is replaced for new sessions after this long: some carriers slow down one long-lived UDP flow. */
    private static final double HUB_MAX_AGE_S = 180.0;
    private static final double ADAPT_S = 0.30;      // how often the common factor is re-evaluated
    private static final double LOSS_HI = 0.08, LOSS_LO = 0.02;
    private static final int MIN_PIPE = 6;           // a session always keeps this much so it can never starve
    private static final int MIN_WINDOW = 12;
    private static final double ACTIVE_S = 2.0;      // a session counts as "active" for this long after it last moved data
    private static final int PIPE0 = 16;
    // One data answer releases at most this many new polls. Without the cap a tiny reply topped the session up to PIPE0 (16)
    // polls at once; with many app connections that was a flood of queries that all came back empty.
    private static final int POLL_RAMP = 4;
    private static final int EDNS_SIZE = 1232;       // advertised UDP size: lets the server answer with ~700 bytes
    private static final int MAX_RETRIES = 40;
    private static final int LATE_MAX = 8192;
    private static final int SACK_BLOCKS = 40;
    private static final double RTO0 = 0.50, RTO_MIN = 0.20, RTO_MAX = 3.0;     // recursive-resolver paths jitter: tight timers caused spurious resends
    private static final double POLL = 0.05;         // idle poll interval
    private static final double HOLD = 0.25;         // server long-poll hold
    private static final double STALE = 90.0;      // a stream that heard nothing (not even an empty poll answer) this long is dead: fail it so the app opens a fresh one
    private static final double LOSS_CUT = 0.03;     // epoch loss rate above which the window shrinks
    private static final double CA_GAIN = 0.25;
    private static final long MASK = 0xffffffffL;

    /** DNS sessions open right now (one per app connection). Used to share the DNS path fairly: see {@link #pollGap}. */
    /** Path RTT remembered across sessions (smoothed, seconds; -1 = unknown). A new session starts with its timers and window sized for it,
     *  instead of the 0.5 s / 0.35 s first-flight guesses that fire BEFORE the first answer on a 300-700 ms path and cut the window. */
    private static volatile double G_RTT = -1;
    private static final AtomicInteger LIVE = new AtomicInteger();
    /** Sessions that moved data in the last ACTIVE_S seconds: they split TOTAL_PIPE / TOTAL_WINDOW between them. */
    private static final AtomicInteger ACTIVE = new AtomicInteger();
    /** Answers received / lost, counted over all sessions (polls and data chunks). Drives G_SCALE. */
    private static final java.util.concurrent.atomic.AtomicLong G_OK = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong G_LOSS = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong G_NEXT_MS = new java.util.concurrent.atomic.AtomicLong();
    private static final long[] G_SEEN = new long[2];          // ok / loss counts at the last evaluation (guarded by G_SEEN)
    private static volatile double G_SCALE = SCALE0;
    private static volatile double G_CUT_AT = 0;            // when G_SCALE was last cut (seconds, now())

    /**
     * The phone moved to another network (or the VPN was started again): what was learned about the old path is wrong now.
     * An RTT measured on a bad network made every new session start with long timers and a small first flight, and an
     * outage (lots of "loss" while nothing could get through) pushed the shared scale down to its minimum, so dns / dns2 stayed
     * slow until the app was restarted. Both are reset, and new sessions get a fresh UDP socket on the new network.
     */
    static void resetPath() {
        G_RTT = -1;
        G_SCALE = SCALE0;
        G_CUT_AT = 0;
        synchronized (G_SEEN) { G_SEEN[0] = G_OK.get(); G_SEEN[1] = G_LOSS.get(); }
        Hub.retireAll();
    }

    /** Re-evaluates the common factor at most every ADAPT_S seconds (whichever session gets here first does it). */
    private static void adapt(double t) {
        long ms = (long) (t * 1000.0);
        long nx = G_NEXT_MS.get();
        if (ms < nx || !G_NEXT_MS.compareAndSet(nx, ms + (long) (ADAPT_S * 1000.0))) return;
        long ok = G_OK.get(), loss = G_LOSS.get();
        long dOk, dLoss;
        synchronized (G_SEEN) {
            dOk = ok - G_SEEN[0];
            dLoss = Math.max(0L, loss - G_SEEN[1]);
            G_SEEN[0] = ok;
            G_SEEN[1] = loss;
        }
        long n = dOk + dLoss;
        double sc = G_SCALE;
        if (n < 30) {
            // Too few answers to judge. Before, the factor then stayed where the last bad moment left it -- a short outage
            // or a burst of loss pushed it to the minimum and light browsing never produced the 30 answers per 0.3 s it needed
            // to climb back: dns / dns2 stayed slow for the rest of the connection. Now it heals with time.
            if (sc < 1.0 && t - G_CUT_AT > SCALE_HEAL_S) G_SCALE = Math.min(1.0, sc + 0.05);
            return;
        }
        double rate = (double) dLoss / (double) n;
        if (rate > LOSS_HI) { sc = Math.max(SCALE_MIN, sc * 0.6); G_CUT_AT = t; }
        else if (rate < LOSS_LO) sc = Math.min(1.0, sc + 0.1);
        else if (t - G_CUT_AT > SCALE_HEAL_S) sc = Math.min(1.0, sc + 0.02);   // steady light loss (2-8 %) no longer pins it low
        G_SCALE = sc;
    }

    private static final int FLAG_DATA = 0x01;
    private static final int FLAG_ACK = 0x02;
    private static final int FLAG_FIN = 0x04;
    private static final int FLAG_SACK = 0x08;

    private static final int S_INFL = 0, S_SACK = 1, S_LOST = 2;

    private static final int QTYPE_TXT = 16;
    private static final int QTYPE_DNSKEY = 48;
    private static final int QTYPE_NULL = 10;         // raw bytes, no base64 -- fastest, but some resolvers/middleboxes drop it
    private static final int DNSKEY_FLAGS = 0x0100;   // zone key
    private static final int DNSKEY_PROTOCOL = 3;
    private static final int DNSKEY_ALGORITHM = 253;  // private/experimental: AJKDNS

    private static final String B32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private static final char[] B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static final SecureRandom RND = new SecureRandom();
    private static final byte[] EMPTY = new byte[0];

    // AJKDNS2 only: cosmetic decoy domains -- never resolved, carry no data. Mirrors ajk/dns2.py's _FAKE_HOSTS.
    private static final String[] FAKE_HOSTS = {
        "googleapis.com", "gstatic.com", "cloudflare.com", "akamaiedge.net",
        "fastly.net", "msedge.net", "amazonaws.com", "office.net", "apple.com",
        "icloud.com",
    };
    private static final java.util.regex.Pattern TAG_RE = java.util.regex.Pattern.compile("^[a-z0-9]{3,16}$");

    private static double now() { return System.nanoTime() / 1e9; }

    private static final class Rec {
        final byte[] data;
        double sent;
        int tries;
        int state = S_INFL;
        Rec(byte[] d) { data = d; }
    }

    private static final class Out {
        final byte[] pkt;
        final int txid;                    // >= 0: DNS transaction id to use (polls); -1: random
        Out(byte[] p, int t) { pkt = p; txid = t; }
    }

    private static final class Packet {
        byte[] sid;
        long seq, ack;
        int flags;
        byte[] data;
    }

    private final byte[] sid = new byte[4];
    private final boolean dns2;                 // type=dns2 (AJKDNS2): no owned domain / NS record needed
    private final String zone;                  // type=dns: NS-delegated zone
    private final String tag;                   // type=dns2: short local token (never resolved, matched server-side)
    private final int qtype;
    private final InetSocketAddress resolver;
    private final DatagramSocket socket;
    private final int chunk;                    // payload bytes per query, sized to the zone

    // ---- everything below is guarded by [this]
    // receive side
    private byte[] rx = new byte[256];
    private int rxLen = 0;
    private long rxNext = 0;
    private final TreeMap<Long, byte[]> late = new TreeMap<Long, byte[]>();
    // send side
    private final HashMap<Long, Rec> pending = new HashMap<Long, Rec>();   // contiguous from una
    private long una = 0, sndNew = 0, txNext = 0;
    private int inflight = 0, nsack = 0;
    private final ArrayDeque<Long> rtq = new ArrayDeque<Long>();
    private long hiSack = -1;
    private double cwnd = CWND0, ssthresh = WINDOW;
    private double srtt = -1, rttvar = 0, minRtt = -1, minRttAt = 0, rttFast = -1;
    private double rackSent = 0;
    private int reoN = 0;
    private double lastSpur = 0;
    private boolean sackPeer = false;
    private double lastAck, backoffBase = 0;
    private int backoff = 0;
    private double lastScan = 0, lastProbe = 0;
    private double epStart;
    private int epAcked = 0, epLost = 0;
    private final ArrayDeque<Double> rates = new ArrayDeque<Double>();
    private long dupAck = -1;
    private int dups = 0;
    // poll pipe
    private final LinkedHashMap<Integer, Double> polls = new LinkedHashMap<Integer, Double>();
    // polls no longer counted as in flight whose answer may still arrive: kept only to MEASURE the path RTT (see pollsOut)
    private final LinkedHashMap<Integer, Double> latePolls = new LinkedHashMap<Integer, Double>();
    // polls that are now old enough to be a REAL loss (longer than the server hold + 2 RTT): counted in G_LOSS, un-counted if the answer shows up
    private final LinkedHashMap<Integer, Double> lostPolls = new LinkedHashMap<Integer, Double>();
    private int txidNext = RND.nextInt() & 0xffff;
    private double pollRtt = -1, pollMin = -1, pollMinAt = 0;
    private double pipe = PIPE0, pipePeak = 0, peakT = 0, winT0 = 0, ratePrev = 0;
    private int winCnt = 0;
    private double lastDataRx = 0, lastPoll = 0, lastAct = 0;      // lastAct: last real data either way (idle poll back-off)
    private double lastWr = 0;                                      // last time the app wrote data (a later answer has not come yet = still waiting)
    private boolean counted;                                        // this stream is included in LIVE
    private boolean activeCounted;                                  // this stream is included in ACTIVE
    private double activeUntil;
    private final ArrayList<Out> outbox = new ArrayList<Out>();
    // state
    private boolean eof = false, dead = false, closed = false, finSent = false;
    private IOException err = null;
    private double lastRx;

    private final Object wakeLock = new Object();
    private boolean wakeFlag = false;
    private final Thread sendT;
    private final Hub hub;                      // one UDP socket + one receive thread for all sessions

    /** Priority session: carries the app's own DNS lookups (UDP command). Not part of the shared budget and never backs off. */
    private final boolean prio;

    DnsStream(Profile p) throws IOException { this(p, false); }

    DnsStream(Profile p, boolean priority) throws IOException {
        prio = priority;
        dns2 = p.isDns2();
        if (dns2) {
            zone = null;
            tag = normTag(p.host);
            chunk = maxChunkDns2(tag);
        } else {
            zone = normZone(p.host);
            tag = null;
            chunk = maxChunk(zone);
        }
        qtype = qtypeFromDnsType(p.dnsType);
        String addr = p.dnsHost() == null ? "" : p.dnsHost().trim();      // custom resolver (host:port) or address
        if (addr.startsWith("[") && addr.endsWith("]")) addr = addr.substring(1, addr.length() - 1);
        InetAddress ip;
        try {
            ip = InetAddress.getByName(addr);
        } catch (Exception e) {
            throw new IOException("bad DNS resolver address: " + addr);
        }
        resolver = new InetSocketAddress(ip, p.dnsPort());
        RND.nextBytes(sid);
        double t = now();
        lastRx = t;
        lastAck = t;
        epStart = t;
        lastAct = t;
        double g0 = G_RTT;
        if (g0 > 0.2) cwnd = Math.min(96.0, CWND0 * Math.min(4.0, g0 / 0.15));   // long path: a bigger first flight (slow start costs one RTT per doubling)
        // Both dns and dns2: ONE UDP socket and ONE receive thread for all sessions. Apps like TikTok open dozens of
        // connections; a socket + thread each looks like a flood to carriers. Answers are routed by session id.
        hub = Hub.acquire(resolver, qtype);
        socket = hub.sock;
        hub.register(sid, this);
        sendT = new Thread(new Runnable() { public void run() { sendLoop(); } }, "ajk-dns-send");
        sendT.setDaemon(true);
        counted = !prio;
        if (counted) LIVE.incrementAndGet();
        sendT.start();
    }

    /**
     * AJKDNS2 shared UDP socket. One per resolver address + record type. Answers are routed to the session by the 4-byte
     * session id inside the AJK packet. If the socket breaks, every session on it fails (the app reconnects on a new socket).
     */
    private static final class Hub {
        private static final HashMap<String, Hub> HUBS = new HashMap<String, Hub>();
        final DatagramSocket sock;
        private final String key;
        private final int qtype;
        private final HashMap<Integer, DnsStream> map = new HashMap<Integer, DnsStream>();
        private boolean retired;
        private int users;
        private final double born = now();

        private Hub(String key, InetSocketAddress addr, int qtype) throws IOException {
            this.key = key;
            this.qtype = qtype;
            sock = new DatagramSocket();
            try { sock.setReceiveBufferSize(16 * 1024 * 1024); } catch (Exception ignored) {}
            try { sock.setSendBufferSize(16 * 1024 * 1024); } catch (Exception ignored) {}
            Thread t = new Thread(new Runnable() { public void run() { loop(); } }, "ajk-dns2-hub");
            t.setDaemon(true);
            t.start();
        }

        static Hub acquire(InetSocketAddress addr, int qtype) throws IOException {
            String k = addr.getAddress().getHostAddress() + ":" + addr.getPort() + "/" + qtype;
            synchronized (HUBS) {
                Hub h = HUBS.get(k);
                // old socket: new sessions get a fresh one (new source port, new NAT mapping); current sessions keep theirs
                if (h != null && !h.retired && now() - h.born > HUB_MAX_AGE_S) {
                    h.retired = true;
                    HUBS.remove(k);
                    if (h.users <= 0) h.sock.close();
                    h = null;
                }
                if (h == null || h.retired) {
                    h = new Hub(k, addr, qtype);
                    HUBS.put(k, h);
                }
                h.users++;                              // counted now so the socket is not closed between acquire and register
                return h;
            }
        }

        private static int idOf(byte[] sid) {
            return ((sid[0] & 0xff) << 24) | ((sid[1] & 0xff) << 16) | ((sid[2] & 0xff) << 8) | (sid[3] & 0xff);
        }

        void register(byte[] sid, DnsStream s) {
            synchronized (HUBS) { map.put(idOf(sid), s); }
        }

        void release(byte[] sid, DnsStream s) {
            synchronized (HUBS) {
                if (map.get(idOf(sid)) == s) map.remove(idOf(sid));
                if (--users <= 0) {
                    retired = true;
                    if (HUBS.get(key) == this) HUBS.remove(key);
                    sock.close();
                }
            }
        }

        static void retireAll() {
            synchronized (HUBS) {
                for (Hub h : HUBS.values()) h.retired = true;
                HUBS.clear();
            }
        }

        /** Stop handing this socket to new sessions (current ones keep it until they close). */
        void retire() {
            synchronized (HUBS) {
                retired = true;
                if (HUBS.get(key) == this) HUBS.remove(key);
            }
        }

        private void loop() {
            byte[] buf = new byte[8192];
            while (true) {
                DatagramPacket dp;
                try {
                    dp = new DatagramPacket(buf, buf.length);
                    sock.receive(dp);
                } catch (IOException e) {
                    if (sock.isClosed()) return;
                    retire();
                    ArrayList<DnsStream> all;
                    synchronized (HUBS) { all = new ArrayList<DnsStream>(map.values()); }
                    for (DnsStream s : all) s.fail(e);
                    return;
                }
                try {
                    byte[] d = Arrays.copyOf(dp.getData(), dp.getLength());
                    byte[] txt = parseAnswer(d, qtype);
                    if (txt == null || d.length < 2) continue;
                    Packet p = parsepkt(qtype == QTYPE_NULL ? txt : b64decode(txt));
                    DnsStream s;
                    synchronized (HUBS) { s = map.get(idOf(p.sid)); }
                    if (s != null) s.onPacket(p, ((d[0] & 0xff) << 8) | (d[1] & 0xff));
                } catch (IOException ignored) {
                    // one foreign / hijacked answer: drop it, keep every other session alive
                } catch (RuntimeException ignored) {
                    // malformed DNS traffic: keep listening
                }
            }
        }
    }

    // ------------------------------------------------------------------ DNS codec

    private static int qtypeFromDnsType(String value) throws IOException {
        String t = Profile.normDnsType(value);
        if (Profile.DNS_TYPE_DNSKEY.equals(t)) return QTYPE_DNSKEY;
        if (Profile.DNS_TYPE_NULL.equals(t)) return QTYPE_NULL;
        return QTYPE_TXT;
    }

    private static String normZone(String raw) throws IOException {
        String z = raw == null ? "" : raw.trim();
        while (z.startsWith(".")) z = z.substring(1);
        while (z.endsWith(".")) z = z.substring(0, z.length() - 1);
        if (z.isEmpty() || z.length() > 200 || z.contains(".."))
            throw new IOException("DNS zone is invalid (set host to the delegated zone)");
        for (int i = 0; i < z.length(); i++) {
            char c = z.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.';
            if (!ok) throw new IOException("DNS zone is invalid (set host to the delegated zone)");
        }
        return z.toLowerCase(Locale.US);
    }

    /** Largest upstream payload whose query name still fits 250 chars for this zone. */
    private static int maxChunk(String zone) {
        int budget = 250 - zone.length() - 3;
        for (int d = 160; d > 0; d--) {
            int b = ((13 + d) * 8 + 4) / 5;
            int labels = (b + 59) / 60;
            if (b + labels - 1 <= budget) return d;
        }
        return 16;
    }

    /** AJKDNS2: a short local token (never a domain, never checked against DNS); only has to match server config. */
    private static String normTag(String raw) throws IOException {
        String t = raw == null ? "" : raw.trim().toLowerCase(Locale.US);
        if (!TAG_RE.matcher(t).matches())
            throw new IOException("AJKDNS2 tag is invalid (set Host to the tag from your link: 3-16 lowercase letters/digits)");
        return t;
    }

    private static int ceilDiv(int a, int b) { return (a + b - 1) / b; }

    /** Largest upstream payload whose AJKDNS2 query name (b32 data + tag + longest decoy domain) still fits 250 chars. */
    private static int maxChunkDns2(String tag) {
        int maxHost = 0;
        for (String h : FAKE_HOSTS) maxHost = Math.max(maxHost, h.length());
        int budget = 250 - tag.length() - (maxHost + 2) - 2;
        for (int d = 160; d > 0; d--) {
            int b = ceilDiv((13 + d) * 8, 5);
            int labels = ceilDiv(b, 60);
            if (b + labels - 1 <= budget) return d;
        }
        return 16;
    }

    private static String b32(byte[] d) {
        StringBuilder sb = new StringBuilder((d.length * 8 + 4) / 5);
        int bits = 0, nbits = 0;
        for (byte b : d) {
            bits = (bits << 8) | (b & 0xff);
            nbits += 8;
            while (nbits >= 5) {
                nbits -= 5;
                sb.append(B32.charAt((bits >>> nbits) & 31));
            }
        }
        if (nbits > 0) sb.append(B32.charAt((bits << (5 - nbits)) & 31));
        return sb.toString();
    }

    private static String qnameFromRaw(byte[] raw, String zone) {
        String b = b32(raw);
        StringBuilder sb = new StringBuilder(b.length() + zone.length() + 8);
        for (int i = 0; i < b.length(); i += 60) {
            if (i > 0) sb.append('.');
            sb.append(b, i, Math.min(i + 60, b.length()));
        }
        return sb.append(".t.").append(zone).toString();
    }

    /** AJKDNS2: <base32 data>.<tag>.<random decoy domain> -- no zone/NS, just this inbound's local tag. */
    private String qnameFromRawDns2(byte[] raw) {
        String b = b32(raw).toLowerCase(Locale.US);
        StringBuilder sb = new StringBuilder(b.length() + tag.length() + 24);
        for (int i = 0; i < b.length(); i += 60) {
            if (i > 0) sb.append('.');
            sb.append(b, i, Math.min(i + 60, b.length()));
        }
        String decoy = FAKE_HOSTS[RND.nextInt(FAKE_HOSTS.length)];
        return sb.append('.').append(tag).append('.').append(decoy).toString();
    }

    private static void p16(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 8);
        b[off + 1] = (byte) v;
    }

    private static void p32(byte[] b, int off, long v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static int u16(byte[] b, int off) throws IOException {
        if (off + 2 > b.length) throw new IOException("short DNS answer");
        return ((b[off] & 0xff) << 8) | (b[off + 1] & 0xff);
    }

    private static long u32(byte[] b, int off) throws IOException {
        if (off + 4 > b.length) throw new IOException("short AJKDNS packet");
        return ((long) (b[off] & 0xff) << 24) | ((long) (b[off + 1] & 0xff) << 16)
                | ((long) (b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    private static byte[] encName(String name) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String[] labels = name.split("\\.", -1);
        for (String label : labels) {
            if (label.isEmpty()) continue;
            byte[] b = label.getBytes("US-ASCII");
            if (b.length > 63) throw new IOException("DNS label too long");
            out.write(b.length);
            out.write(b, 0, b.length);
        }
        out.write(0);
        return out.toByteArray();
    }

    private static int skipName(byte[] d, int off) throws IOException {
        if (off + 1 < d.length && (d[off] & 0xc0) == 0xc0) return off + 2;
        int jumps = 0;
        while (true) {
            if (off >= d.length) throw new IOException("bad DNS name");
            int n = d[off] & 0xff;
            if ((n & 0xc0) == 0xc0) {
                if (off + 1 >= d.length) throw new IOException("bad DNS pointer");
                off = ((n & 0x3f) << 8) | (d[off + 1] & 0xff);
                if (++jumps > 16 || off >= d.length) throw new IOException("bad DNS pointer");
                continue;
            }
            off++;
            if (n == 0) return off;
            if ((n & 0xc0) != 0 || off + n > d.length) throw new IOException("bad DNS name");
            off += n;
        }
    }

    private static byte[] query(int txid, String qname, int qtype) throws IOException {
        byte[] name = encName(qname);
        byte[] out = new byte[12 + name.length + 4 + 11];
        p16(out, 0, txid & 0xffff);
        p16(out, 2, 0x0100);                     // RD
        p16(out, 4, 1);                          // QD
        p16(out, 10, 1);                         // AR: EDNS0 OPT
        System.arraycopy(name, 0, out, 12, name.length);
        p16(out, 12 + name.length, qtype);       // TXT / DNSKEY
        p16(out, 14 + name.length, 1);           // IN
        int o = 16 + name.length;                // OPT: root name, type 41, class = UDP size, ttl 0, rdlen 0
        out[o] = 0;
        p16(out, o + 1, 41);
        p16(out, o + 3, EDNS_SIZE);
        return out;
    }

    /** Base64 AJK packet from the first AJKDNS answer, or null when the DNS answer is not ours. */
    private static byte[] parseAnswer(byte[] d, int qtype) {
        if (d.length < 12) return null;
        try {
            int flags = u16(d, 2), qd = u16(d, 4), an = u16(d, 6);
            if ((flags & 0x8000) == 0 || an < 1) return null;
            int off = 12;
            for (int i = 0; i < qd; i++) off = skipName(d, off) + 4;
            for (int i = 0; i < an; i++) {
                off = skipName(d, off);
                if (off + 10 > d.length) return null;
                int typ = u16(d, off);
                int rdlen = u16(d, off + 8);
                off += 10;
                int end = Math.min(off + rdlen, d.length);
                if (typ == QTYPE_TXT && qtype == QTYPE_TXT && off < end) {
                    ByteArrayOutputStream txt = new ByteArrayOutputStream();   // all character-strings, joined
                    int o = off;
                    while (o < end) {
                        int n = d[o] & 0xff;
                        if (o + 1 + n > end) break;
                        txt.write(d, o + 1, n);
                        o += 1 + n;
                    }
                    if (txt.size() > 0) return txt.toByteArray();
                }
                if (typ == QTYPE_DNSKEY && qtype == QTYPE_DNSKEY && off + 4 < end
                        && (d[off + 2] & 0xff) == DNSKEY_PROTOCOL && (d[off + 3] & 0xff) == DNSKEY_ALGORITHM) {
                    return Arrays.copyOfRange(d, off + 4, end);
                }
                if (typ == QTYPE_NULL && qtype == QTYPE_NULL && off < end) {
                    return Arrays.copyOfRange(d, off, end);
                }
                off = end;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static byte[] b64decode(byte[] src) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(src.length * 3 / 4);
        int buf = 0, bits = 0;
        for (byte b : src) {
            int c = b & 0xff;
            if (c == '=') break;
            if (c == '\r' || c == '\n' || c == ' ' || c == '\t') continue;
            int v;
            if (c >= 'A' && c <= 'Z') v = c - 'A';
            else if (c >= 'a' && c <= 'z') v = c - 'a' + 26;
            else if (c >= '0' && c <= '9') v = c - '0' + 52;
            else if (c == '+') v = 62;
            else if (c == '/') v = 63;
            else throw new IOException("bad base64 in DNS answer");
            buf = (buf << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buf >> bits) & 0xff);
            }
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------------ packets
    private byte[] mkpkt(long seq, long ack, int flags, byte[] data) {
        byte[] out = new byte[13 + data.length];
        System.arraycopy(sid, 0, out, 0, 4);
        p32(out, 4, seq & MASK);
        p32(out, 8, ack & MASK);
        out[12] = (byte) flags;
        System.arraycopy(data, 0, out, 13, data.length);
        return out;
    }

    private static Packet parsepkt(byte[] raw) throws IOException {
        if (raw.length < 13) throw new IOException("short AJKDNS packet");
        Packet p = new Packet();
        p.sid = Arrays.copyOfRange(raw, 0, 4);
        p.seq = u32(raw, 4);
        p.ack = u32(raw, 8);
        p.flags = raw[12] & 0xff;
        p.data = Arrays.copyOfRange(raw, 13, raw.length);
        return p;
    }

    private void appendRx(byte[] data) {
        int need = rxLen + data.length;
        if (need > rx.length) {
            int cap = rx.length;
            while (cap < need) cap *= 2;
            rx = Arrays.copyOf(rx, cap);
        }
        System.arraycopy(data, 0, rx, rxLen, data.length);
        rxLen = need;
    }

    private byte[] drainRx(int n) {
        byte[] out = Arrays.copyOf(rx, n);
        int rest = rxLen - n;
        if (rest > 0) System.arraycopy(rx, n, rx, 0, rest);
        rxLen = rest;
        if (rest == 0 && rx.length > 65536) rx = new byte[256];       // do not keep a burst-sized buffer for the life of the stream
        return out;
    }

    // ------------------------------------------------------------------ reliable engine (mirror of ajk/dns.py Reliable)

    /** One packet from the peer (answer to one of our queries; [txid] is the DNS transaction id it echoed). */
    private void onPacket(Packet p, int txid) {
        synchronized (this) {
            if (closed || dead || !Arrays.equals(sid, p.sid)) return;
            double t = now();
            byte[] sack = ((p.flags & FLAG_SACK) != 0 && (p.flags & FLAG_DATA) == 0) ? p.data : EMPTY;
            if (sack.length > 0) sackPeer = true;
            if (p.ack != 0 || sack.length > 0) onAck(p.ack, sack, t);
            if ((p.flags & FLAG_DATA) != 0) {
                lastDataRx = t;
                lastAct = t;
                touchActive(t);
                if (p.seq == rxNext) {
                    appendRx(p.data);
                    rxNext = (rxNext + 1) & MASK;
                    while (late.containsKey(rxNext)) {
                        appendRx(late.remove(rxNext));
                        rxNext = (rxNext + 1) & MASK;
                    }
                } else if (p.seq > rxNext && late.size() < LATE_MAX) {
                    late.put(p.seq, p.data);
                }
            }
            if ((p.flags & FLAG_FIN) != 0) eof = true;
            lastRx = t;
            afterAnswer(p.flags, txid, t);
            notifyAll();
        }
        wake();
    }

    private void got(Rec r, double t, ArrayList<Double> samples) {
        if (r.tries == 1) {
            samples.add(r.sent);
            if (r.sent > rackSent) rackSent = r.sent;
        } else if (t - r.sent < 0.5 * Math.max(minRtt, 0.0)) {
            spurious(t);                              // acked sooner than a resend could be: the ORIGINAL arrived
        }
    }

    private void spurious(double t) {
        reoN = Math.min(6, reoN + 1);
        lastSpur = t;
    }

    private boolean onAck(long ack, byte[] sack, double t) {
        int newly = 0;
        ArrayList<Double> samples = new ArrayList<Double>();
        long top = Math.min(ack, sndNew);             // never acknowledge what was not sent
        if (top > una) {
            for (long s = una; s < top; s++) {
                Rec r = pending.remove(s);
                if (r == null) continue;
                if (r.state == S_INFL) {
                    inflight--;
                    newly++;
                    got(r, t, samples);
                } else if (r.state == S_LOST) {
                    newly++;                          // the original arrived after all (reordering)
                    spurious(t);
                } else {
                    nsack--;                          // already counted when it was SACKed
                }
            }
            una = top;
        }
        if (sack.length > 0) {
            long pos = ack;
            for (int i = 0; i + 1 < sack.length; i += 2) {
                long start = pos + (sack[i] & 0xff);
                long end = start + (sack[i + 1] & 0xff);
                pos = end;
                for (long s = Math.max(start, una); s < Math.min(end, sndNew); s++) {
                    Rec r = pending.get(s);
                    if (r == null || r.state == S_SACK) continue;
                    if (r.state == S_INFL) {
                        inflight--;
                        got(r, t, samples);
                    } else {
                        spurious(t);                  // SACKed while we had already declared it lost
                    }
                    r.state = S_SACK;
                    nsack++;
                    newly++;
                    if (s > hiSack) hiSack = s;
                }
            }
        }
        if (!samples.isEmpty()) {
            if (sackPeer) {
                for (double s : samples) rttSample(t - s);   // SACK keeps ACKs prompt: every chunk is a true sample
            } else {
                double mx = 0;
                for (double s : samples) mx = Math.max(mx, s);
                rttSample(t - mx);                    // no SACK: chunks behind a hole are acked late -> newest only
            }
        }
        if (newly > 0) {
            lastAck = t;
            backoff = 0;
            epAcked += newly;
            G_OK.addAndGet(newly);
            dups = 0;
            if (inflight + newly >= 0.5 * cwnd) {      // only grow a window that is actually being used
                double qd = qdelay();
                double base = Math.max(minRtt, 0.0);
                if (cwnd < ssthresh) {
                    if (qd > Math.max(0.008, base * 0.25)) ssthresh = cwnd;     // queue starting to build: stop doubling
                    else cwnd = Math.min((double) WINDOW, cwnd + newly);
                } else if (qd <= Math.max(0.02, base * 0.5)) {
                    cwnd = Math.min((double) WINDOW, cwnd + newly * CA_GAIN);
                }
            }
        } else if (sack.length == 0 && inflight > 0) {
            dupAckCheck(ack, t);                      // peer without SACK: classic dup-ACK fast retransmit
        }
        if (sack.length > 0) detectLoss(t);
        epoch(t);
        return newly > 0;
    }

    private void dupAckCheck(long ack, double t) {
        Rec hole = pending.get(una);
        if (hole == null || hole.state != S_INFL || ack != una) return;
        if (ack == dupAck) {
            dups++;
            if (dups >= 3 && t - hole.sent >= Math.max(0.04, 1.1 * rttOr(RTO0) + 0.02)) {
                hole.state = S_LOST;
                inflight--;
                rtq.addLast(una);
                epLost++;
                G_LOSS.incrementAndGet();
                dups = 0;
            }
        } else {
            dupAck = ack;
            dups = 1;
        }
    }

    private double reo() {
        double base = (minRtt < 0 ? 0.02 : minRtt) / 4.0;
        return Math.min(Math.max(0.004, base * (1 + reoN)), Math.max(0.02, srtt < 0 ? 0.02 : srtt));
    }

    /** RACK: a chunk is lost when one sent at least a reordering window AFTER it was acknowledged and it was not. */
    private void detectLoss(double t) {
        if (hiSack <= una || rackSent <= 0.0 || t - lastScan < 0.002) return;
        lastScan = t;
        double lim = rackSent - reo();
        int lost = 0;
        for (long s = una; s < hiSack; s++) {
            Rec r = pending.get(s);
            if (r == null || r.state != S_INFL) continue;
            if (r.sent > lim) {
                if (r.tries == 1) break;              // fresh chunk newer than the limit: all later fresh ones are newer
                continue;
            }
            r.state = S_LOST;
            inflight--;
            rtq.addLast(s);
            lost++;
        }
        epLost += lost;
        if (lost > 0) G_LOSS.addAndGet(lost);
    }

    /** Once per RTT: loss rate high -> shrink in proportion; standing queue -> cap near 1.3 x BDP. */
    private void epoch(double t) {
        double dt = t - epStart;
        if (dt < Math.max(0.03, rttOr(RTO0))) return;
        if (reoN > 0 && t - lastSpur > 20 * rttOr(RTO0) + 1.0) {
            reoN--;
            lastSpur = t;
        }
        int tot = epAcked + epLost;
        if (epAcked >= 8) {
            rates.addLast(epAcked / dt);
            while (rates.size() > 6) rates.removeFirst();
        }
        double base = Math.max(minRtt, 0.0);
        if (tot >= 12 && (double) epLost / tot > LOSS_CUT) {
            double rate = (double) epLost / tot;
            cwnd = Math.max(CWND_MIN, cwnd * (1.0 - Math.min(0.5, rate)));
            ssthresh = cwnd;
        } else if (!rates.isEmpty() && qdelay() > Math.max(0.012, base * 0.3)) {
            double mx = 0;
            for (double r : rates) mx = Math.max(mx, r);
            double target = Math.max(CWND_MIN, mx * base * 1.3 + 4);
            if (cwnd > target) cwnd = Math.max(target, cwnd * 0.7);
            ssthresh = Math.min(ssthresh, cwnd);
        }
        epStart = t;
        epAcked = 0;
        epLost = 0;
    }

    private double pto() { if (srtt >= 0) return Math.max(0.06, 2 * srtt + 4 * rttvar + 0.03); double g = rttGuess(); return g < 0 ? 0.9 : Math.max(0.35, 2 * g + 0.1); }

    /** Tail-loss probe: nothing acked for ~2 RTT with data in flight -> resend the oldest few chunks now. */
    private void probe(double t) {
        ArrayList<Rec> inf = new ArrayList<Rec>();
        ArrayList<Long> seqs = new ArrayList<Long>();
        for (long s = una; s < sndNew; s++) {
            Rec r = pending.get(s);
            if (r != null && r.state == S_INFL) { inf.add(r); seqs.add(s); }
        }
        for (int k = 0; k < Math.min(4, inf.size()); k++) {
            int best = -1;
            for (int j = 0; j < inf.size(); j++) {
                if (inf.get(j).state != S_INFL) continue;
                if (best < 0 || inf.get(j).sent < inf.get(best).sent) best = j;
            }
            if (best < 0) break;
            inf.get(best).state = S_LOST;
            inflight--;
            rtq.addFirst(seqs.get(best));
        }
        lastProbe = t;
    }

    /** Nothing acknowledged for a whole RTO with data in flight: tail loss or an outage. Resend everything. */
    private void onRto(double t) {
        int lostNow = 0;
        for (long s = una; s < sndNew; s++) {
            Rec r = pending.get(s);
            if (r != null && r.state == S_INFL) {
                r.state = S_LOST;
                inflight--;
                rtq.addLast(s);
                lostNow++;
            }
        }
        if (lostNow > 0) G_LOSS.addAndGet(lostNow);
        backoff = Math.min(backoff + 1, 4);
        lastAck = t;
        if (srtt < 0) return;                            // no chunk answered yet: the path RTT is simply longer than the guess, not a loss
        ssthresh = Math.max(CWND_MIN, cwnd * 0.8);      // an outage is not congestion: slow-start back up quickly
        cwnd = Math.max(CWND_MIN, cwnd * 0.4);
    }

    private void rttSample(double r) {
        if (r < 0) return;
        if (srtt < 0) {
            srtt = r;
            rttvar = r / 2;
        } else {
            rttvar = 0.75 * rttvar + 0.25 * Math.abs(srtt - r);
            srtt = 0.875 * srtt + 0.125 * r;
        }
        rttFast = rttFast < 0 ? r : 0.7 * rttFast + 0.3 * r;
        double gr = G_RTT;
        // follows a FALL quickly: a busy moment (queues full) used to leave a high path RTT behind for every later
        // session (long timers, slow first flight) until the network changed
        G_RTT = gr < 0 ? r : (r < gr ? 0.7 * gr + 0.3 * r : 0.9 * gr + 0.1 * Math.min(r, 3 * gr + 0.05));
        double t = now();
        if (minRtt < 0 || r < minRtt || t - minRttAt > 10.0) {
            minRtt = r;
            minRttAt = t;
        }
    }

    private double qdelay() {
        if (rttFast < 0 || minRtt < 0) return 0.0;
        return Math.max(0.0, rttFast - minRtt);
    }

    /** Best RTT estimate: own chunk RTT, else measured poll RTT, else the one remembered from earlier sessions, else -1. */
    private double rttGuess() {
        if (srtt >= 0) return srtt;
        if (pollRtt >= 0) return pollRtt;
        return G_RTT;
    }

    private double rttOr(double dflt) {
        double g = rttGuess();
        return g < 0 ? dflt : g;
    }

    private double rto() {
        double g0 = rttGuess();
        double base = srtt < 0 ? (g0 < 0 ? 1.2 : Math.max(RTO0, Math.min(RTO_MAX, 2.0 * g0 + 0.15))) : Math.max(RTO_MIN, Math.min(RTO_MAX, srtt + Math.max(4 * rttvar, 0.02) + 0.03));
        return Math.min(RTO_MAX * 2, base * (1 << backoff));
    }

    /** Packets that must go out now: resends first, then new data while the window has room. */
    private List<byte[]> due(int limit, double t) {
        List<byte[]> out = new ArrayList<byte[]>();
        if (dead) return out;
        if (inflight > 0) {
            double idle = t - lastAck;
            if (idle >= rto()) onRto(t);
            else if (idle >= pto() && t - lastProbe >= pto() && rtq.isEmpty()) probe(t);
        }
        if (hiSack > una) detectLoss(t);
        while (!rtq.isEmpty() && out.size() < limit) {
            long s = rtq.peekFirst();
            Rec r = pending.get(s);
            if (r == null || r.state != S_LOST) { rtq.pollFirst(); continue; }
            if (inflight >= effCwnd() && inflight > 0) break;
            rtq.pollFirst();
            if (r.tries >= MAX_RETRIES) {
                // a chunk that keeps getting lost is only fatal when the peer has really gone quiet; while it still
                // answers (rate-limited resolver, bad patch of signal) keep repairing instead of killing the stream
                if (t - lastRx > 20.0) {
                    failLocked("AJKDNS retransmit limit reached");
                    return out;
                }
                r.tries = MAX_RETRIES - 10;
            }
            if (inflight == 0) lastAck = t;
            r.state = S_INFL;
            r.sent = t;
            r.tries++;
            inflight++;
            out.add(mkpkt(s, rxNext, FLAG_DATA | FLAG_ACK, r.data));
        }
        double wcap = effCwnd();
        while (sndNew < txNext && inflight < wcap && out.size() < limit) {
            long s = sndNew;
            Rec r = pending.get(s);
            if (inflight == 0) lastAck = t;           // RTO clock starts when the pipe goes from empty to busy
            r.state = S_INFL;
            r.sent = t;
            r.tries = 1;
            inflight++;
            sndNew++;
            out.add(mkpkt(s, rxNext, FLAG_DATA | FLAG_ACK, r.data));
        }
        return out;
    }

    /** SACK ranges for chunks buffered beyond rxNext: (gap, run) byte pairs relative to rxNext. */
    private byte[] sackPayload() {
        if (late.isEmpty()) return EMPTY;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long pos = rxNext, start = -1, prev = -1;
        int blocks = 0;
        for (long s : late.keySet()) {
            if (start >= 0 && s == prev + 1 && prev - start < 254) { prev = s; continue; }
            if (start >= 0) {
                out.write((int) (start - pos));
                out.write((int) (prev - start + 1));
                pos = prev + 1;
                if (++blocks >= SACK_BLOCKS) return out.toByteArray();
            }
            if (s - pos > 255) return out.toByteArray();     // gap does not fit a byte
            start = prev = s;
        }
        if (start >= 0) {
            out.write((int) (start - pos));
            out.write((int) (prev - start + 1));
        }
        return out.toByteArray();
    }

    private byte[] ackOnly() {
        byte[] sk = sackPayload();
        if (sk.length > 0) return mkpkt(txNext, rxNext, FLAG_ACK | FLAG_SACK, sk);
        return mkpkt(txNext, rxNext, FLAG_ACK, EMPTY);
    }

    /**
     * Polls really in flight. A poll that has waited longer than [lim] stops counting as in flight (its pipe slot is reused),
     * but it is NOT a loss yet: the server holds an empty poll for HOLD seconds on purpose, so a busy session that is only
     * waiting for its origin (Facebook / TikTok / Chrome with many sockets) gets its poll answered after HOLD + RTT, later
     * than the short "busy" limit. Counting those as lost drove the common factor G_SCALE down for the whole app and every
     * session crawled. Only a poll still unanswered after HOLD + 2 x RTT + margin is counted in G_LOSS.
     */
    private int pollsOut(double t) {
        // Best RTT estimate available: measured poll RTT, else the uplink chunk RTT, else a guess. The old fixed guess (0.15 s)
        // made every poll on a slow path (RTT > ~0.4 s) be forgotten BEFORE its answer arrived, so the path RTT was never
        // measured, the poll pipe never grew past its start value and the downlink crawled at ~16 chunks per RTT.
        double rtt = pollRtt >= 0 ? pollRtt : (srtt >= 0 ? srtt : 0.15);
        boolean busy = t - lastDataRx < 0.5;
        double lim = t - (busy ? (2 * rtt + 0.06) : (HOLD + 2 * rtt + 0.1));
        double lossLim = t - (HOLD + 2 * rtt + 0.25);
        Iterator<Map.Entry<Integer, Double>> it = polls.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Integer, Double> e = it.next();
            if (e.getValue() >= lim) break;
            latePolls.put(e.getKey(), e.getValue());          // no longer counted in flight, but its answer can still be timed
            it.remove();
        }
        if (!latePolls.isEmpty()) {
            Iterator<Map.Entry<Integer, Double>> it1 = latePolls.entrySet().iterator();
            while (it1.hasNext()) {
                Map.Entry<Integer, Double> e = it1.next();
                if (e.getValue() >= lossLim) break;
                lostPolls.put(e.getKey(), e.getValue());
                it1.remove();
                G_LOSS.incrementAndGet();                      // still no answer after a full hold + 2 RTT: lost until it shows up
            }
        }
        if (!lostPolls.isEmpty()) {
            double old = t - 10.0;
            Iterator<Map.Entry<Integer, Double>> it2 = lostPolls.entrySet().iterator();
            while (it2.hasNext()) {
                Map.Entry<Integer, Double> e = it2.next();
                if (lostPolls.size() <= 4096 && e.getValue() >= old) break;
                it2.remove();
            }
        }
        return polls.size();
    }

    private Out newPoll(double t) {
        txidNext = (txidNext + 1) & 0xffff;
        polls.put(txidNext, t);
        return new Out(ackOnly(), txidNext);
    }

    /** An answer arrived: keep ~pipe polls in flight. pipe = 1.6 x (data answers/s) x (path RTT) + headroom. */
    private void afterAnswer(int flags, int txid, double t) {
        Double t0 = polls.remove(txid);
        if (t0 != null) {
            G_OK.incrementAndGet();
        } else {
            t0 = latePolls.remove(txid);                                              // slot was reused, but never counted as lost
            if (t0 != null) {
                G_OK.incrementAndGet();
            } else {
                t0 = lostPolls.remove(txid);
                if (t0 != null) { G_LOSS.decrementAndGet(); G_OK.incrementAndGet(); } // it was only very late, not lost
            }
        }
        if (t0 != null && (flags & FLAG_DATA) != 0) {          // (held polls would measure the hold, not the path)
            double r = t - t0;
            pollRtt = pollRtt < 0 ? r : 0.9 * pollRtt + 0.1 * Math.min(r, 2 * pollRtt + 0.05);
            if (pollMin < 0 || r < pollMin || t - pollMinAt > 10.0) {
                pollMin = r;
                pollMinAt = t;
            }
        }
        if ((flags & FLAG_DATA) != 0) {
            lastPoll = t;
            winCnt++;
            double span = t - winT0;
            if (span >= Math.max(0.02, pollMin < 0 ? 0.05 : pollMin)) {
                double rate = winCnt / span;
                double best = Math.max(rate, 0.8 * ratePrev);
                ratePrev = rate;
                winT0 = t;
                winCnt = 0;
                double pm = pollMin < 0 ? 0.05 : pollMin;
                double tgt = 1.6 * best * pm + 16.0;
                pipePeak = Math.max(tgt, pipePeak * Math.pow(0.5, (t - peakT) / 4.0));   // half-life 4 s
                peakT = t;
                pipe = Math.min((double) PIPE, Math.max((double) PIPE0, Math.max(tgt, 0.6 * pipePeak)));
            }
            int room = Math.min((int) pipe, shareOfPipe()) - pollsOut(t);
            if (!prio) room = Math.min(room, POLL_RAMP);          // a real download still ramps up, each answer adding more
            for (int i = 0; i < room; i++) outbox.add(newPoll(t));
        }
        if (!late.isEmpty() && pollsOut(t) < 1) outbox.add(newPoll(t));    // a hole: tell the sender what we do have
    }

    /** Takes this stream out of LIVE and ACTIVE (once). Caller holds the monitor. */
    private void uncountLocked() {
        if (counted) {
            counted = false;
            LIVE.decrementAndGet();
        }
        if (activeCounted) {
            activeCounted = false;
            ACTIVE.decrementAndGet();
        }
    }

    /** Real data moved (either way): this session takes part in the shared budget for the next ACTIVE_S seconds. Caller holds the monitor. */
    private void touchActive(double t) {
        if (!counted) return;
        activeUntil = t + ACTIVE_S;
        if (!activeCounted) {
            activeCounted = true;
            ACTIVE.incrementAndGet();
        }
    }

    private void expireActive(double t) {
        if (activeCounted && t > activeUntil) {
            activeCounted = false;
            ACTIVE.decrementAndGet();
        }
    }

    /** This session's share of the polls-in-flight budget. */
    private int shareOfPipe() {
        if (prio) return 128;
        int a = Math.max(1, ACTIVE.get());
        return Math.max(MIN_PIPE, Math.min(PIPE, (int) (TOTAL_PIPE * G_SCALE) / a));
    }

    /** This session's share of the data-queries-in-flight budget. */
    private int shareOfWindow() {
        if (prio) return 128;
        int a = Math.max(1, ACTIVE.get());
        return Math.max(MIN_WINDOW, Math.min(WINDOW, (int) (TOTAL_WINDOW * G_SCALE) / a));
    }

    /** Effective congestion window: the session's own, never above its share of the common budget. */
    private double effCwnd() {
        return Math.min(cwnd, (double) shareOfWindow());
    }

    private void fail(IOException e) {
        synchronized (this) {
            if (err == null) err = e;
            dead = true;
            uncountLocked();
            eof = true;
            notifyAll();
        }
    }

    private void failLocked(String message) {
        if (err == null) err = new IOException(message);
        dead = true;
        uncountLocked();
        eof = true;
        notifyAll();
    }

    private List<Out> dueLocked() {
        List<Out> out = new ArrayList<Out>();
        if (dead) return out;
        double t = now();
        for (byte[] d : due(BURST, t)) out.add(new Out(d, -1));
        out.addAll(outbox);
        outbox.clear();
        if (t - lastDataRx > 2.0) pipe = PIPE0;
        expireActive(t);
        adapt(t);
        if (t - lastPoll >= pollGap(t) && pollsOut(t) < 2) {
            lastPoll = t;
            out.add(newPoll(t));
        } else if (!late.isEmpty() && t - lastPoll >= 0.02 && pollsOut(t) < 2) {
            lastPoll = t;                                      // holes outstanding: keep the SACK flowing
            out.add(newPoll(t));
        }
        if (!finSent && closed) {
            finSent = true;
            out.add(new Out(mkpkt(txNext, rxNext, FLAG_ACK | FLAG_FIN, EMPTY), -1));
        }
        if (t - lastRx > STALE) failLocked("AJKDNS peer is silent");
        return out;
    }

    /**
     * Idle poll interval. A stream that carries no data does not need 20 polls a second: with many idle app connections
     * that flooded the resolver, which then rate-limited / dropped answers and every session got slower the longer it ran.
     * Any data (either way) snaps it back to the fast interval at once.
     */
    private double pollGap(double t) {
        double idle = t - lastAct;
        double g;
        if (idle < 5.0) g = POLL;
        else if (idle < 30.0) g = 0.10;
        else if (idle < 120.0) g = 0.25;
        else g = 0.50;                      // long idle (apps keep dozens of sockets open for minutes)
        // Fair share of the DNS path. Every app connection is its own DNS session and each idle one still polls a few times a
        // second (the server holds a poll for only ~0.25 s), so an app with 40-80 idle sockets (Facebook, TikTok) sent 150-300
        // queries/s doing nothing. Resolvers / middleboxes rate-limit that, and the active sessions slow down or stall while
        // Google / YouTube / Telegram (a handful of sockets) never notice. So with many sessions open, a session that is
        // settled (idle, and not waiting for an answer to something it sent) polls less often. Any data snaps it back at once.
        // The back-off grows with how long the session has been quiet: a response that pauses for a second or two (slow origin,
        // next video segment) must not leave the session deaf for 2 s, so recently active sessions never wait longer than 0.6 s.
        if (prio) return Math.min(g, 0.2);         // lookups: one session, a few polls a second is nothing, and a slow answer means "no internet" in the app
        int n = LIVE.get();
        if (n > 6 && idle >= 2.0 && lastDataRx >= lastWr) {
            double cap = idle < 10.0 ? 0.3 : (idle < 30.0 ? 0.6 : 2.0);
            g = Math.max(g, Math.min(cap, 0.1 * (n - 4)));
        }
        return g;
    }

    private void wake() {
        synchronized (wakeLock) {
            wakeFlag = true;
            wakeLock.notifyAll();
        }
    }

    private void sendOut(Out o) throws IOException {
        int txid = o.txid >= 0 ? o.txid : (RND.nextInt() & 0xffff);
        String qname = dns2 ? qnameFromRawDns2(o.pkt) : qnameFromRaw(o.pkt, zone);
        byte[] wire = query(txid, qname, qtype);
        try {
            socket.send(new DatagramPacket(wire, wire.length, resolver));
        } catch (IOException e) {
            hub.retire();                                   // e.g. network switch: the next session opens a new socket
            throw e;
        }
    }

    private void sendLoop() {
        double failingSince = -1;
        while (!closed && !dead) {
            List<Out> out;
            long waitMs;
            synchronized (this) { out = dueLocked(); waitMs = nextWaitMs(); }
            for (Out o : out) {
                try {
                    sendOut(o);
                    failingSince = -1;
                } catch (IOException e) {
                    // a full send buffer is a lost packet (retransmitted), not a dead connection
                    if (failingSince < 0) failingSince = now();
                    else if (now() - failingSince > 5.0) { fail(e); return; }
                    break;
                }
            }
            synchronized (wakeLock) {
                if (!wakeFlag) {
                    try { wakeLock.wait(waitMs); } catch (InterruptedException e) { return; }
                }
                wakeFlag = false;
            }
        }
    }

    /**
     * How long the send thread may sleep. While data moves, or anything is in flight / missing, the timers (RTO, tail-loss probe,
     * SACK) need the fine 15 ms tick. An idle session only has to wake for its next idle poll: with 40-80 idle app connections
     * (Facebook, TikTok) the fixed 15 ms tick meant 3000-5000 wake-ups a second doing nothing, which costs CPU and battery and
     * slows the sessions that are really busy. New data (write / answer) wakes the thread at once through wake().
     * Caller holds the monitor.
     */
    private long nextWaitMs() {
        double t = now();
        if (dead || inflight > 0 || !rtq.isEmpty() || !late.isEmpty() || !outbox.isEmpty() || sndNew < txNext || t - lastAct < 1.0) return 15;
        double left = pollGap(t) - (t - lastPoll);
        long ms = (long) Math.ceil(left * 1000.0);
        return Math.max(5L, Math.min(100L, ms));
    }

    // ------------------------------------------------------------------ Stream

    @Override public synchronized void readFully(byte[] b, int off, int len) throws IOException {
        while (rxLen < len && !eof && !dead && !closed) {
            try { wait(1000); } catch (InterruptedException e) { throw new IOException("interrupted"); }
        }
        if (rxLen < len) {
            if (err != null) throw new IOException(err.getMessage());
            throw new EOFException();
        }
        byte[] got = drainRx(len);
        System.arraycopy(got, 0, b, off, len);
        notifyAll();                              // a writer may be waiting for window space
    }

    @Override public void write(byte[] b, int off, int len) throws IOException {
        if (len == 0) return;
        if (off < 0 || len < 0 || off + len > b.length) throw new IndexOutOfBoundsException();
        int pos = off, end = off + len;
        while (pos < end) {
            synchronized (this) {
                while (pending.size() - nsack >= (int) effCwnd() + 16 && !dead && !eof && !closed) {
                    try { wait(1000); } catch (InterruptedException e) { throw new IOException("interrupted"); }
                }
                if (dead || eof || closed) {
                    if (err != null) throw new IOException(err.getMessage());
                    throw new IOException("AJKDNS stream closed");
                }
                // one batch: every chunk the window takes, then a single wake-up
                int room = (int) effCwnd() + 16 - (pending.size() - nsack);
                while (room-- > 0 && pos < end) {
                    int n = Math.min(chunk, end - pos);
                    pending.put(txNext, new Rec(Arrays.copyOfRange(b, pos, pos + n)));
                    txNext++;
                    pos += n;
                }
                lastAct = now();
                lastWr = lastAct;
                touchActive(lastAct);
                notifyAll();
            }
            wake();                                   // send now, not at the next timer tick
        }
    }

    @Override public void close() {
        byte[] fin = null;
        synchronized (this) {
            if (closed) return;
            closed = true;
            uncountLocked();
            if (!finSent) {
                finSent = true;
                fin = mkpkt(txNext, rxNext, FLAG_ACK | FLAG_FIN, EMPTY);
            }
            notifyAll();
        }
        if (fin != null) {
            try { sendOut(new Out(fin, -1)); } catch (IOException ignored) { }
        }
        try { Thread.sleep(15); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        hub.release(sid, this);
        sendT.interrupt();
    }
}
