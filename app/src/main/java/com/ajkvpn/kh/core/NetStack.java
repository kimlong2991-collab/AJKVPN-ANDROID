package com.ajkvpn.kh.core;

import com.ajkvpn.kh.hevflow.FlowHost;
import com.ajkvpn.kh.hevflow.TcpFlow;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Minimal userspace IPv4 network stack ("tun2socks"): terminates the TCP connections coming out of the
 * Android TUN device and forwards every flow through an {@link Upstream} (AJK tunnels).
 * DNS (UDP/53) is proxied through the AJK UDP command; other UDP is relayed ({@link UdpRelay}) except QUIC (443),
 * which is refused with ICMP port-unreachable, and IPv6 is dropped, so apps fall back to TCP/IPv4 at once.
 */
public final class NetStack implements FlowHost, DataPlane, DnsProxy.Host {
    public interface Sink {
        /** Must consume the bytes synchronously (the buffer is reused). */
        void write(byte[] b, int off, int len);
    }

    public static final class Key {
        final long a, b;
        public Key(int srcIp, int srcPort, int dstIp, int dstPort) {
            a = ((srcIp & 0xffffffffL) << 16) | srcPort;
            b = ((dstIp & 0xffffffffL) << 16) | dstPort;
        }
        @Override public boolean equals(Object o) {
            if (!(o instanceof Key)) return false;
            Key k = (Key) o;
            return k.a == a && k.b == b;
        }
        @Override public int hashCode() { return (int) (a ^ (a >>> 32) ^ (b * 31) ^ (b >>> 29)); }
    }

    /** Session table limit (hev `max-session-count`): when full, the least recently used flow is evicted. */
    static final int DEFAULT_MAX_FLOWS = 600;
    private volatile int maxFlows = DEFAULT_MAX_FLOWS;

    final Sink sink;
    final Upstream upstream;
    final ExecutorService pool;
    final ConcurrentHashMap<Key, TcpFlow> flows = new ConcurrentHashMap<Key, TcpFlow>();
    final AtomicLong bytesUp = new AtomicLong();
    final AtomicLong bytesDown = new AtomicLong();
    private final AtomicInteger ipId = new AtomicInteger((int) (System.nanoTime() & 0xffff));
    private final ScheduledExecutorService timer;
    private final DnsProxy dns;
    private final UdpRelay relay = new UdpRelay(this);
    private volatile boolean stopped;
    /** QUIC / HTTP3 (UDP 443) is carried through the tunnel (XUDP over mux) instead of being refused. */
    private volatile boolean allowQuic;

    public void setAllowQuic(boolean on) { allowQuic = on; dns.noHttpsRecords = !on; }

