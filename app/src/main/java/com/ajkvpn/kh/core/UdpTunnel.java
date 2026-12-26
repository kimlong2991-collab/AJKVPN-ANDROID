package com.ajkvpn.kh.core;

import java.io.IOException;

/** A UDP "association" through the AJK server: every frame is one datagram to / from a fixed destination. */
public class UdpTunnel {
    private final AjkChannel chan;
    private boolean statusChecked = false;
    private volatile boolean closed = false;

    // SOCKS5 backend (UDP ASSOCIATE): control TCP socket + datagram socket to the proxy's relay, fixed destination
    private final java.net.Socket control;
    private final java.net.DatagramSocket ds;
    private final byte[] header;

    UdpTunnel(AjkChannel chan) { this.chan = chan; this.control = null; this.ds = null; this.header = null; }

    /** Direct (not tunnelled) datagrams to the phone's own DNS resolvers: every query goes to all of them. */
    private java.util.List<java.net.InetAddress> direct;
    UdpTunnel(java.net.DatagramSocket ds, java.util.List<java.net.InetAddress> resolvers) {
        this.chan = null; this.control = null; this.ds = ds; this.header = null; this.direct = resolvers;
    }

    UdpTunnel(java.net.Socket control, java.net.DatagramSocket ds, String host, int port) throws IOException {
        this.chan = null; this.control = control; this.ds = ds;
        byte[] a = Socks5.address(host);
        byte[] h = new byte[3 + a.length + 2];                      // RSV(2)=0, FRAG=0, ATYP+ADDR, PORT
        System.arraycopy(a, 0, h, 3, a.length);
        h[h.length - 2] = (byte) (port >> 8);
        h[h.length - 1] = (byte) port;
        this.header = h;
    }

    private V2Conn v2;
    static UdpTunnel v2(V2Conn c) { UdpTunnel t = new UdpTunnel((AjkChannel) null); t.v2 = c; return t; }

    /** A UDP association inside an AJK-MUX session (XUDP): every DATA frame is one datagram. */
    private Mux.MStream mux;
    static UdpTunnel mux(Mux.MStream m) { UdpTunnel t = new UdpTunnel((AjkChannel) null); t.mux = m; return t; }

    /** A flow of a UDP server: its datagrams really travel as UDP. */
    private AjkUdp.Dgrams ul;
    static UdpTunnel udp(AjkUdp.Dgrams f) { UdpTunnel t = new UdpTunnel((AjkChannel) null); t.ul = f; return t; }

    public void send(byte[] d, int off, int len) throws IOException {
        if (len <= 0 || len > AjkChannel.MAX_PAYLOAD) return;
        if (ul != null) { ul.send(d, off, len); return; }
        if (v2 != null) { v2.write(d, off, len); return; }
        if (mux != null) { mux.write(d, off, len); return; }
        if (direct != null) {
            IOException last = null;
            int ok = 0;
            for (java.net.InetAddress a : direct) {
                try { ds.send(new java.net.DatagramPacket(d, off, len, a, 53)); ok++; } catch (IOException e) { last = e; }
            }
            if (ok == 0 && last != null) throw last;
            return;
        }
        if (ds != null) {
            byte[] pk = new byte[header.length + len];
            System.arraycopy(header, 0, pk, 0, header.length);
            System.arraycopy(d, off, pk, header.length, len);
            ds.send(new java.net.DatagramPacket(pk, pk.length));
            return;
        }
        chan.send(d, off, len);
    }

    /** Several datagrams, in as few writes as the transport allows (each one at most MAX_PAYLOAD bytes). */
    public void sendMany(java.util.List<byte[]> l) throws IOException {
        if (ul != null) ul.sendMany(l);
        else if (v2 != null) v2.writeMany(l);
        else if (chan != null) chan.sendMany(l);
        else for (byte[] d : l) send(d, 0, d.length);
    }

    /** Next datagram; null if the server closed the association. */
    public byte[] recv() throws IOException {
        if (ul != null) return ul.recv();
        if (v2 != null) return v2.read();
        if (mux != null) return mux.read();
        if (direct != null) {
            byte[] buf = new byte[65535];
            while (!closed) {
                java.net.DatagramPacket pk = new java.net.DatagramPacket(buf, buf.length);
                try { ds.receive(pk); } catch (java.net.SocketException e) { return null; }
                if (pk.getPort() == 53 && direct.contains(pk.getAddress())) return java.util.Arrays.copyOf(buf, pk.getLength());
            }
            return null;
        }
        if (ds != null) {
            byte[] buf = new byte[65535];
            while (!closed) {
                java.net.DatagramPacket pk = new java.net.DatagramPacket(buf, buf.length);
                try { ds.receive(pk); } catch (java.net.SocketException e) { return null; }     // closed
                int end = pk.getOffset() + pk.getLength();
                if (end < 4 || buf[2] != 0) continue;                                           // fragments are not supported
                int n = Socks5.addressLength(buf, 3, end);
                if (n < 0) continue;
                int from = 3 + n;
                return java.util.Arrays.copyOfRange(buf, from, end);
            }
            return null;
        }
        if (!statusChecked) {
            byte[] st = chan.recv();
            if (st.length != 1 || st[0] != 0) throw new IOException("remote udp failed");
            statusChecked = true;
        }
        byte[] d = chan.recv();
        return d.length == 0 ? null : d;
    }

    /** Game / call traffic: see {@link Stream#lowLatency}. Not for bulk users of UDP (WARP), which need the big buffers. */
    public void lowLatency() {
        if (v2 != null) v2.lowLatency();
        else if (chan != null) chan.lowLatency();
    }

    /** The connection to the server under it (see {@link Stream#socket}). */
    java.net.Socket socket() {
        return Transport.raw(v2 != null ? v2.socket(true) : chan != null ? chan.socket(true) : null);
    }

    public void close() {
        if (closed) return;
        closed = true;
        if (ul != null) { ul.close(); return; }
        if (v2 != null) { v2.close(); return; }
        if (mux != null) { mux.close(); return; }
        if (ds != null) {
            ds.close();
            if (control != null) try { control.close(); } catch (IOException ignored) { }
            return;
        }
        chan.close();
    }
}
