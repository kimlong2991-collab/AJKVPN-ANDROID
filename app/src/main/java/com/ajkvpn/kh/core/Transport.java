package com.ajkvpn.kh.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.concurrent.ConcurrentHashMap;
import java.net.Socket;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** Opens the raw (optionally TLS) socket for a profile and the AJK stream on top of it. */
final class Transport {
    static final int CONNECT_TIMEOUT_MS = 10000;
    /** Requested TCP send / receive buffer (bytes); the kernel clamps it to its configured maximum. */
    static final int SOCK_BUF = 4 * 1024 * 1024;
    static final int HANDSHAKE_TIMEOUT_MS = 15000;
    /** Send buffer of a connection that carries one game / call UDP flow. */
    static final int GAME_SOCK_BUF = 64 * 1024;

    static void lowLatency(Socket s) {
        if (s == null) return;
        try { s.setSendBufferSize(GAME_SOCK_BUF); } catch (Exception ignored) { }
    }

    /**
     * Asking for a fixed buffer switches the kernel's automatic buffer tuning OFF and is cut to the phone's rmem_max /
     * wmem_max. On phones where that maximum is small (212 KB is common) every download was held to that window: at 100 ms
     * about 15 Mbit/s, whatever the link could do. So the fixed size is used only where the phone really grants it;
     * elsewhere the kernel sizes the buffers itself (up to tcp_rmem / tcp_wmem, several MB). Checked once.
     */
    private static volatile Boolean bigRcv, bigSnd;

    private static void probeBuffers() {
        if (bigSnd != null) return;
        boolean r = false, w = false;
        try (Socket t = new Socket()) {
            t.setReceiveBufferSize(SOCK_BUF);
            t.setSendBufferSize(SOCK_BUF);
            r = t.getReceiveBufferSize() >= SOCK_BUF;
            w = t.getSendBufferSize() >= SOCK_BUF;
        } catch (Exception ignored) { }
        bigRcv = r;
        bigSnd = w;
    }

    /** The phone grants large fixed receive buffers. */
    static boolean bigReceive() {
        probeBuffers();
        return bigRcv;
    }

    /** Overridable for tests. On Android the default verifier is the platform one. */
    static volatile HostnameVerifier hostnameVerifier = null;

    private static SSLSocketFactory secureFactory;

    /** Standard platform validation (system trust store + hostname check in {@link #tlsOver}). */
    static synchronized SSLSocketFactory factory() throws IOException {
        try {
            if (secureFactory == null) {
                SSLContext c = SSLContext.getInstance("TLS");
                c.init(null, null, null);
                secureFactory = c.getSocketFactory();
            }
            return secureFactory;
        } catch (Exception e) {
            throw new IOException("TLS init failed: " + e.getMessage());
        }
    }

    /**
     * Self-signed mode: the certificate chain is not validated against a CA, but the leaf certificate is pinned
     * (trust on first use, see {@link TlsPins}) for this host:port, so a different certificate is always rejected.
     */
    static SSLSocketFactory pinnedFactory(final String host, final int port) throws IOException {
        // one factory per server: a new one each time had an empty session cache, so every connection to a self-signed
        // server paid a full TLS handshake (certificate + signature) instead of a short resumed one
        String key = TlsPins.key(host, port);
        SSLSocketFactory f = PINNED.get(key);
        if (f == null) {
            f = newPinnedFactory(host, port);
            PINNED.put(key, f);
        }
        return f;
    }

    private static final ConcurrentHashMap<String, SSLSocketFactory> PINNED = new ConcurrentHashMap<String, SSLSocketFactory>();

    /** The pin of this server was reset: its remembered TLS sessions go too. */
    static void forgetPinned(String key) { PINNED.remove(key); }

