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
import java.util.concurrent.atomic.AtomicLong;

/**
 * SOCKS5 server on 127.0.0.1 for tun2socks (the gVisor packet engine): tun2socks terminates every TCP / UDP flow of
 * the phone and hands it here; each one is opened through the AJK client ({@link Upstream}), so every server type
 * (AJK WS / XHTTP / DNS / VDNS, V2Ray, SOCKS5 ...) works unchanged.
 *
 * Login with a random user / password (RFC 1929): another app on the phone cannot use it as an open proxy.
 * CONNECT and UDP ASSOCIATE (the two commands tun2socks uses). UDP 443 (QUIC) is refused unless allowed, so browsers
 * use TCP, like the built-in engine.
 */
public final class LocalSocks implements DataPlane {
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

    public LocalSocks(Upstream up) throws IOException {
        this.up = up;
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

    public void setAllowQuic(boolean on) { allowQuic = on; }

    @Override public long bytesUp() { return upBytes.get(); }
    @Override public long bytesDown() { return downBytes.get(); }

    /** Network switched: every running flow rides on the old path - close them, the apps reconnect at once. */
    @Override public void networkChanged(boolean hard) { closeAll(); }

    @Override public void stop() {
        running = false;
        try { server.close(); } catch (IOException ignored) { }
        closeAll();
        Runnable r = onStop;
        if (r != null) r.run();
    }

    private void closeAll() {
        for (AutoCloseable c : live.toArray(new AutoCloseable[0])) closeQuietly(c);
        live.clear();
    }

    private static void closeQuietly(AutoCloseable c) {
        try { if (c != null) c.close(); } catch (Exception ignored) { }
    }

    private void acceptLoop() {
        while (running) {
            final Socket c;
            try {
                c = server.accept();
            } catch (IOException e) {
                if (!running) return;
                continue;
            }
            Thread t = new Thread(() -> serve(c), "ajk-socks");
            t.setPriority(RELAY_PRIORITY);
            t.setDaemon(true);
            t.start();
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
        } catch (Exception e) {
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

    // ------------------------------------------------------------------ UDP

    /** One UDP association: datagrams [RSV RSV FRAG ATYP ADDR PORT DATA] to / from tun2socks; one tunnel per destination. */
    private void udpAssociate(Socket c, InputStream in, OutputStream out) throws IOException {
        final DatagramSocket ds = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
        live.add(ds);
        final Map<String, UdpTunnel> flows = new ConcurrentHashMap<>();
        final SocketAddress[] peer = new SocketAddress[1];
        try {
            int p = ds.getLocalPort();
            out.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, (byte) (p >> 8), (byte) p});
            out.flush();
            Thread pump = new Thread(() -> {
                byte[] buf = new byte[65535];
                while (!ds.isClosed()) {
                    DatagramPacket pk = new DatagramPacket(buf, buf.length);
                    try { ds.receive(pk); } catch (IOException e) { return; }
                    if (!pk.getAddress().isLoopbackAddress()) continue;
                    peer[0] = pk.getSocketAddress();
                    int len = pk.getLength();
                    if (len < 10 || buf[2] != 0) continue;              // fragments are not supported
                    int alen = Socks5.addressLength(buf, 3, len);
                    if (alen < 0) continue;
                    int hdr = 3 + alen;                                  // address length includes ATYP and PORT
                    if (hdr >= len) continue;
                    int dport = ((buf[hdr - 2] & 0xff) << 8) | (buf[hdr - 1] & 0xff);
                    if (dport == 443 && !allowQuic) continue;            // QUIC refused: browsers use TCP
                    String key = new String(buf, 3, alen, java.nio.charset.StandardCharsets.ISO_8859_1);
                    UdpTunnel ut = flows.get(key);
                    if (ut == null) {
                        String host = addressString(buf, 3);
                        if (host == null || flows.size() >= 512) continue;
                        try {
                            ut = up.openUdp(host, dport);
                        } catch (IOException e) {
                            continue;
                        }
                        final UdpTunnel f = ut;
                        final byte[] head = java.util.Arrays.copyOfRange(buf, 0, hdr);
                        flows.put(key, f);
                        AutoCloseable fc = f::close;
                        live.add(fc);
                        Thread rd = new Thread(() -> {
                            try {
                                byte[] d;
                                while ((d = f.recv()) != null) {
                                    byte[] o = new byte[head.length + d.length];
                                    System.arraycopy(head, 0, o, 0, head.length);
                                    System.arraycopy(d, 0, o, head.length, d.length);
                                    SocketAddress to = peer[0];
                                    if (to != null) ds.send(new DatagramPacket(o, o.length, to));
                                    downBytes.addAndGet(d.length);
                                }
                            } catch (IOException ignored) {
                            } finally {
                                flows.remove(key, f);
                                live.remove(fc);
                                f.close();
                            }
                        }, "ajk-socks-udp");
                        rd.setDaemon(true);
                        rd.setPriority(RELAY_PRIORITY);
                        rd.start();
                    }
                    try {
                        ut.send(buf, hdr, len - hdr);
                        upBytes.addAndGet(len - hdr);
                    } catch (IOException e) {
                        flows.remove(key, ut);
                        ut.close();
                    }
                }
            }, "ajk-socks-udp-pump");
            pump.setDaemon(true);
            pump.setPriority(RELAY_PRIORITY);
            pump.start();
            // the association lives as long as the TCP control connection
            c.setSoTimeout(0);
            while (in.read() >= 0) { }
        } finally {
            ds.close();
            live.remove(ds);
            for (UdpTunnel f : flows.values()) f.close();
            flows.clear();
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
