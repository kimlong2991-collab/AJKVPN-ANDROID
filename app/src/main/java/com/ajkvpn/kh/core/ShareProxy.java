package com.ajkvpn.kh.core;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * "Share VPN over hotspot". Android does not route hotspot guests into the phone's VPN: a tablet / laptop on the hotspot
 * uses the plain mobile data. This proxy (HTTP and SOCKS5 on one port) brings it into the tunnel: the guest sets the
 * phone's hotspot address and port {@link #PORT} as its Wi-Fi proxy. Only guests that {@link Guard} accepts are served.
 */
public final class ShareProxy {
    public static final int PORT = 10809;
    private static final int MAX_CONNS = 128;
    private static final int MAX_HEAD = 32 * 1024;

    /** local = the phone's address the guest connected to, remote = the guest. */
    public interface Guard { boolean allowed(InetAddress local, InetAddress remote); }

    private final Upstream up;
    private final Guard guard;
    private final ServerSocket server;
    private final Set<Socket> socks = ConcurrentHashMap.newKeySet();
    private final AtomicLong upBytes = new AtomicLong(), downBytes = new AtomicLong();
    private volatile boolean running = true;

    public ShareProxy(Upstream up, String bind, int port, Guard guard) throws IOException {
        this.up = up;
        this.guard = guard;
        server = new ServerSocket();
        try {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(InetAddress.getByName(bind), port), 64);
        } catch (IOException e) {
            server.close();
            throw e;
        }
        thread(this::acceptLoop, "ajk-share-accept");
    }

    public int port() { return server.getLocalPort(); }
    public long bytesUp() { return upBytes.get(); }
    public long bytesDown() { return downBytes.get(); }

    /** The phone switched network: the guests' connections ride on the old path, their apps reconnect at once. */
    public void reset() { for (Socket s : socks.toArray(new Socket[0])) close(s); }

    public void stop() {
        running = false;
        try { server.close(); } catch (IOException ignored) { }
        reset();
    }

    private static void close(Socket s) { try { s.close(); } catch (IOException ignored) { } }

    private static Thread thread(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private void acceptLoop() {
        while (running) {
            final Socket c;
            try {
                c = server.accept();
            } catch (IOException e) {
                if (!running) return;
                try { Thread.sleep(100); } catch (InterruptedException x) { return; }
                continue;
            }
            if (socks.size() >= MAX_CONNS || !guard.allowed(c.getLocalAddress(), c.getInetAddress())) {
                close(c);
                continue;
            }
            socks.add(c);
            if (!running) close(c);
            thread(() -> {
                try {
                    c.setTcpNoDelay(true);
                    c.setSoTimeout(30000);
                    InputStream in = new BufferedInputStream(c.getInputStream(), 16384);
                    in.mark(1);
                    int first = in.read();
                    in.reset();
                    if (first == 5) socks5(c, in, c.getOutputStream());
                    else if (first >= 0) http(c, in, c.getOutputStream());
                } catch (Exception ignored) {
                } finally {
                    socks.remove(c);
                    close(c);
                }
            }, "ajk-share");
        }
    }

    // ------------------------------------------------------------------ SOCKS5 (no login, CONNECT only)

    private void socks5(Socket c, InputStream in, OutputStream out) throws IOException {
        byte[] h = readN(in, 2);
        readN(in, h[1] & 0xff);
        out.write(new byte[]{5, 0});
        h = readN(in, 4);
        String host;
        if (h[3] == 1) {
            byte[] a = readN(in, 4);
            host = (a[0] & 0xff) + "." + (a[1] & 0xff) + "." + (a[2] & 0xff) + "." + (a[3] & 0xff);
        } else if (h[3] == 3) {
            host = new String(readN(in, readN(in, 1)[0] & 0xff), StandardCharsets.ISO_8859_1);
        } else {
            rep(out, 8);                                         // IPv6: the tunnel carries IPv4 and names
            return;
        }
        byte[] p = readN(in, 2);
        if (h[1] != 1) { rep(out, 7); return; }
        Tunnel t;
        try {
            t = up.openTcp(host, ((p[0] & 0xff) << 8) | (p[1] & 0xff));
        } catch (IOException e) {
            rep(out, 5);
            return;
        }
        try {
            rep(out, 0);
            relay(c, in, out, t);
        } finally {
            t.close();
        }
    }

    private static void rep(OutputStream out, int r) throws IOException {
        out.write(new byte[]{5, (byte) r, 0, 1, 0, 0, 0, 0, 0, 0});
        out.flush();
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        for (int off = 0; off < n; ) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new IOException("closed");
            off += r;
        }
        return b;
    }

    // ------------------------------------------------------------------ HTTP: CONNECT (https) and plain http:// requests

    private static void fail(OutputStream out, String status) throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private void http(Socket c, InputStream in, OutputStream out) throws IOException {
        List<String> lines = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (int size = 0; ; ) {
            int b = in.read();
            if (b < 0) return;
            if (++size > MAX_HEAD) { fail(out, "431 Request Header Fields Too Large"); return; }
            if (b != '\n') { sb.append((char) b); continue; }
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\r') sb.setLength(sb.length() - 1);
            if (sb.length() == 0) {
                if (lines.isEmpty()) continue;
                break;
            }
            lines.add(sb.toString());
            sb.setLength(0);
        }
        String[] first = lines.get(0).trim().split("\\s+");
        if (first.length != 3 || !first[2].startsWith("HTTP/1.")) { fail(out, "400 Bad Request"); return; }
        boolean connect = first[0].equals("CONNECT");
        String target = first[1], path = "/";
        int port = 443;
        if (!connect) {
            if (!target.regionMatches(true, 0, "http://", 0, 7)) { fail(out, "400 Bad Request"); return; }
            target = target.substring(7);
            port = 80;
            int i = 0;
            while (i < target.length() && target.charAt(i) != '/' && target.charAt(i) != '?') i++;
            if (i < target.length()) path = (target.charAt(i) == '?' ? "/" : "") + target.substring(i);
            target = target.substring(0, i);
            target = target.substring(target.lastIndexOf('@') + 1);
        }
        int colon = target.lastIndexOf(':');
        if (colon >= 0) {
            try { port = Integer.parseInt(target.substring(colon + 1)); } catch (NumberFormatException e) { port = 0; }
            target = target.substring(0, colon);
        }
        if (port < 1 || port > 65535 || target.isEmpty() || target.length() > 255 || target.indexOf(':') >= 0 || target.indexOf('[') >= 0) {
            fail(out, "400 Bad Request");
            return;
        }
        Tunnel t;
        try {
            t = up.openTcp(target, port);
        } catch (IOException e) {
            fail(out, "502 Bad Gateway");
            return;
        }
        try {
            if (connect) {
                out.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            } else {
                StringBuilder o = new StringBuilder(first[0] + " " + path + " " + first[2] + "\r\n"), conn = new StringBuilder();
                boolean upgrade = false;
                for (String l : lines.subList(1, lines.size())) {
                    int x = l.indexOf(':');
                    String name = (x < 0 ? l : l.substring(0, x)).trim().toLowerCase(java.util.Locale.ROOT);
                    if (name.equals("proxy-connection") || name.equals("proxy-authorization") || name.equals("keep-alive")) continue;
                    if (name.equals("connection")) { conn.append(l).append("\r\n"); continue; }
                    if (name.equals("upgrade")) upgrade = true;
                    o.append(l).append("\r\n");
                }
                // one request per connection: the next one may be for another server
                o.append(upgrade ? conn : "Connection: close\r\n").append("\r\n");
                byte[] h = o.toString().getBytes(StandardCharsets.ISO_8859_1);
                t.write(h, 0, h.length);
                upBytes.addAndGet(h.length);
            }
            relay(c, in, out, t);
        } finally {
            t.close();
        }
    }

    private void relay(Socket c, InputStream in, OutputStream out, Tunnel t) throws IOException {
        c.setSoTimeout(0);
        Thread u = thread(() -> {
            byte[] b = new byte[16300];
            try {
                int n;
                while ((n = in.read(b)) > 0) {
                    t.write(b, 0, n);
                    upBytes.addAndGet(n);
                }
                t.shutdownOutput();
            } catch (IOException e) {
                t.close();
                close(c);
            }
        }, "ajk-share-up");
        byte[] d;
        while ((d = t.read()) != null) {
            out.write(d);
            out.flush();
            downBytes.addAndGet(d.length);
        }
        c.shutdownOutput();
        try { u.join(15000); } catch (InterruptedException ignored) { }
    }
}