    public NetStack(Sink sink, Upstream upstream) {
        this.sink = sink;
        this.upstream = upstream;
        this.pool = Executors.newCachedThreadPool(new ThreadFactory() {
            private final AtomicInteger n = new AtomicInteger();
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "ajk-net-" + n.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        });
        this.timer = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "ajk-net-timer");
                t.setDaemon(true);
                return t;
            }
        });
        this.dns = new DnsProxy(this);
        timer.scheduleWithFixedDelay(new Runnable() {
            public void run() {
                try { tick(); } catch (Throwable ignored) { }
            }
        }, 250, 250, TimeUnit.MILLISECONDS);
    }

    /** Turns the DNS answer cache on / off (off also empties it). */
    public void setDnsCache(boolean on) {
        dns.cacheOn = on;
        if (!on) dns.clearCache();
    }

    public int dnsCacheHits() { return dns.hits.get(); }

    public int dnsCacheMisses() { return dns.misses.get(); }

    /** Opens the DNS tunnel to these resolver IPs now so the first lookup does not pay for the connection. */
    public void warmDns(java.util.List<String> resolvers) {
        for (String r : resolvers) {
            byte[] b = AjkChannel.parseIPv4(r);
            if (b == null) continue;
            dns.warm(Pkt.i32(b, 0));
        }
    }

    public void setMaxFlows(int n) { maxFlows = Math.max(16, n); }

    /** Resets the flow that has been silent the longest, to make room for a new one. */
    private void evictOldest() {
        TcpFlow victim = null;
        long oldest = Long.MAX_VALUE;
        for (TcpFlow f : flows.values()) {
            long t = f.idleSince();
            if (t < oldest) { oldest = t; victim = f; }
        }
        if (victim != null) victim.fail();
    }

    public long bytesUp() { return bytesUp.get(); }

    public long bytesDown() { return bytesDown.get(); }

    public int activeFlows() { return flows.size(); }

    public void stop() {
        stopped = true;
        timer.shutdownNow();
        ArrayList<TcpFlow> all = new ArrayList<TcpFlow>(flows.values());
        for (TcpFlow f : all) f.shutdownSilently();
        flows.clear();
        dns.shutdown();
        relay.closeAll();
        pool.shutdownNow();
    }

    int nextId() { return ipId.incrementAndGet() & 0xffff; }

    // ---- FlowHost (used by the hev style flow in com.ajkvpn.kh.hevflow)
    @Override public void writePacket(byte[] b, int len) { sink.write(b, 0, len); }
    @Override public Tunnel openTcp(String host, int port) throws java.io.IOException { return upstream.openTcp(host, port); }
    @Override public void execute(Runnable task) { pool.execute(task); }
    @Override public int nextPacketId() { return nextId(); }
    @Override public void flowClosed(Object key, TcpFlow flow) { flows.remove((Key) key, flow); }
    @Override public Upstream upstream() { return upstream; }
    @Override public void addUp(long n) { bytesUp.addAndGet(n); }
    @Override public void addDown(long n) { bytesDown.addAndGet(n); }

    private void tick() {
        long now = System.currentTimeMillis();
        for (TcpFlow f : flows.values()) f.tick(now);
        dns.tick(now);
        relay.tick(now);
    }

    /**
     * The phone switched network (Wi-Fi <-> mobile data, or the old one was lost). Every tunnel socket is bound to the
     * old path and will only fail after minutes of silence, which is what made everything crawl: rebuild the DNS tunnels
     * now. Running app connections are NOT reset (a spurious callback must never break them).
     */
    public void networkChanged() { networkChanged(false); }

    /**
     * [hard] = the phone really moved to another network or got another IP address (Wi-Fi <-> mobile, airplane mode,
     * mobile IP change). Then every running app connection rides on a tunnel socket of the OLD path that is dead but
     * would only fail after minutes: that is what made everything crawl until the VPN was reconnected or airplane mode
     * toggled. They are reset now, so the apps reconnect at once over the new network. A soft call (a callback that did
     * not change the path) only rebuilds the DNS tunnels.
     */
    public void networkChanged(boolean hard) {
        if (stopped) return;
        dns.resetAll();
        if (!hard) return;
        DnsStream.resetPath();
        for (TcpFlow f : new ArrayList<TcpFlow>(flows.values())) f.fail();
        relay.closeAll();
    }

    // ------------------------------------------------------------------ input from TUN
    public void input(byte[] p, int len) {
        if (stopped || len < 20) return;
        if (((p[0] >> 4) & 0xf) == 6) { v6Unreachable(p, len); return; }   // IPv6 is not carried: refuse it at once
        if (((p[0] >> 4) & 0xf) != 4) return;
        int ihl = (p[0] & 0xf) * 4;
        if (ihl < 20 || len < ihl) return;
        int total = Pkt.u16(p, 2);
        if (total < ihl || total > len) return;
        len = total;
        if ((Pkt.u16(p, 6) & 0x3fff) != 0) return;            // fragments are not supported
        int proto = p[9] & 0xff;
        int src = Pkt.i32(p, 12), dst = Pkt.i32(p, 16);
        if (proto == Pkt.TCP) tcp(p, ihl, len, src, dst);
        else if (proto == Pkt.UDP) udp(p, ihl, len, src, dst);
    }

    /**
     * IPv6 is not carried through the tunnel (the VPN swallows ::/0 so nothing leaks around it). Dropping those packets
     * silently left Facebook / TikTok, which try IPv6 first on a mobile network (Wi-Fi is usually IPv4 only), waiting for a
     * timeout and reporting "no internet" while Google / YouTube fell back to IPv4 on their own. An ICMPv6 "unreachable"
     * (no route; port unreachable for UDP) makes the app switch to IPv4 immediately.
     */
    private void v6Unreachable(byte[] p, int len) {
        if (len < 40) return;
        int nh = p[6] & 0xff;
        if (nh == 58) return;                                   // never answer ICMPv6 with ICMPv6
        if ((p[24] & 0xff) == 0xff) return;                     // multicast (neighbour discovery, mDNS, ...) is not answered
        boolean unspecSrc = true;
        for (int i = 8; i < 24; i++) if (p[i] != 0) { unspecSrc = false; break; }
        if (unspecSrc) return;
        int orig = Math.min(len, 128);
        int icmpLen = 8 + orig;
        byte[] b = new byte[40 + icmpLen];
        b[0] = 0x60;
        Pkt.p16(b, 4, icmpLen);
        b[6] = 58; b[7] = 64;                                   // next header ICMPv6, hop limit
        System.arraycopy(p, 24, b, 8, 16);                      // source = the address the app tried to reach
        System.arraycopy(p, 8, b, 24, 16);                      // destination = the app
        b[40] = 1;                                              // destination unreachable
        b[41] = (byte) (nh == 17 ? 4 : 0);                      // UDP: port unreachable, else: no route
        System.arraycopy(p, 0, b, 48, orig);
        int acc = Pkt.sum(0, b, 8, 32);                         // pseudo header: source + destination
        acc += icmpLen;
        acc += 58;
        acc = Pkt.sum(acc, b, 40, icmpLen);
        Pkt.p16(b, 42, Pkt.fold(acc));
        sink.write(b, 0, b.length);
    }

    private void tcp(byte[] p, int o, int len, int src, int dst) {
        if (len < o + 20) return;
        int sport = Pkt.u16(p, o), dport = Pkt.u16(p, o + 2);
        int seq = Pkt.i32(p, o + 4), ack = Pkt.i32(p, o + 8);
        int dataOff = ((p[o + 12] >> 4) & 0xf) * 4;
        int flags = p[o + 13] & 0x3f;
        int wnd = Pkt.u16(p, o + 14);
        if (dataOff < 20 || o + dataOff > len) return;
        int payOff = o + dataOff;
        int payLen = len - payOff;

        Key k = new Key(src, sport, dst, dport);
        TcpFlow f = flows.get(k);
        if (f == null) {
            if ((flags & Pkt.SYN) != 0 && (flags & (Pkt.ACK | Pkt.RST)) == 0) {
                while (flows.size() >= maxFlows) {
                    int before = flows.size();
                    evictOldest();
                    if (flows.size() >= before) { sendRstFor(src, sport, dst, dport, seq, ack, flags, payLen); return; }
                }
                int mss = 0;
                int wscale = -1;                              // -1: the app did not offer window scaling
                for (int i = o + 20; i + 1 < o + dataOff; ) {
                    int kind = p[i] & 0xff;
                    if (kind == 0) break;
                    if (kind == 1) { i++; continue; }
                    int l = p[i + 1] & 0xff;
                    if (l < 2) break;
                    if (kind == 2 && l == 4 && i + 3 < o + dataOff) mss = Pkt.u16(p, i + 2);
                    if (kind == 3 && l == 3 && i + 2 < o + dataOff) wscale = p[i + 2] & 0xff;
                    i += l;
                }
                f = new TcpFlow(this, k, src, sport, dst, dport);
                flows.put(k, f);
                f.onSyn(seq, mss, wscale);
            } else if ((flags & Pkt.RST) == 0) {
                sendRstFor(src, sport, dst, dport, seq, ack, flags, payLen);
            }
            return;
        }
        f.onSegment(flags, seq, ack, wnd, p, payOff, payLen);
    }

    /** RFC 793 reset for a segment that belongs to no connection. */
    private void sendRstFor(int src, int sport, int dst, int dport, int seq, int ack, int flags, int payLen) {
        byte[] b = new byte[40];
        int rseq, rack, rflags;
        if ((flags & Pkt.ACK) != 0) { rseq = ack; rack = 0; rflags = Pkt.RST; }
        else {
            rseq = 0;
            rack = seq + payLen + (((flags & Pkt.SYN) != 0) ? 1 : 0) + (((flags & Pkt.FIN) != 0) ? 1 : 0);
            rflags = Pkt.RST | Pkt.ACK;
        }
        Pkt.ipHeader(b, 40, nextId(), Pkt.TCP, dst, src);
        Pkt.p16(b, 20, dport); Pkt.p16(b, 22, sport);
        Pkt.p32(b, 24, rseq); Pkt.p32(b, 28, rack);
        b[32] = 0x50; b[33] = (byte) rflags;
        Pkt.p16(b, 34, 0);
        Pkt.p16(b, 36, 0);
        Pkt.p16(b, 36, Pkt.transportChecksum(b, Pkt.TCP, dst, src, 20));
        sink.write(b, 0, 40);
    }

    private void udp(byte[] p, int o, int len, int src, int dst) {
        if (len < o + 8) return;
        int sport = Pkt.u16(p, o), dport = Pkt.u16(p, o + 2);
        int ulen = Pkt.u16(p, o + 4);
        if (ulen < 8 || o + ulen > len) return;
        if (dport == 53) {
            byte[] q = new byte[ulen - 8];
            System.arraycopy(p, o + 8, q, 0, q.length);
            dns.query(src, sport, dst, q);
        }
        else if ((dport == 443 && !allowQuic) || (dst >>> 28) >= 0xE || dst == 0) {
            portUnreachable(p, o, len, src, dst);     // QUIC (unless allowed) is refused so apps fall back to TCP; multicast is dropped
        } else {
            byte[] d = new byte[ulen - 8];
            System.arraycopy(p, o + 8, d, 0, d.length);
            relay.send(src, sport, dst, dport, d);    // games (Roblox), calls, ...
        }
    }

    /**
     * ICMP "port unreachable" for a UDP datagram we do not carry (QUIC / HTTP3 on UDP 443 above all). Dropping it silently
     * left TikTok & co. waiting for their QUIC timeout and then reporting "no internet"; a refusal makes them switch to TCP
     * immediately. Multicast / broadcast is still dropped quietly.
     */
    private void portUnreachable(byte[] p, int ihl, int len, int src, int dst) {
        if ((dst >>> 28) == 0xE || dst == -1 || dst == 0) return;
        int orig = Math.min(ihl + 8, len);
        int icmpLen = 8 + orig;
        byte[] b = new byte[20 + icmpLen];
        Pkt.ipHeader(b, b.length, nextId(), 1, dst, src);
        b[20] = 3; b[21] = 3;                                   // destination unreachable / port unreachable
        System.arraycopy(p, 0, b, 28, orig);
        Pkt.p16(b, 22, Pkt.fold(Pkt.sum(0, b, 20, icmpLen)));
        sink.write(b, 0, b.length);
    }

    /** Sends a UDP datagram to the device (dst = app side). */
    @Override public void sendUdp(int fromIp, int fromPort, int toIp, int toPort, byte[] data) {
        int n = data.length;
        byte[] b = new byte[28 + n];
        Pkt.ipHeader(b, 28 + n, nextId(), Pkt.UDP, fromIp, toIp);
        Pkt.p16(b, 20, fromPort); Pkt.p16(b, 22, toPort);
        Pkt.p16(b, 24, 8 + n); Pkt.p16(b, 26, 0);
        System.arraycopy(data, 0, b, 28, n);
        int c = Pkt.transportChecksum(b, Pkt.UDP, fromIp, toIp, 8 + n);
        Pkt.p16(b, 26, c == 0 ? 0xffff : c);
        sink.write(b, 0, b.length);
    }
}
