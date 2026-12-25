package com.ajkvpn.kh.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SOCKS5 server on 127.0.0.1 for tun2socks (the gVisor packet engine): tun2socks terminates every TCP / UDP flow of
 * the phone and hands it here; each one is opened through the AJK client ({@link Upstream}), so every server type
 * (AJK WS / XHTTP / DNS / VDNS, V2Ray, SOCKS5 ...) works unchanged.
 *
 * Login with a random user / password (RFC 1929): another app on the phone cannot use it as an open proxy.
 * CONNECT and UDP ASSOCIATE (the two commands tun2socks uses). UDP 443 (QUIC) is refused unless allowed, so browsers
 * use TCP, like the built-in engine.
 *
 * UDP: every flow is a {@link UdpFlow} (never waits for another one). DNS (UDP 53) goes through the shared {@link DnsProxy}:
 * cache + one open tunnel per resolver. Before, EVERY lookup opened a tunnel of its own (TCP + TLS + WebSocket + AJK, 4-5
 * round trips), kept it open for a minute, and the DNS cache setting did nothing with this engine.
 */
public final class LocalSocks implements DataPlane, DnsProxy.Host {
    private final Upstream up;
    /** Relay threads run above normal (Android: nice -5) so a busy UI or download does not delay small packets (ping, games). */
    private static final int RELAY_PRIORITY = 8;

    private final ServerSocket server;
    public final String user, pass;
    private volatile boolean running = true;
    private volatile boolean allowQuic = false;
    private final AtomicLong upBytes = new AtomicLong(), downBytes = new AtomicLong();
    /** Everything open (client sockets, tunnels, UDP relays), closed by stop() / networkChanged(). */
    private final Set<AutoCloseable> live = ConcurrentHashMap.newKeySet();
    /** Called when tun2socks itself must stop too (set by the VPN service). */
    public volatile Runnable onStop;

