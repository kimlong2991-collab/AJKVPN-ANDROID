package com.ajkvpn.kh.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;

/**
 * Loopback server the Rust core calls for what stays in Java:
 * <ul>
 * <li>{@code DIAL <wsKey|->}: the server connection of the profile made by {@link Transport#dial} (TLS, HTTP proxy,
 *     payload). A plain socket is handed over by file descriptor ({@code FD <fd> <head|-> <key|->}, no copying);
 *     a TLS socket is piped ({@code PIPE <head|-> <key|->}).</li>
 * <li>{@code TCP <host> <port>}: a flow opened by the Java client (V2RAY, gRPC, HTTPUpgrade, SOCKS5, DNS, DNS2, VDNS),
 *     answered {@code OK} and then piped with half-close.</li>
 * <li>{@code UDP <host> <port>}: an association, {@code OK}, then datagrams framed as length(2, BE) + data.</li>
 * </ul>
 * Every request starts with a random token, so other apps on the phone cannot use the bridge.
 */
public final class CoreBridge {
    private final Profile profile;
    private final Upstream client;
    private final ServerSocket ss;
    private final String token;
    private volatile boolean closed = false;

    public CoreBridge(Profile profile, Upstream client) throws IOException {
        this.profile = profile;
        this.client = client;
        ss = new ServerSocket();
        ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 64);
        byte[] r = new byte[16];
        new SecureRandom().nextBytes(r);
        StringBuilder sb = new StringBuilder();
        for (byte b : r) sb.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        token = sb.toString();
        Thread t = new Thread(this::acceptLoop, "ajk-bridge");
        t.setDaemon(true);
        t.start();
    }

    public int port() { return ss.getLocalPort(); }

    public String token() { return token; }

    public void close() {
        closed = true;
        try { ss.close(); } catch (IOException ignored) { }
    }

    private void acceptLoop() {
        while (!closed) {
            final Socket c;
            try {
                c = ss.accept();
            } catch (IOException e) {
                if (closed) return;
                continue;
            }
            Thread t = new Thread(() -> serve(c), "ajk-bridge-c");
            t.setDaemon(true);
            t.start();
        }
    }

    // ------------------------------------------------------------------------------------------------- one request

    private void serve(Socket c) {
        try {
            c.setTcpNoDelay(true);
            c.setSoTimeout(10000);
            String line = readLine(c.getInputStream());
            c.setSoTimeout(0);
            if (line == null) { c.close(); return; }
            String[] w = line.split(" ");
            if (w.length < 2 || !same(w[0], token)) { c.close(); return; }
            switch (w[1]) {
                case "DIAL": dial(c, w.length > 2 && !w[2].equals("-") ? w[2] : null); break;
                case "TCP": if (w.length == 4) tcp(c, w[2], Integer.parseInt(w[3])); else c.close(); break;
                case "UDP": if (w.length == 4) udp(c, w[2], Integer.parseInt(w[3])); else c.close(); break;
                default: answer(c, "ERR unknown command"); c.close();
            }
        } catch (Exception e) {
            try { answer(c, "ERR " + clean(e)); } catch (IOException ignored) { }
            closeQuiet(c);
        }
    }

    private void dial(Socket c, String wsKey) throws IOException {
        Transport.Link l = Transport.dial(profile, wsKey);
        String head = l.head == null ? "-" : B64.encode(l.head.getBytes("ISO-8859-1"));
        String key = l.key == null || l.key.isEmpty() ? "-" : l.key;
        if (!(l.sock instanceof javax.net.ssl.SSLSocket)) {
            int fd = detachFd(l.sock);
            if (fd >= 0) {                              // the same process: Rust now owns this connection
                answer(c, "FD " + fd + " " + head + " " + key);
                closeQuiet(c);
                return;
            }
        }
        answer(c, "PIPE " + head + " " + key);
        final Socket s = l.sock;
        pipe(c, s.getInputStream(), s.getOutputStream(), () -> closeQuiet(s), () -> { try { s.shutdownOutput(); } catch (Exception e) { closeQuiet(s); } });
    }

    private void tcp(Socket c, String host, int port) throws IOException {
        final Tunnel t = client.openTcp(host, port);
        answer(c, "OK");                                // pipelined: a failed connect shows up as a reset
        final InputStream ci = c.getInputStream();
        final OutputStream co = c.getOutputStream();
        Thread up = new Thread(() -> {
            byte[] buf = new byte[16384];
            try {
                while (true) {
                    int n = ci.read(buf);
                    if (n < 0) { t.shutdownOutput(); return; }
                    if (n > 0) t.write(buf, 0, n);
                }
            } catch (Exception e) {
                t.close();
                reset(c);
            }
        }, "ajk-bridge-up");
        up.setDaemon(true);
        up.start();
        try {
            while (true) {
                byte[] d = t.read();
                if (d == null) break;
                co.write(d);
            }
            c.shutdownOutput();
            up.join(120000);
        } catch (Exception e) {
            reset(c);
        } finally {
            t.close();
            closeQuiet(c);
        }
    }

    private void udp(Socket c, String host, int port) throws IOException {
        final UdpTunnel u = client.openUdp(host, port);
        answer(c, "OK");
        final java.io.DataInputStream ci = new java.io.DataInputStream(new java.io.BufferedInputStream(c.getInputStream()));
        final OutputStream co = c.getOutputStream();
        Thread up = new Thread(() -> {
            byte[] buf = new byte[65535];
            try {
                while (true) {
                    int n = ci.readUnsignedShort();
                    ci.readFully(buf, 0, n);
                    u.send(buf, 0, n);
                }
            } catch (Exception e) {
                u.close();
                closeQuiet(c);
            }
        }, "ajk-bridge-udp");
        up.setDaemon(true);
        up.start();
        try {
            while (true) {
                byte[] d = u.recv();
                if (d == null) break;
                if (d.length > 65535) continue;
                byte[] f = new byte[d.length + 2];
                f[0] = (byte) (d.length >> 8);
                f[1] = (byte) d.length;
                System.arraycopy(d, 0, f, 2, d.length);
                co.write(f);
            }
        } catch (Exception ignored) {
        } finally {
            u.close();
            closeQuiet(c);
        }
    }

    // ------------------------------------------------------------------------------------------------- helpers

    private interface Act { void run(); }

    /** Byte pump between the bridge connection and a server socket, both directions, with half-close. */
    private static void pipe(final Socket c, final InputStream si, final OutputStream so, final Act closeS, final Act shutS) {
        Thread up = new Thread(() -> {
            byte[] buf = new byte[32768];
            try {
                InputStream ci = c.getInputStream();
                while (true) {
                    int n = ci.read(buf);
                    if (n < 0) { shutS.run(); return; }
                    so.write(buf, 0, n);
                    so.flush();
                }
            } catch (Exception e) {
                closeS.run();
                closeQuiet(c);
            }
        }, "ajk-bridge-pipe");
        up.setDaemon(true);
        up.start();
        byte[] buf = new byte[32768];
        try {
            OutputStream co = c.getOutputStream();
            while (true) {
                int n = si.read(buf);
                if (n < 0) break;
                co.write(buf, 0, n);
            }
            c.shutdownOutput();
            up.join(120000);
        } catch (Exception ignored) {
        } finally {
            closeS.run();
            closeQuiet(c);
        }
    }

    /** Hands the socket's connection over as a new descriptor (android.os.ParcelFileDescriptor); -1 off Android. */
    private static int detachFd(Socket s) {
        try {
            Class<?> pfd = Class.forName("android.os.ParcelFileDescriptor");
            Object d = pfd.getMethod("fromSocket", Socket.class).invoke(null, s);   // dup(): the Java socket may go
            return (Integer) pfd.getMethod("detachFd").invoke(d);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        while (true) {
            int b = in.read();                          // byte by byte: nothing after the line may be consumed
            if (b < 0) return null;
            if (b == '\n') return sb.toString();
            if (sb.length() > 600) return null;
            sb.append((char) b);
        }
    }

    private static void answer(Socket c, String s) throws IOException {
        OutputStream o = c.getOutputStream();
        o.write((s + "\n").getBytes("UTF-8"));
        o.flush();
    }

    private static boolean same(String a, String b) {
        if (a.length() != b.length()) return false;
        int d = 0;
        for (int i = 0; i < a.length(); i++) d |= a.charAt(i) ^ b.charAt(i);
        return d == 0;
    }

    private static String clean(Exception e) {
        String m = e.getMessage();
        if (m == null || m.isEmpty()) m = e.getClass().getSimpleName();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < m.length() && sb.length() < 300; i++) {
            char ch = m.charAt(i);
            sb.append(ch >= 32 && ch < 127 ? ch : ' ');
        }
        return sb.toString();
    }

    private static void reset(Socket c) {
        try { c.setSoLinger(true, 0); } catch (Exception ignored) { }
        closeQuiet(c);
    }

    private static void closeQuiet(Socket s) {
        try { s.close(); } catch (Exception ignored) { }
    }
}
