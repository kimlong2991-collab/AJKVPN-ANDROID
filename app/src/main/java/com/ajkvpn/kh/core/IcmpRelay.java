package com.ajkvpn.kh.core;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;

/**
 * EZ Tunnel over ICMP without root: the program's UDP packets travel inside ordinary pings (rpanel: Icmp in src/ez.rs).
 * Android lets every app send echo requests on a "ping socket"; the kernel fills in the id and the checksum and hands back only
 * the answers to them. Payload = mark, the inbound's port (its channel), conversation (the program's local port), the packet.
 */
public final class IcmpRelay {
    /** An ICMP datagram socket: both directions start at the ICMP header, without the IP header. */
    public interface Pinger {
        void send(byte[] icmp, int len, InetAddress to) throws IOException;
        /** Length, or 0 when nothing came for a while. */
        int receive(byte[] buf) throws IOException;
        void close();
    }
    public interface Opener { Pinger open() throws IOException; }

    private static final int HEAD = 18;
    private final Pinger ping;
    private final InetAddress server;
    private final int chan;
    private final DatagramSocket udp;
    private volatile boolean closed;

    IcmpRelay(Pinger ping, InetAddress server, int chan) throws IOException {
        this.ping = ping;
        this.server = server;
        this.chan = chan;
        try { udp = new DatagramSocket(0, InetAddress.getByAddress(new byte[]{127, 0, 0, 1})); }
        catch (IOException e) { ping.close(); throw e; }
        try { udp.setReceiveBufferSize(1 << 20); } catch (IOException ignored) { }
        run("ez-icmp-up", new Runnable() { public void run() { up(); } });
        run("ez-icmp-down", new Runnable() { public void run() { down(); } });
    }

    private static void run(String name, Runnable r) { Thread t = new Thread(r, name); t.setDaemon(true); t.start(); }

    int port() { return udp.getLocalPort(); }

    void close() { closed = true; udp.close(); }

    private void up() {
        byte[] b = new byte[65536];
        DatagramPacket d = new DatagramPacket(b, HEAD, b.length - HEAD);
        int seq = 0;
        while (!closed) {
            try {
                d.setData(b, HEAD, b.length - HEAD);
                udp.receive(d);
                int from = d.getPort();
                seq = seq + 1 & 0xffff;
                b[0] = 8; b[1] = 0; b[2] = 0; b[3] = 0; b[4] = 0; b[5] = 0; b[6] = (byte) (seq >> 8); b[7] = (byte) seq;
                b[8] = 'E'; b[9] = 'Z'; b[10] = 'q'; b[11] = '1';
                b[12] = (byte) (chan >> 8); b[13] = (byte) chan;
                b[14] = 0; b[15] = 0; b[16] = (byte) (from >> 8); b[17] = (byte) from;
                ping.send(b, HEAD + d.getLength(), server);
            } catch (IOException e) {
                if (closed) return;
                try { Thread.sleep(20); } catch (InterruptedException x) { return; }   // no network for a moment
            }
        }
    }

    private void down() {
        byte[] b = new byte[65536];
        try {
            InetAddress me = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
            while (!closed) {
                int n;
                try { n = ping.receive(b); }
                catch (IOException e) {
                    if (closed) return;
                    try { Thread.sleep(20); } catch (InterruptedException x) { return; }
                    continue;
                }
                // "EZq1" coming back = the server's Linux answered the ping itself: not data
                if (n <= HEAD || b[0] != 0 || b[8] != 'E' || b[9] != 'Z' || b[10] != 'r' || b[11] != '1'
                        || ((b[12] & 255) << 8 | b[13] & 255) != chan) continue;
                try { udp.send(new DatagramPacket(b, HEAD, n - HEAD, me, (b[16] & 255) << 8 | b[17] & 255)); } catch (IOException ignored) { }
            }
        } catch (IOException ignored) {
        } finally {
            ping.close();
        }
    }
}
