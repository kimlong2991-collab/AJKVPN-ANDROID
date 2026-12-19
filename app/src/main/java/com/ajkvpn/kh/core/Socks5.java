package com.ajkvpn.kh.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.Charset;

/**
 * Minimal SOCKS5 client (RFC 1928 + username/password RFC 1929), written by hand: no library.
 * The server entry is a SOCKS5 proxy: address:port = the proxy, "secret" = "user:password" (empty = no login).
 * TCP flows use CONNECT, UDP flows use UDP ASSOCIATE.
 */
final class Socks5 {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int CMD_CONNECT = 1;
    private static final int CMD_UDP = 3;

    private Socks5() { }

    /** What the server answered to a command: the address it bound / will relay from. */
    private static final class Bound {
        InetAddress ip;          // null when the server sent a domain name
        String domain;
        int port;
    }

    // ------------------------------------------------------------------ public entry points
    static Tunnel openTcp(Profile p, String host, int port) throws IOException {
        Socket s = login(p);
        try {
            request(s, CMD_CONNECT, host, port);
            s.setSoTimeout(0);
            return new Tunnel(s);
        } catch (IOException e) {
            closeQuietly(s);
            throw e;
        } catch (RuntimeException e) {
            closeQuietly(s);
            throw new IOException(e.toString());
        }
    }

    static UdpTunnel openUdp(Profile p, String host, int port) throws IOException {
        Socket s = login(p);
        DatagramSocket ds = null;
        try {
            Bound b = request(s, CMD_UDP, "0.0.0.0", 0);
            InetAddress relay = relayAddress(s, b);
            ds = new DatagramSocket();
            ds.connect(relay, b.port);
            s.setSoTimeout(0);
            return new UdpTunnel(s, ds, host, port);
        } catch (IOException e) {
            closeQuietly(s);
            if (ds != null) ds.close();
            throw e;
        } catch (RuntimeException e) {
            closeQuietly(s);
            if (ds != null) ds.close();
            throw new IOException(e.toString());
        }
    }

    // ------------------------------------------------------------------ handshake
    /** TCP to the proxy + method negotiation (+ username / password). Returns the ready control socket. */
    private static Socket login(Profile p) throws IOException {
        Socket s = Transport.tcpToHost(p.address, p.port);
        try {
            s.setSoTimeout(Transport.HANDSHAKE_TIMEOUT_MS);
            OutputStream o = s.getOutputStream();
            InputStream in = s.getInputStream();
            byte[] user = p.socksUser().getBytes(UTF8);
            byte[] pass = p.socksPass().getBytes(UTF8);
            boolean creds = user.length > 0 || pass.length > 0;
            o.write(creds ? new byte[]{5, 2, 2, 0} : new byte[]{5, 1, 0});     // VER, NMETHODS, methods
            o.flush();
            byte[] r = readN(in, 2);
            if (r[0] != 5) throw new IOException("Not a SOCKS5 server");
            int method = r[1] & 0xff;
            if (method == 0xff) throw new IOException(creds ? "SOCKS5 server refused the login method" : "SOCKS5 server needs a username and password");
            if (method == 2) {
                if (!creds) throw new IOException("SOCKS5 server needs a username and password");
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                b.write(1);
                b.write(user.length); b.write(user, 0, user.length);
                b.write(pass.length); b.write(pass, 0, pass.length);
                o.write(b.toByteArray());
                o.flush();
                byte[] a = readN(in, 2);
                if (a[1] != 0) throw new IOException("SOCKS5 login failed (wrong username or password)");
            } else if (method != 0) {
                throw new IOException("SOCKS5 method " + method + " is not supported");
            }
            return s;
        } catch (IOException e) {
            closeQuietly(s);
            throw e;
        } catch (RuntimeException e) {
            closeQuietly(s);
            throw new IOException(e.toString());
        }
    }

    private static Bound request(Socket s, int cmd, String host, int port) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(5); b.write(cmd); b.write(0);                              // VER, CMD, RSV
        byte[] a = address(host);
        b.write(a, 0, a.length);
        b.write(port >> 8 & 0xff); b.write(port & 0xff);
        OutputStream o = s.getOutputStream();
        o.write(b.toByteArray());
        o.flush();

