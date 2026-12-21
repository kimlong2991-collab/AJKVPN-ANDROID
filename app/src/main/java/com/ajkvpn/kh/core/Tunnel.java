package com.ajkvpn.kh.core;

import java.io.IOException;

/**
 * One proxied TCP connection through the AJK server.
 * The command is sent when the tunnel is opened; the server's status byte is verified lazily by the first
 * {@link #read()} so uplink data can be pipelined right behind the command (saves one round trip).
 */
public final class Tunnel {
    private final AjkChannel chan;
    /** SOCKS5 backend: a plain connected socket (the proxy handshake is already done), else null. */
    private final java.net.Socket sock;
    private boolean statusChecked = false;
    private volatile boolean closed = false;

    Tunnel(AjkChannel chan) { this.chan = chan; this.sock = null; }

    /** A tunnel over an already connected SOCKS5 socket. */
    Tunnel(java.net.Socket sock) { this.chan = null; this.sock = sock; this.statusChecked = true; }

    private V2Conn v2;
    static Tunnel v2(V2Conn c) { Tunnel t = new Tunnel((AjkChannel) null); t.v2 = c; t.statusChecked = true; return t; }

    /** A stream inside an AJK-MUX session (XTCP). */
    private Mux.MStream mux;
    private EzStream ez;
    static Tunnel ez(EzStream m) { Tunnel t = new Tunnel((AjkChannel) null); t.ez = m; return t; }
    static Tunnel mux(Mux.MStream m) { Tunnel t = new Tunnel((AjkChannel) null); t.mux = m; return t; }

    public void write(byte[] b, int off, int len) throws IOException {
        if (v2 != null) { v2.write(b, off, len); return; }
        if (mux != null) { mux.write(b, off, len); return; }
        if (ez != null) { ez.write(b, off, len); return; }
        if (sock != null) { sock.getOutputStream().write(b, off, len); sock.getOutputStream().flush(); return; }
        chan.send(b, off, len);
    }

    public void shutdownOutput() throws IOException {
        if (v2 != null) { v2.finish(); return; }
        if (mux != null) { mux.finish(); return; }
        if (ez != null) { ez.finish(); return; }
        if (sock != null) { sock.shutdownOutput(); return; }
        chan.sendEof();
    }

    /** Waits for (and validates) the server's connect status only. */
    public void awaitConnected() throws IOException {
        if (mux != null) { if (!statusChecked) { mux.awaitStatus(); statusChecked = true; } return; }
        if (ez != null) { if (!statusChecked) { ez.awaitStatus(); statusChecked = true; } return; }
        if (!statusChecked && chan != null) {
            byte[] st = chan.recv();
            if (st.length != 1 || st[0] != 0) throw new IOException("remote connect failed");
            statusChecked = true;
        }
    }

    /** Next downlink chunk, or null at EOF. The first call also validates the server's connect status. */
    public byte[] read() throws IOException {
        awaitConnected();
        if (v2 != null) return v2.read();
        if (mux != null) return mux.read();
        if (ez != null) return ez.read();
        if (sock != null) {
            byte[] buf = new byte[AjkChannel.MAX_PAYLOAD];
            int n = sock.getInputStream().read(buf);
            if (n <= 0) return null;
            return n == buf.length ? buf : java.util.Arrays.copyOf(buf, n);
        }
        byte[] d = chan.recv();
        return d.length == 0 ? null : d;
    }

    public void close() {
        if (closed) return;
        closed = true;
        if (v2 != null) { v2.close(); return; }
        if (mux != null) { mux.close(); return; }
        if (ez != null) { ez.close(); return; }
        if (sock != null) { try { sock.close(); } catch (IOException ignored) { } return; }
        chan.close();
    }
}
