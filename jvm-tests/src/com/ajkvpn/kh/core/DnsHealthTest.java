package com.ajkvpn.kh.core;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** DnsProxy self-healing: a silently dead tunnel is rebuilt, a slow resolver is hedged to the other one. No server needed. */
public class DnsHealthTest {
    static int ok = 0, bad = 0;
    static void check(String n, boolean c) { System.out.println((c ? "PASS " : "FAIL ") + n); if (c) ok++; else bad++; }

    /** Fake tunnel: either answers every query (echo with QR bit) or swallows everything. */
    static final class Fake extends UdpTunnel {
        final boolean answers; final LinkedBlockingQueue<byte[]> in = new LinkedBlockingQueue<byte[]>();
        final AtomicInteger sent = new AtomicInteger(); volatile boolean closed;
        Fake(boolean answers) { super((AjkChannel) null); this.answers = answers; }
        @Override public void send(byte[] d, int o, int l) throws IOException {
            if (closed) throw new IOException("closed");
            sent.incrementAndGet();
            if (!answers) return;
            byte[] r = Arrays.copyOfRange(d, o, o + l);
            r[2] |= (byte) 0x80;
            in.add(r);
        }
        @Override public byte[] recv() throws IOException {
            try { while (!closed) { byte[] r = in.poll(200, TimeUnit.MILLISECONDS); if (r != null) return r; } } catch (InterruptedException e) { }
            return null;
        }
        @Override public void close() { closed = true; }
    }

    static byte[] query(int id, String name) {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        b.write(id >> 8); b.write(id); b.write(1); b.write(0); b.write(0); b.write(1);
        for (int i = 0; i < 6; i++) b.write(0);
        for (String l : name.split("\\.")) { b.write(l.length()); for (char c : l.toCharArray()) b.write(c); }
        b.write(0); b.write(0); b.write(1); b.write(0); b.write(1);
        return b.toByteArray();
    }

    static byte[] udpPacket(int src, int sport, int dst, int dport, byte[] data) {
        int n = data.length; byte[] b = new byte[28 + n];
        Pkt.ipHeader(b, 28 + n, 1, Pkt.UDP, src, dst);
        Pkt.p16(b, 20, sport); Pkt.p16(b, 22, dport); Pkt.p16(b, 24, 8 + n); Pkt.p16(b, 26, 0);
        System.arraycopy(data, 0, b, 28, n);
        return b;
    }

    public static void main(String[] a) throws Exception {
        final int A = Pkt.i32(new byte[]{8, 8, 8, 8}, 0), B = Pkt.i32(new byte[]{1, 1, 1, 1}, 0), CL = Pkt.i32(new byte[]{10, 0, 0, 2}, 0);

        // ---- 1. dead tunnel is detected by the probe and rebuilt; the query is answered on the new one
        final List<Fake> made = Collections.synchronizedList(new ArrayList<Fake>());
        Upstream up1 = new Upstream() {
            public Tunnel openTcp(String h, int p) throws IOException { throw new IOException("n/a"); }
            public UdpTunnel openUdp(String h, int p) { Fake f = new Fake(made.size() >= 1); made.add(f); return f; }   // 1st dead, later ones alive
        };
        final LinkedBlockingQueue<byte[]> out1 = new LinkedBlockingQueue<byte[]>();
        NetStack s1 = new NetStack(new NetStack.Sink() { public void write(byte[] b, int o, int l) { out1.add(Arrays.copyOfRange(b, o, o + l)); } }, up1);
        s1.setDnsCache(false);
        s1.warmDns(Arrays.asList("8.8.8.8"));
        Thread.sleep(300);
        long t0 = System.currentTimeMillis();
        byte[] q = query(0x1234, "example.com");
        byte[] p = udpPacket(CL, 40000, A, 53, q); s1.input(p, p.length);
        byte[] r = out1.poll(10, TimeUnit.SECONDS);
        long dt = System.currentTimeMillis() - t0;
        check("1 dead tunnel: query still answered (" + dt + " ms)", r != null && (r[28] & 0xff) == 0x12 && (r[29] & 0xff) == 0x34);
        check("1 answered within 6 s", r != null && dt < 6000);
        check("1 a second tunnel was opened", made.size() >= 2);
        s1.stop();

        // ---- 2. DNS 1 never answers, DNS 2 does: the answer still arrives from DNS 1's address, quickly
        final Map<String, Fake> by = new ConcurrentHashMap<String, Fake>();
        Upstream up2 = new Upstream() {
            public Tunnel openTcp(String h, int p) throws IOException { throw new IOException("n/a"); }
            public UdpTunnel openUdp(String h, int p) { Fake f = new Fake(h.equals("1.1.1.1")); by.put(h, f); return f; }
        };
        final LinkedBlockingQueue<byte[]> out2 = new LinkedBlockingQueue<byte[]>();
        NetStack s2 = new NetStack(new NetStack.Sink() { public void write(byte[] b, int o, int l) { out2.add(Arrays.copyOfRange(b, o, o + l)); } }, up2);
        s2.setDnsCache(false);
        s2.warmDns(Arrays.asList("8.8.8.8", "1.1.1.1"));
        Thread.sleep(400);
        t0 = System.currentTimeMillis();
        q = query(0x4321, "slow.example"); p = udpPacket(CL, 40001, A, 53, q); s2.input(p, p.length);
        r = out2.poll(5, TimeUnit.SECONDS); dt = System.currentTimeMillis() - t0;
        check("2 hedged answer arrives (" + dt + " ms)", r != null && (r[28] & 0xff) == 0x43);
        check("2 answer appears to come from DNS 1 (8.8.8.8)", r != null && Pkt.i32(r, 12) == A);
        check("2 fast (< 2 s)", r != null && dt < 2000);
        Thread.sleep(1500);
        check("2 no duplicate answer", out2.isEmpty());
        s2.stop();

        // ---- 3. network change: tunnels rebuilt, flows reset, DNS works afterwards
        final AtomicInteger opens = new AtomicInteger();
        Upstream up3 = new Upstream() {
            public Tunnel openTcp(String h, int p) throws IOException { throw new IOException("n/a"); }
            public UdpTunnel openUdp(String h, int p) { opens.incrementAndGet(); return new Fake(true); }
        };
        final LinkedBlockingQueue<byte[]> out3 = new LinkedBlockingQueue<byte[]>();
        NetStack s3 = new NetStack(new NetStack.Sink() { public void write(byte[] b, int o, int l) { out3.add(Arrays.copyOfRange(b, o, o + l)); } }, up3);
        s3.setDnsCache(false);
        s3.warmDns(Arrays.asList("8.8.8.8")); Thread.sleep(300);
        int before = opens.get();
        s3.networkChanged(); Thread.sleep(400);
        check("3 networkChanged opened a fresh DNS tunnel", opens.get() > before);
        q = query(0x1111, "after.change"); p = udpPacket(CL, 40002, A, 53, q); s3.input(p, p.length);
        r = out3.poll(3, TimeUnit.SECONDS);
        check("3 DNS works after network change", r != null && (r[28] & 0xff) == 0x11);
        s3.stop();

        System.out.println(ok + " passed, " + bad + " failed");
        System.exit(bad == 0 ? 0 : 1);
    }
}