    private static SSLSocketFactory newPinnedFactory(final String host, final int port) throws IOException {
        try {
            SSLContext c = SSLContext.getInstance("TLS");
            c.init(null, new TrustManager[]{new X509TrustManager() {
                public void checkClientTrusted(X509Certificate[] chain, String authType) throws java.security.cert.CertificateException {
                    throw new java.security.cert.CertificateException("client certificates are not used");
                }
                public void checkServerTrusted(X509Certificate[] chain, String authType) throws java.security.cert.CertificateException {
                    TlsPins.check(host, port, chain);
                }
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }}, new SecureRandom());
            return c.getSocketFactory();
        } catch (Exception e) {
            throw new IOException("TLS init failed: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ server address cache
    private static final long ADDR_TTL_MS = 10 * 60 * 1000L;
    private static final class Addrs {
        final InetAddress[] list; final long at;
        Addrs(InetAddress[] l, long at) { this.list = l; this.at = at; }
    }
    private static final ConcurrentHashMap<String, Addrs> ADDR_CACHE = new ConcurrentHashMap<String, Addrs>();

    private static final ConcurrentHashMap<String, Boolean> REFRESHING = new ConcurrentHashMap<String, Boolean>();

    private static InetAddress[] resolve(String host) throws UnknownHostException {
        InetAddress[] all = null;
        if (RealNet.foreignVpnActive()) {                       // another VPN (V2Box ...) is on: ask the real network's DNS first
            android.net.Network rn = RealNet.best();
            if (rn != null) all = RealNet.resolve(rn, host);
        }
        if (all == null || all.length == 0) all = InetAddress.getAllByName(host);
        java.util.ArrayList<InetAddress> v4 = new java.util.ArrayList<InetAddress>();
        java.util.ArrayList<InetAddress> v6 = new java.util.ArrayList<InetAddress>();
        for (InetAddress i : all) { if (i instanceof java.net.Inet4Address) v4.add(i); else v6.add(i); }
        v4.addAll(v6);
        return v4.toArray(new InetAddress[0]);
    }

    /**
     * Resolved addresses of the AJK server, cached (IPv4 first, the address that worked last first of all).
     * An expired entry is returned at once and refreshed in the background, so a new connection never waits for the
     * (possibly slow) system resolver once the server has been looked up. A stale entry is also used if the resolver fails.
     */
    static InetAddress[] lookup(final String host) throws UnknownHostException {
        final String key = host.toLowerCase();
        Addrs a = ADDR_CACHE.get(key);
        long now = System.currentTimeMillis();
        if (a != null && now - a.at < ADDR_TTL_MS) return a.list;
        if (a != null) {
            if (REFRESHING.putIfAbsent(key, Boolean.TRUE) == null) {
                Thread t = new Thread(new Runnable() {
                    public void run() {
                        try {
                            InetAddress[] r = resolve(host);
                            if (r.length > 0) ADDR_CACHE.put(key, new Addrs(r, System.currentTimeMillis()));
                        } catch (Throwable ignored) {
                        } finally {
                            REFRESHING.remove(key);
                        }
                    }
                }, "ajk-resolve");
                t.setDaemon(true);
                t.start();
            }
            return a.list;
        }
        InetAddress[] r = resolveSoon(host, LAST.get(key));
        if (r.length > 0) {
            // old addresses are only a bridge: asked again soon
            ADDR_CACHE.put(key, new Addrs(r, r == LAST.get(key) ? now - ADDR_TTL_MS + 5000 : now));
            LAST.put(key, r);
        }
        return r;
    }

    static void forgetAddress(String host) { ADDR_CACHE.remove(host.toLowerCase()); }

    /** The network changed: cached addresses and what worked on the old network mean nothing now. */
    static void forgetAll() { ADDR_CACHE.clear(); }

    /** The last addresses that were ever found for a server: a new network whose DNS is not ready yet must not stop us. */
    private static final ConcurrentHashMap<String, InetAddress[]> LAST = new ConcurrentHashMap<String, InetAddress[]>();

    private static InetAddress[] resolveSoon(final String host, final InetAddress[] last) throws UnknownHostException {
        if (last == null) return resolve(host);
        java.util.concurrent.FutureTask<InetAddress[]> f = new java.util.concurrent.FutureTask<InetAddress[]>(
                new java.util.concurrent.Callable<InetAddress[]>() {
                    public InetAddress[] call() throws Exception { return resolve(host); }
                });
        Thread t = new Thread(f, "ajk-resolve");
        t.setDaemon(true);
        t.start();
        try {
            InetAddress[] r = f.get(2500, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (r.length > 0) return r;
        } catch (InterruptedException e) {
            throw new UnknownHostException("interrupted");
        } catch (Exception ignored) { }
        return last;
    }

    // ------------------------------------------------------------------ every open connection to a server
    // Android ties a socket to the network it was opened on. After a change such a socket is dead but says so only after minutes,
    // and so does a connect or a TLS handshake that was just running. They are all closed at once then, whoever waits on them.
    private static final java.util.Set<Socket> OPEN =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<Socket, Boolean>());
    private static int epoch;

    private static int track(Socket s) {
        synchronized (OPEN) { OPEN.add(s); return epoch; }
    }

    static int openCount() {
        int n = 0;
        synchronized (OPEN) { for (Socket s : OPEN) if (!s.isClosed()) n++; }
        return n;
    }

    static void dropAll() {
        java.util.ArrayList<Socket> all;
        synchronized (OPEN) { epoch++; all = new java.util.ArrayList<Socket>(OPEN); OPEN.clear(); }
        for (Socket s : all) {
            try { s.setSoLinger(true, 0); } catch (Exception ignored) { }        // nothing to flush into a dead network
            try { s.close(); } catch (Exception ignored) { }
        }
    }

    /**
     * A path that died without a word (mobile dead spot, NAT that forgot us): sent data without an answer ends the connection after
     * 25 s instead of ~15 minutes, a quiet connection is asked once a minute whether it is still there (was: 2 hours).
     */
    private static void liveness(Socket s) {
        try {
            android.os.ParcelFileDescriptor d = android.os.ParcelFileDescriptor.fromSocket(s);
            try {
                java.io.FileDescriptor fd = d.getFileDescriptor();
                int[][] o = {{4, 60}, {5, 10}, {6, 3}, {18, 25000}};     // TCP_KEEPIDLE, KEEPINTVL, KEEPCNT, USER_TIMEOUT
                for (int[] x : o) android.system.Os.setsockoptInt(fd, 6, x[0], x[1]);
            } finally {
                d.close();
            }
        } catch (Throwable ignored) { }                                          // not on this phone: as before
    }

    /** [ip] connected: try it first next time (a dead first address used to cost a 4 s timeout on every connection). */
    private static void markGood(String host, InetAddress ip) {
        String key = host.toLowerCase();
        Addrs a = ADDR_CACHE.get(key);
        if (a == null || a.list.length < 2 || a.list[0].equals(ip)) return;
        InetAddress[] n = new InetAddress[a.list.length];
        n[0] = ip;
        int j = 1;
        for (InetAddress i : a.list) if (!i.equals(ip)) n[j++] = i;
        if (j == n.length) ADDR_CACHE.put(key, new Addrs(n, a.at));
    }

    private static Socket tcpTo(InetAddress ip, int port, int timeout) throws IOException {
        return tcpTo(ip, port, timeout, null);
    }

    /** [net] != null: the socket is bound to that real network first (goes round another VPN that allows it). */
    private static Socket tcpTo(InetAddress ip, int port, int timeout, android.net.Network net) throws IOException {
        Socket raw = new Socket();
        int e0 = track(raw);
        try {
            if (net != null && !RealNet.bind(net, raw)) throw new IOException("cannot bind to the real network");
            raw.setTcpNoDelay(true);
            raw.setKeepAlive(true);
            try { raw.setTrafficClass(0x10); } catch (Exception ignored) { }      // IPTOS_LOWDELAY
            try { raw.setPerformancePreferences(0, 2, 1); } catch (Exception ignored) { }
            // Bandwidth-delay product: 20 Mbit/s x 600 ms = 1.5 MB in flight. The default send buffer caps the upload
            // well below that. Set BEFORE connect so the receive window scale is negotiated for the larger buffer too.
            // Only where the phone grants the full size: see probeBuffers.
            probeBuffers();
            if (bigSnd) try { raw.setSendBufferSize(SOCK_BUF); } catch (Exception ignored) { }
            if (bigRcv) try { raw.setReceiveBufferSize(SOCK_BUF); } catch (Exception ignored) { }
            raw.connect(new InetSocketAddress(ip, port), timeout);
            synchronized (OPEN) { if (epoch != e0) throw new IOException("the network changed"); }
            liveness(raw);
            return raw;
        } catch (IOException e) {
            try { raw.close(); } catch (IOException ignored) { }
            throw e;
        }
    }

    /** Plain TCP connection to host:port (server or proxy), trying every resolved address. */
    static Socket tcpToHost(String host, int port) throws IOException {
        InetAddress[] ips = lookup(host);
        if (ips.length == 0) throw new UnknownHostException(host);
        Socket raw = null;
        IOException last = null;
        if (RealNet.foreignVpnActive()) {                      // another VPN is connected: try the real network first (short), then the normal route
            android.net.Network rn = RealNet.best();
            for (int i = 0; rn != null && i < ips.length && raw == null; i++) {
                try {
                    raw = tcpTo(ips[i], port, 3500, rn);
                    if (i > 0) markGood(host, ips[i]);
                } catch (IOException e) {
                    if (e.getMessage() != null && e.getMessage().startsWith("cannot bind")) break;   // bypass not allowed: no use trying the other addresses
                }
            }
            if (raw != null) return raw;
        }
        for (int i = 0; i < ips.length && raw == null; i++) {
            try {
                raw = tcpTo(ips[i], port, i == ips.length - 1 ? CONNECT_TIMEOUT_MS : 4000);
                if (i > 0) markGood(host, ips[i]);
            } catch (IOException e) {
                last = e;
            }
        }
        if (raw == null) {
            forgetAddress(host);                            // maybe the server moved: look it up again next time
            throw last != null ? last : new IOException("connect failed");
        }
        return raw;
    }

    /** The TCP socket under each TLS one: only that has kernel options. */
    private static final java.util.Map<Socket, Socket> UNDER =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<Socket, Socket>());

    static void over(Socket tls, Socket raw) { UNDER.put(tls, raw); }

    static Socket raw(Socket s) {
        Socket r = s == null ? null : UNDER.get(s);
        return r != null ? r : s;
    }

    /** TLS on top of an open socket (SNI + certificate check of the profile). Closes [raw] on failure. */
    private static Socket tlsOver(Socket raw, Profile p) throws IOException {
        try {
            String sni = p.serverName();
            SSLSocketFactory f = p.insecure ? pinnedFactory(sni, p.port) : factory();
            SSLSocket ss = (SSLSocket) f.createSocket(raw, sni, p.port, true);
            ss.setUseClientMode(true);
            over(ss, raw);
            ss.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            ss.startHandshake();
            if (!p.insecure) {
                HostnameVerifier v = hostnameVerifier != null ? hostnameVerifier : HttpsURLConnection.getDefaultHostnameVerifier();
                SSLSession sess = ss.getSession();
                if (!v.verify(sni, sess)) {
                    try { ss.close(); } catch (IOException ignored) { }
                    throw new IOException("TLS certificate does not match " + sni);
                }
            }
            ss.setSoTimeout(0);
            return ss;
        } catch (IOException e) {
            try { raw.close(); } catch (IOException ignored) { }
            throw e;
        } catch (RuntimeException e) {
            try { raw.close(); } catch (IOException ignored) { }
            throw new IOException(e.toString());
        }
    }

    /** An open connection. [head] is set when the WebSocket handshake was already sent through the payload and its answer read. */
    static final class Link {
        final Socket sock;
        final String head;
        final String key;       // Sec-WebSocket-Key that went out inside the payload (when [head] != null)
        Link(Socket s, String head, String key) { this.sock = s; this.head = head; this.key = key; }
    }

    /** TCP (+TLS) connection to the server of this profile (through the proxy when one is set). */
    static Socket connect(Profile p) throws IOException {
        return dial(p, null).sock;
    }

    /**
     * Opens the connection.
     * <ul>
     * <li>no proxy: direct TCP (+TLS)</li>
     * <li>proxy, no payload: HTTP CONNECT tunnel through the proxy (+TLS)</li>
     * <li>proxy + payload, security none: the payload is sent over plain TCP (see {@link Injector})</li>
     * <li>proxy + payload, security tls: TLS first, then the payload inside it; a payload that starts with CONNECT
     *     is sent in plain text and TLS starts after the proxy's answer</li>
     * </ul>
     * @param wsKey Sec-WebSocket-Key of the handshake about to be made (WebSocket only, else null). When the payload
     *              contains the handshake the returned [Link.head] holds the server's answer.
     */
    static Link dial(Profile p, String wsKey) throws IOException {
        if (!p.hasProxy()) {
            Socket raw = tcpToHost(p.address, p.port);
            return new Link(p.isTls() ? tlsOver(raw, p) : raw, null, null);
        }
        Socket raw = tcpToHost(p.proxyHost(), p.proxyPort());
        try {
            if (!Injector.active(p)) {
                tunnel(raw, p);
                return new Link(p.isTls() ? tlsOver(raw, p) : raw, null, null);
            }
            boolean tlsFirst = p.isTls() && !Injector.isConnect(p);
            if (tlsFirst) raw = tlsOver(raw, p);
            Injector.Plan plan = Injector.build(p, wsKey, wsKey != null && (tlsFirst || !p.isTls()));
            OutputStream o = raw.getOutputStream();
            for (int i = 0; i < plan.parts.length; i++) {
                o.write(plan.parts[i]);
                o.flush();
                if (i < plan.parts.length - 1) {
                    try { Thread.sleep(150); } catch (InterruptedException e) { throw new IOException("interrupted"); }
                }
            }
            InputStream in = raw.getInputStream();                 // unbuffered: nothing is read past the answers
            raw.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            int front = plan.handshake ? plan.requests - 1 : plan.requests;
            String last = null;
            for (int i = 0; i < front; i++) {
                String h = readHead(in);
                if (statusIs(h, "101")) {                           // the proxy switched to a plain tunnel already
                    if (plan.handshake) last = h;
                    break;
                }
                skipBody(in, h);
            }
            if (plan.handshake && last == null) last = readHead(in);
            raw.setSoTimeout(0);
            return new Link(p.isTls() && !tlsFirst ? tlsOver(raw, p) : raw, last, plan.wsKey);
        } catch (IOException e) {
            try { raw.close(); } catch (IOException ignored) { }
            throw e;
        } catch (RuntimeException e) {
            try { raw.close(); } catch (IOException ignored) { }
            throw new IOException(e.toString());
        }
    }

    /** HTTP CONNECT host:port through the proxy; any 2xx answer opens the tunnel. */
    private static void tunnel(Socket raw, Profile p) throws IOException {
        String target = (p.address.indexOf(':') >= 0 ? "[" + p.address + "]" : p.address) + ":" + p.port;
        OutputStream o = raw.getOutputStream();
        o.write(("CONNECT " + target + " HTTP/1.1\r\nHost: " + target + "\r\nProxy-Connection: keep-alive\r\n"
                + "User-Agent: Mozilla/5.0\r\n\r\n").getBytes("ISO-8859-1"));
        o.flush();
        raw.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
        String h = readHead(raw.getInputStream());
        raw.setSoTimeout(0);
        int nl = h.indexOf("\r\n");
        String first = nl >= 0 ? h.substring(0, nl) : h;
        String[] w = first.split(" ", 3);
        if (w.length < 2 || !w[1].startsWith("2")) throw new IOException("proxy refused CONNECT: " + first);
    }

    /** Reads and drops the body that belongs to an answer head (Content-Length or chunked). */
    static void skipBody(InputStream in, String head) throws IOException {
        if (statusIs(head, "204") || statusIs(head, "304") || statusIs(head, "100")) return;
        boolean chunked = false;
        for (String line : head.split("\r\n")) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).trim().equalsIgnoreCase("transfer-encoding")
                    && line.substring(c + 1).toLowerCase(java.util.Locale.US).contains("chunked")) chunked = true;
        }
        if (chunked) {
            while (true) {
                String line = readLine(in);
                int semi = line.indexOf(';');
                if (semi >= 0) line = line.substring(0, semi);
                int size;
                try { size = Integer.parseInt(line.trim(), 16); } catch (NumberFormatException e) { throw new IOException("bad chunk size from proxy"); }
                if (size == 0) { while (readLine(in).length() > 0) { } break; }   // trailers up to the blank line
                drop(in, size + 2L);
            }
            return;
        }
        drop(in, contentLength(head));
    }

    private static void drop(InputStream in, long n) throws IOException {
        byte[] buf = new byte[4096];
        while (n > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, n));
            if (r < 0) throw new IOException("connection closed during HTTP body");
            n -= r;
        }
    }

    static Stream open(Profile p) throws IOException {
        if (p.isVayDns()) return new VayStream(VayDns.open(p));
        if (p.isDnsLike()) return new DnsStream(p);
        if (Profile.TYPE_WS.equals(p.type)) return WsStream.open(p);
        return new XhttpStream(p);
    }

    /** Reads an HTTP head (up to and including the blank line) one byte at a time. */
    static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(256);
        int state = 0;
        while (true) {
            int b = in.read();
            if (b < 0) throw new IOException("connection closed during HTTP header");
            bo.write(b);
            if (bo.size() > 16384) throw new IOException("HTTP header too large");
            if (b == '\r' && (state == 0 || state == 2)) state++;
            else if (b == '\n' && (state == 1 || state == 3)) { state++; if (state == 4) break; }
            else state = (b == '\r') ? 1 : 0;
        }
        return new String(bo.toByteArray(), "ISO-8859-1");
    }

    /** Reads one CRLF-terminated line. */
    static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        while (true) {
            int b = in.read();
            if (b < 0) throw new IOException("connection closed");
            if (b == '\n') break;
            if (b != '\r') sb.append((char) b);
            if (sb.length() > 4096) throw new IOException("line too long");
        }
        return sb.toString();
    }

    static boolean statusIs(String head, String code) {
        int nl = head.indexOf("\r\n");
        String first = nl >= 0 ? head.substring(0, nl) : head;
        return first.contains(" " + code);
    }

    static int contentLength(String head) {
        for (String line : head.split("\r\n")) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).trim().equalsIgnoreCase("content-length")) {
                try { return Integer.parseInt(line.substring(c + 1).trim()); } catch (NumberFormatException e) { return 0; }
            }
        }
        return 0;
    }
}
