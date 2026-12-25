package com.ajkvpn.kh.core;

import java.io.File;
import java.net.*;
import java.nio.file.*;
import java.util.*;

/**
 * EZ Tunnel servers through the app's own classes and the real eztunnel program.
 * EzTest PROGRAM LINKS ECHOPORT [PINGPORT]: LINKS = a file with one ajk:// link per line (server side: rpanel, or its ez.rs configurations);
 * ECHOPORT = TCP + UDP echo on the server's 127.0.0.1; PINGPORT = a helper that sends / receives raw pings for the ICMP link.
 */
public class EzTest {
    static int bad;
    static void check(boolean ok, String what) { System.out.println((ok ? "ok    " : "FAIL  ") + what); if (!ok) bad++; }
    static long ms(long t0) { return (System.nanoTime() - t0) / 1000000; }

    static boolean echo(AjkClient c, int port, int size) throws Exception {
        Tunnel t = c.openTcp("127.0.0.1", port);
        try {
            byte[] d = new byte[size]; new Random(1).nextBytes(d);
            Thread w = new Thread(() -> { try { for (int i = 0; i < d.length; i += 16000) t.write(d, i, Math.min(16000, d.length - i)); } catch (Exception e) { } });
            w.start();
            byte[] got = new byte[size]; int n = 0;
            while (n < size) { byte[] x = t.read(); if (x == null) break; System.arraycopy(x, 0, got, n, Math.min(x.length, size - n)); n += x.length; }
            return n == size && Arrays.equals(d, got);
        } finally { t.close(); }
    }
    static int game(AjkClient c, int port, int count) throws Exception {
        UdpTunnel u = c.openUdp("127.0.0.1", port);
        int[] n = {0};
        Thread r = new Thread(() -> { try { while (n[0] < count) { byte[] x = u.recv(); if (x == null) break; n[0]++; } } catch (Exception e) { } });
        r.start();
        for (int i = 0; i < count; i++) { byte[] b = new byte[60]; b[0] = (byte) i; u.send(b, 0, b.length); Thread.sleep(8); }
        r.join(2000); u.close();
        return n[0];
    }
    static int programs() throws Exception {
        int n = 0;
        for (Iterator<ProcessHandle> it = ProcessHandle.current().children().iterator(); it.hasNext(); ) if (it.next().isAlive()) n++;
        return n;
    }

    public static void main(String[] a) throws Exception {
        File work = Files.createTempDirectory("ez").toFile();
        int echo = Integer.parseInt(a[2]);
        IcmpRelay.Opener pings = a.length < 4 ? null : () -> {
            DatagramSocket s = new DatagramSocket(); s.setSoTimeout(500); s.setReceiveBufferSize(4 << 20);
            InetSocketAddress helper = new InetSocketAddress("127.0.0.1", Integer.parseInt(a[3]));
            return new IcmpRelay.Pinger() {
                public void send(byte[] b, int len, InetAddress to) throws java.io.IOException { s.send(new DatagramPacket(b, len, helper)); }
                public int receive(byte[] b) throws java.io.IOException {
                    DatagramPacket p = new DatagramPacket(b, b.length);
                    try { s.receive(p); } catch (SocketTimeoutException e) { return 0; }
                    return p.getLength();
                }
                public void close() { s.close(); }
            };
        };
        EzTunnel.init(new File(a[0]), work, pings);
        List<String> links = Files.readAllLines(Paths.get(a[1]));
        Set<String> seen = new TreeSet<>();
        for (String l : links) {
            Profile p = Profile.parse(l);
            seen.add(p.net);
            check(p.isEz() && Profile.parse(p.toLink()).toLink().equals(p.toLink()) && Profile.parse(p.copy().toShareLink()).toLink().equals(p.toLink()), p.net + ": link is kept as it is");
            AjkClient c = new AjkClient(p);
            c.enablePool(true);
            try {
                long t0 = System.nanoTime(); boolean ok = echo(c, echo, 20); long first = ms(t0);
                t0 = System.nanoTime(); boolean ok2 = echo(c, echo, 20); long next = ms(t0);
                t0 = System.nanoTime(); boolean big = echo(c, echo, 4 << 20); long sp = Math.max(1, ms(t0));
                int g = game(c, echo, 60);
                long lat = c.latency(6000);
                c.resetConnections();                                 // another network
                t0 = System.nanoTime(); boolean back = echo(c, echo, 20); long again = ms(t0);
                check(ok && ok2 && big && g >= 58 && back, p.net + ": first " + first + " ms, next " + next + " ms, " + (4 * 8 * 1000 / sp) + " Mbit/s both ways, game " + g + "/60, ping "
                        + lat + " ms, after a network change " + again + " ms");
            } catch (Exception e) { check(false, p.net + ": " + e); }
            c.shutdown();
        }
        check(seen.size() == EzTunnel.NETS.length, "transports tested: " + seen);

        Profile p = Profile.parse(links.get(1));
        Profile w = p.copy(); w.secret = "99999999-2222-3333-4444-555555555555";
        try { new AjkClient(w).probe("1.1.1.1", 443, 4000); check(false, "another user"); } catch (java.io.IOException e) { check(e.getMessage().contains("no internet"), "another user: " + e.getMessage()); }
        w = p.copy(); w.port = 1;
        try { long t0 = System.nanoTime(); try { SmartPick.INSTANCE.measure(w); check(false, "dead server"); } catch (java.io.IOException e) { check(ms(t0) < 9000, "dead server is found in " + ms(t0) + " ms: " + e.getMessage()); } } catch (Exception e) { check(false, "" + e); }
        try { new AjkClient(w).probe("1.1.1.1", 443, 3000); check(false, "dead server"); } catch (java.io.IOException e) { check(true, "its message: " + e.getMessage()); }
        w = p.copy(); w.ezKey = "zzzzz-zzzzz-zzzzz-zzzzz-zzzzz";
        try { new AjkClient(w).openTcp("127.0.0.1", echo); check(false, "bad key"); } catch (java.io.IOException e) { check(e.getMessage().contains("typo"), "key with a typo: " + e.getMessage()); }

        // the program dies in the middle: the next connection starts it again
        AjkClient c = new AjkClient(p); c.enablePool(true); echo(c, echo, 20);
        ProcessHandle.current().children().forEach(ProcessHandle::destroyForcibly); Thread.sleep(200);
        boolean ok = false; try { ok = echo(c, echo, 20); } catch (Exception e) { System.out.println("      " + e); }
        check(ok, "program killed: works again");
        // two tests of the server in use share its tunnel
        SmartPick.INSTANCE.measure(p); SmartPick.INSTANCE.measure(p);
        Thread.sleep(500); int now = programs();
        c.shutdown(); Thread.sleep(20000);
        check(programs() == 0, "programs: " + now + " in use, " + programs() + " some time after the VPN ended");
        check(work.list().length == 0, "no configuration left behind: " + Arrays.toString(work.list()));
        System.out.println(bad == 0 ? "all ok" : bad + " FAILED");
        System.exit(bad == 0 ? 0 : 1);
    }
}