        InputStream in = s.getInputStream();
        byte[] h = readN(in, 4);                                           // VER, REP, RSV, ATYP
        if (h[0] != 5) throw new IOException("Not a SOCKS5 server");
        int rep = h[1] & 0xff;
        Bound r = new Bound();
        int atyp = h[3] & 0xff;
        if (atyp == 1) r.ip = InetAddress.getByAddress(readN(in, 4));
        else if (atyp == 4) r.ip = InetAddress.getByAddress(readN(in, 16));
        else if (atyp == 3) { int n = readN(in, 1)[0] & 0xff; r.domain = new String(readN(in, n), UTF8); }
        else throw new IOException("SOCKS5 server sent an unknown address type");
        byte[] pt = readN(in, 2);
        r.port = (pt[0] & 0xff) << 8 | (pt[1] & 0xff);
        if (rep != 0) throw new IOException(replyText(rep));
        return r;
    }

    /** Where to send UDP datagrams: the address the proxy bound, or the proxy itself when it says 0.0.0.0 / a private address. */
    private static InetAddress relayAddress(Socket control, Bound b) throws IOException {
        InetAddress proxy = control.getInetAddress();
        InetAddress ip = b.ip;
        if (ip == null) ip = b.domain != null && b.domain.length() > 0 ? InetAddress.getByName(b.domain) : proxy;
        boolean unusable = ip.isAnyLocalAddress() || ip.isLoopbackAddress()
                || (ip.isSiteLocalAddress() && !proxy.isSiteLocalAddress() && !proxy.isLoopbackAddress());
        return unusable ? proxy : ip;
    }

    private static String replyText(int rep) {
        switch (rep) {
            case 1: return "SOCKS5: general server failure";
            case 2: return "SOCKS5: connection not allowed by the proxy";
            case 3: return "SOCKS5: network unreachable";
            case 4: return "SOCKS5: host unreachable";
            case 5: return "SOCKS5: connection refused";
            case 6: return "SOCKS5: TTL expired";
            case 7: return "SOCKS5: command not supported by the proxy";
            case 8: return "SOCKS5: address type not supported";
            default: return "SOCKS5: error " + rep;
        }
    }

    // ------------------------------------------------------------------ addresses
    /** ATYP + address bytes for [host]: IPv4 / IPv6 literal, else a domain name (the proxy resolves it). No DNS lookup here. */
    static byte[] address(String host) throws IOException {
        String h = host == null ? "" : host.trim();
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if (h.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
            String[] w = h.split("\\.");
            byte[] v4 = new byte[4];
            boolean ok = true;
            for (int i = 0; i < 4; i++) {
                int n = Integer.parseInt(w[i]);
                if (n > 255) ok = false;
                v4[i] = (byte) n;
            }
            if (ok) return concat(new byte[]{1}, v4);
        }
        if (h.indexOf(':') >= 0) {                                         // IPv6 literal (never a DNS name)
            byte[] v = InetAddress.getByName(h).getAddress();
            return v.length == 16 ? concat(new byte[]{4}, v) : concat(new byte[]{1}, v);
        }
        byte[] d = h.getBytes(UTF8);
        if (d.length == 0 || d.length > 255) throw new IOException("Bad destination host");
        return concat(new byte[]{3, (byte) d.length}, d);
    }

    /** Length of the ATYP + address + port block starting at [off] of a UDP datagram, or -1 when malformed. */
    static int addressLength(byte[] d, int off, int end) {
        if (off >= end) return -1;
        int atyp = d[off] & 0xff;
        int n;
        if (atyp == 1) n = 1 + 4;
        else if (atyp == 4) n = 1 + 16;
        else if (atyp == 3) { if (off + 1 >= end) return -1; n = 2 + (d[off + 1] & 0xff); }
        else return -1;
        n += 2;                                                            // port
        return off + n <= end ? n : -1;
    }

    // ------------------------------------------------------------------ io helpers
    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int got = 0;
        while (got < n) {
            int r = in.read(b, got, n - got);
            if (r < 0) throw new IOException("SOCKS5 server closed the connection");
            got += r;
        }
        return b;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    private static void closeQuietly(Socket s) {
        try { s.close(); } catch (IOException ignored) { }
    }
}