    /** All open game / call flows; the longest unused one goes when there are too many (peer to peer apps open hundreds). */
    private static final int MAX_UDP_FLOWS = 128;
    private final Set<UdpFlow> udpFlows = ConcurrentHashMap.newKeySet();

    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "ajk-socks-io");
        t.setDaemon(true);
        t.setPriority(RELAY_PRIORITY);
        return t;
    });
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ajk-socks-timer");
        t.setDaemon(true);
        return t;
    });
    private final DnsProxy dns;

    public LocalSocks(Upstream up) throws IOException {
        this.up = up;
        this.dns = new DnsProxy(this);
        this.dns.noHttpsRecords = true;                          // QUIC is refused until setAllowQuic(true)
        SecureRandom r = new SecureRandom();
        this.user = "ajk" + Long.toHexString(r.nextLong() & Long.MAX_VALUE);
        this.pass = Long.toHexString(r.nextLong() & Long.MAX_VALUE) + Long.toHexString(r.nextLong() & Long.MAX_VALUE);
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 512);
        Thread t = new Thread(this::acceptLoop, "ajk-socks-accept");
        t.setDaemon(true);
        t.start();
    }

    public int port() { return server.getLocalPort(); }

    /** socks5://user:pass@127.0.0.1:port - the proxy URL for tun2socks. */
    public String proxyUrl() { return "socks5://" + user + ":" + pass + "@127.0.0.1:" + port(); }

    public void setAllowQuic(boolean on) { allowQuic = on; dns.noHttpsRecords = !on; }

    /** Settings > DNS cache. */
    public void setDnsCache(boolean on) {
        dns.cacheOn = on;
        if (!on) dns.clearCache();
    }

    /** Opens the DNS tunnel to these resolvers now, so the first lookup does not wait for it. */
    public void warmDns(java.util.List<String> resolvers) {
        for (String r : resolvers) {
            byte[] b = AjkChannel.parseIPv4(r);
            if (b != null) dns.warm(Pkt.i32(b, 0));
        }
        dnsTimer();
    }

    private final AtomicLong dnsUp = new AtomicLong(), dnsDown = new AtomicLong();

    @Override public long flowUp() { return upBytes.get() - dnsUp.get(); }
    @Override public long flowDown() { return downBytes.get() - dnsDown.get(); }
    @Override public boolean trouble() { return dns.failedInARow() >= 2; }

    @Override public long bytesUp() { return upBytes.get(); }
    @Override public long bytesDown() { return downBytes.get(); }

    /** Network switched: every running flow rides on the old path - close them, the apps reconnect at once. */
    @Override public void networkChanged(boolean hard) {
        closeAll();
        dns.resetAll();
        dnsTimer();
    }

    @Override public void stop() {
        running = false;
        try { server.close(); } catch (IOException ignored) { }
        closeAll();
        timer.shutdownNow();
        pool.execute(dns::shutdown);
        pool.shutdown();                                         // what is already queued (the closes) still runs
        Runnable r = onStop;
        if (r != null) r.run();
    }

    /**
     * All at once: closing a tunnel can wait (an XHTTP one flushes for up to 3 s, a socket of a dead network blocks), and one
     * after the other kept the phone without internet for many seconds after every Wi-Fi <-> mobile switch.
     */
    private void closeAll() {
        AutoCloseable[] all = live.toArray(new AutoCloseable[0]);
        live.clear();
        for (AutoCloseable c : all) if (c instanceof Socket) closeQuietly(c);        // loopback: never blocks, the app sees it now
        for (AutoCloseable c : all) if (!(c instanceof Socket)) execute(() -> closeQuietly(c));
        for (UdpFlow f : udpFlows.toArray(new UdpFlow[0])) execute(f::close);
    }

    // ------------------------------------------------------------------ DnsProxy.Host

    @Override public Upstream upstream() { return up; }

    @Override public void execute(Runnable task) {
        run(task);
    }

    /** False = stopped, or the phone has no thread left. That was an Error which ended the accept loop: "connected", no internet. */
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

    @Override public void addDown(long n) { dnsDown.addAndGet(n); downBytes.addAndGet(n); }

    /** The proxy knows its clients by (ip, port); here the "ip" is a number per lookup. */
    private static final class DnsAsk {
        final Assoc from; final byte[] head; final long at = UdpFlow.now();
        DnsAsk(Assoc from, byte[] head) { this.from = from; this.head = head; }
    }
    private final Map<Integer, DnsAsk> asks = new ConcurrentHashMap<>();
    private final AtomicInteger askId = new AtomicInteger();

    @Override public void sendUdp(int fromIp, int fromPort, int toIp, int toPort, byte[] d) {
        DnsAsk a = asks.remove(toIp);
        if (a == null) return;
        a.from.reply(a.head, d);
        a.from.dnsDone();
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
                long now = UdpFlow.now();
                for (Map.Entry<Integer, DnsAsk> e : asks.entrySet())
                    if (now - e.getValue().at > 15000 && asks.remove(e.getKey(), e.getValue())) e.getValue().from.dnsDone();
                long quiet = System.currentTimeMillis() - dns.lastQueryAt();
                synchronized (timer) {
                    if (quiet > 100_000 && asks.isEmpty()) { dnsTicking = false; return; }
                }
                nextTick(quiet < 12_000 || !asks.isEmpty() ? 250 : 2000);
            }, ms, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) { }          // stopped
    }

    private static void closeQuietly(AutoCloseable c) {
        try { if (c != null) c.close(); } catch (Exception ignored) { }
    }

    private void acceptLoop() {
        while (running) {
            final Socket c;
            try {
                c = server.accept();
            } catch (Throwable e) {
                if (!running || server.isClosed()) return;
                try { Thread.sleep(50); } catch (InterruptedException x) { return; }      // out of files: a moment, not a spin
                continue;
            }
            if (!run(() -> serve(c))) closeQuietly(c);
        }
    }

    // ------------------------------------------------------------------ SOCKS5 handshake

    private void serve(Socket c) {
        live.add(c);
        try {
            c.setTcpNoDelay(true);
            c.setSoTimeout(30000);
            InputStream in = c.getInputStream();
            OutputStream out = c.getOutputStream();
            // greeting: VER NMETHODS METHODS -> user / password (0x02) only
            int ver = in.read();
            if (ver != 5) { c.close(); return; }
            byte[] methods = readN(in, readByte(in));
            boolean hasPw = false;
            for (byte m : methods) if (m == 2) hasPw = true;
            if (!hasPw) { out.write(new byte[]{5, (byte) 0xFF}); c.close(); return; }
            out.write(new byte[]{5, 2});
            // RFC 1929: VER(1) ULEN UNAME PLEN PASSWD
            if (readByte(in) != 1) { c.close(); return; }
            String u = new String(readN(in, readByte(in)), "ISO-8859-1");
            String p = new String(readN(in, readByte(in)), "ISO-8859-1");
            boolean ok = u.equals(user) && p.equals(pass);
            out.write(new byte[]{1, (byte) (ok ? 0 : 1)});
            if (!ok) { c.close(); return; }
            // request: VER CMD RSV ATYP ADDR PORT
            byte[] h = readN(in, 4);
            if (h[0] != 5) { c.close(); return; }
            String host = readAddress(in, h[3]);
            int port = (readByte(in) << 8) | readByte(in);
            if (h[1] == 1) connect(c, in, out, host, port);
            else if (h[1] == 3) udpAssociate(c, in, out);
            else { reply(out, 7); c.close(); }
        } catch (Throwable e) {
            closeQuietly(c);
        } finally {
            live.remove(c);
        }
    }

    // ------------------------------------------------------------------ TCP

    private void connect(Socket c, InputStream in, OutputStream out, String host, int port) throws IOException {
        final Tunnel t;
        try {
            t = up.openTcp(host, port);
        } catch (IOException e) {
            reply(out, 5);                                       // connection refused
            c.close();
            return;
        }
        AutoCloseable tc = t::close;
        live.add(tc);
        try {
            reply(out, 0);
            c.setSoTimeout(0);
            final long[] seen = {UdpFlow.now()};
            // app -> server
            Thread upT = new Thread(() -> {
                byte[] b = new byte[16300];                      // + AEAD and WS overhead still fits one 16 KB TLS record
                try {
                    int n;
                    while ((n = in.read(b)) > 0) {
                        t.write(b, 0, n);
                        upBytes.addAndGet(n);
                    }
                    t.shutdownOutput();
                    linger(t, c, seen);
                } catch (IOException e) {
                    t.close();
                    closeQuietly(c);
                }
            }, "ajk-socks-up");
            upT.setDaemon(true);
            upT.setPriority(RELAY_PRIORITY);
            upT.start();
            // server -> app (this thread)
            try {
                byte[] d;
                while ((d = t.read()) != null) {
                    seen[0] = UdpFlow.now();
                    out.write(d);
                    downBytes.addAndGet(d.length);
                }
                c.shutdownOutput();
            } catch (IOException e) {
                // either side closed
            }
            try { upT.join(15000); } catch (InterruptedException ignored) { }
        } finally {
            t.close();
            live.remove(tc);
            closeQuietly(c);
        }
    }

    /**
     * The app has hung up. V2RAY has no way to tell the server, and a dead path never answers: such a connection stayed with two
     * threads and its sockets for good, hundreds after a day of use, until the phone had none left for new ones.
     */
    private void linger(Tunnel t, Socket c, long[] seen) {
        try {
            timer.schedule(() -> {
                if (c.isClosed()) return;
                if (UdpFlow.now() - seen[0] < LINGER_MS) { linger(t, c, seen); return; }
                closeQuietly(c);
                execute(t::close);
            }, LINGER_MS / 3, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) { }
    }

    static final long LINGER_MS = 30000;

    // ------------------------------------------------------------------ UDP

    /** One UDP association (= one UDP socket of an app): datagrams [RSV RSV FRAG ATYP ADDR PORT DATA] to / from hev. */
    private final class Assoc implements UdpFlow.Owner {
        final Socket control;
        final DatagramSocket ds;
        volatile SocketAddress peer;
        final Map<String, UdpFlow> flows = new ConcurrentHashMap<>();
        final Map<UdpFlow, byte[]> heads = new ConcurrentHashMap<>();        // [RSV RSV FRAG ATYP ADDR PORT] of each flow's answers
        private int asking;                                       // lookups without an answer yet
        private long lastAsk;
        private boolean other;                                    // carries more than DNS

        Assoc(Socket control, DatagramSocket ds) { this.control = control; this.ds = ds; }

        void reply(byte[] head, byte[] d) {
            SocketAddress to = peer;
            if (to == null) return;
            byte[] o = new byte[head.length + d.length];
            System.arraycopy(head, 0, o, 0, head.length);
            System.arraycopy(d, 0, o, head.length, d.length);
            try { ds.send(new DatagramPacket(o, o.length, to)); } catch (IOException ignored) { }
        }

        @Override public void received(UdpFlow f, byte[] d) {
            byte[] h = heads.get(f);
            if (h == null) return;
            reply(h, d);
            downBytes.addAndGet(d.length);
        }

        @Override public void sent(int n) { upBytes.addAndGet(n); }

        @Override public void closed(UdpFlow f) {
            udpFlows.remove(f);
            heads.remove(f);
            flows.values().remove(f);
        }

        synchronized void dnsAsked() { asking++; lastAsk = UdpFlow.now(); }

        /**
         * Android asks every lookup from a new port, and hev keeps a session for each: threads, sockets and an 86 KB stack
         * for minutes. Answered and nothing else on it for a second: hang up, hev ends its session at once.
         */
        void dnsDone() {
            synchronized (this) {
                asking--;
                if (asking > 0 || other) return;
            }
            try {
                timer.schedule(() -> {
                    synchronized (Assoc.this) {
                        if (asking > 0 || other || UdpFlow.now() - lastAsk < 900) return;
                    }
                    closeQuietly(control);
                }, 1000, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) { }
        }

        /** Reads what the app sends. Nothing in here waits for the network. */
        void pump() {
            byte[] buf = new byte[65535];
            DatagramPacket pk = new DatagramPacket(buf, buf.length);
            while (!ds.isClosed()) {
                pk.setData(buf, 0, buf.length);
                try { ds.receive(pk); } catch (IOException e) { return; }
                if (!pk.getAddress().isLoopbackAddress()) continue;
                SocketAddress from = pk.getSocketAddress();
                if (!from.equals(peer)) peer = from;
                int len = pk.getLength();
                if (len < 10 || buf[2] != 0) continue;                  // fragments are not supported
                int alen = Socks5.addressLength(buf, 3, len);
                if (alen < 0) continue;
                int hdr = 3 + alen;                                     // address length includes ATYP and PORT
                if (hdr >= len) continue;
                int dport = ((buf[hdr - 2] & 0xff) << 8) | (buf[hdr - 1] & 0xff);
                if (dport == 443 && !allowQuic) continue;               // QUIC refused: browsers use TCP
                byte[] data = java.util.Arrays.copyOfRange(buf, hdr, len);
                if (dport == 53 && buf[3] == 1 && data.length >= 12) {
                    int id;
                    do { id = askId.incrementAndGet(); } while (id == 0);
                    dnsAsked();
                    asks.put(id, new DnsAsk(this, java.util.Arrays.copyOfRange(buf, 0, hdr)));
                    dnsUp.addAndGet(data.length);
                    upBytes.addAndGet(data.length);
                    dns.query(id, 1, Pkt.i32(buf, 4), data);
                    dnsTimer();
                    continue;
                }
                String key = new String(buf, 3, alen, java.nio.charset.StandardCharsets.ISO_8859_1);
                UdpFlow f = flows.get(key);
                if (f == null) {
                    String host = addressString(buf, 3);
                    if (host == null) continue;
                    synchronized (this) { other = true; }
                    if (udpFlows.size() >= MAX_UDP_FLOWS) evictOldest();
                    f = new UdpFlow(up, LocalSocks.this::execute, host, dport, this);
                    heads.put(f, java.util.Arrays.copyOfRange(buf, 0, hdr));
                    flows.put(key, f);
                    udpFlows.add(f);
                    f.start();
                }
                f.offer(data);
            }
        }

        void end() {
            ds.close();
            for (UdpFlow f : flows.values()) execute(f::close);
        }
    }

    private void evictOldest() {
        UdpFlow old = null;
        for (UdpFlow f : udpFlows) if (old == null || f.lastUse < old.lastUse) old = f;
        if (old == null) return;
        udpFlows.remove(old);
        execute(old::close);
    }

    private void udpAssociate(Socket c, InputStream in, OutputStream out) throws IOException {
        final DatagramSocket ds = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
        final Assoc a = new Assoc(c, ds);
        try {
            try { ds.setReceiveBufferSize(512 * 1024); } catch (IOException ignored) { }
            int p = ds.getLocalPort();
            execute(a::pump);
            out.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, (byte) (p >> 8), (byte) p});
            out.flush();
            // the association lives as long as the TCP control connection
            c.setSoTimeout(0);
            while (in.read() >= 0) { }
        } finally {
            a.end();
            closeQuietly(c);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static void reply(OutputStream out, int rep) throws IOException {
        out.write(new byte[]{5, (byte) rep, 0, 1, 0, 0, 0, 0, 0, 0});
        out.flush();
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new IOException("closed");
        return b;
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new IOException("closed");
            off += r;
        }
        return b;
    }

    private static String readAddress(InputStream in, int atyp) throws IOException {
        if (atyp == 1) {
            byte[] a = readN(in, 4);
            return (a[0] & 0xff) + "." + (a[1] & 0xff) + "." + (a[2] & 0xff) + "." + (a[3] & 0xff);
        }
        if (atyp == 3) return new String(readN(in, readByte(in)), "ISO-8859-1");
        if (atyp == 4) return InetAddress.getByAddress(readN(in, 16)).getHostAddress();
        throw new IOException("bad address type");
    }

    /** Host of a SOCKS5 address at b[off] (ATYP first). */
    private static String addressString(byte[] b, int off) {
        int t = b[off];
        try {
            if (t == 1) return (b[off + 1] & 0xff) + "." + (b[off + 2] & 0xff) + "." + (b[off + 3] & 0xff) + "." + (b[off + 4] & 0xff);
            if (t == 3) return new String(b, off + 2, b[off + 1] & 0xff, "ISO-8859-1");
            if (t == 4) return InetAddress.getByAddress(java.util.Arrays.copyOfRange(b, off + 1, off + 17)).getHostAddress();
        } catch (Exception ignored) { }
        return null;
    }
}
