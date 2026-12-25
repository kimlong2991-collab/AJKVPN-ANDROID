package com.ajkvpn.kh.core;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** {@link UdpPorts}: a network that lets each port send only so much, and VDNS servers that do not answer. */
public class UdpPortsTest {
    static int bad;
    static void ok(boolean c, String what) {
        System.out.println((c ? "  ok   " : "  FAIL ") + what);
        if (!c) bad++;
    }

    static Profile vdns(int port) {
        Profile p = new Profile();
        p.type = Profile.TYPE_VAYDNS;
        p.address = "127.0.0.1";
        p.port = port;
        p.host = "v.example.com";
        p.pubkey = "0900000000000000000000000000000000000000000000000000000000000000";
        p.secret = "x";
        p.name = "t";
        return p;
    }

    public static void main(String[] a) throws Exception {
        final DatagramSocket srv = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        final Map<Integer, AtomicInteger> seen = new ConcurrentHashMap<>();
        final int[] limit = {Integer.MAX_VALUE};
        Thread t = new Thread(() -> {
            try {
                DatagramPacket p = new DatagramPacket(new byte[2000], 2000);
                while (true) {
                    p.setLength(2000);
                    srv.receive(p);
                    int n = seen.computeIfAbsent(p.getPort(), k -> new AtomicInteger()).incrementAndGet();
                    if (n <= limit[0]) srv.send(p);
                }
            } catch (Exception e) { }
        });
        t.setDaemon(true);
        t.start();
        AtomicInteger got = new AtomicInteger();
        UdpPorts u = new UdpPorts(new InetSocketAddress("127.0.0.1", srv.getLocalPort()), "test", (d, n) -> got.incrementAndGet());
        for (int i = 0; i < 100; i++) { u.send(new byte[100], 100); Thread.sleep(1); }
        Thread.sleep(100);
        ok(got.get() == 100, "every answer comes back: " + got.get());
        ok(seen.size() == 4, "from 4 ports in turn: " + seen.size());
        Set<Integer> first = new java.util.HashSet<>(seen.keySet());
        limit[0] = 500;                                          // now the network blocks each port after 500 packets
        got.set(0);
        int late = 0;
        for (int i = 0; i < 9000; i++) {
            if (i == 6000) late = got.get();
            u.send(new byte[100], 100);
            Thread.sleep(1);
        }
        Thread.sleep(100);
        ok(seen.size() > 8, "blocked ports are left: " + seen.size() + " used");
        ok(got.get() - late > 1000, "answers keep coming: " + (got.get() - late) + " of the last 3000");
        int before = seen.size();
        u.renew();
        u.send(new byte[10], 10);
        Thread.sleep(50);
        ok(seen.size() == before + 1, "another network: a new port at once");
        u.close();
        try { u.send(new byte[1], 1); ok(false, "closed"); } catch (java.io.IOException e) { ok(true, "closed"); }

        // VDNS: a server that never answers must not hold up the others, and a network change ends the waiting
        final DatagramSocket mute = new DatagramSocket(0, InetAddress.getByName("127.0.0.1")), mute2 = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        final long[] end = new long[2];
        long t0 = System.nanoTime();
        Thread w = new Thread(() -> { try { VayDns.open(vdns(mute.getLocalPort())); } catch (Exception e) { end[0] = System.nanoTime(); } });
        w.start();
        Thread.sleep(300);
        AtomicInteger asked = new AtomicInteger();
        Thread w2 = new Thread(() -> { try { VayDns.open(vdns(mute2.getLocalPort())); } catch (Exception e) { end[1] = System.nanoTime(); } });
        w2.start();
        mute2.setSoTimeout(2000);
        try { mute2.receive(new DatagramPacket(new byte[2000], 2000)); asked.set(1); } catch (Exception e) { }
        ok(asked.get() == 1, "the second VDNS server is asked while the first one is still silent");
        long r0 = System.nanoTime();
        VayDns.reset();
        ok((System.nanoTime() - r0) / 1e6 < 200, "reset does not wait");
        System.out.println(bad == 0 ? "UDP PORT TESTS PASSED" : bad + " FAILED");
        System.exit(bad == 0 ? 0 : 1);
    }
}
