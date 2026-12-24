package com.ajkvpn.kh.core;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

/** Game UDP (UdpFlow): never waits, nothing old after a stall, order kept, retries an open that failed. No server needed. */
public class UdpFlowTest {
    static int ok = 0, bad = 0;
    static void check(String n, boolean c) { System.out.println((c ? "PASS " : "FAIL ") + n); if (c) ok++; else bad++; }

    /** Every datagram starts with its number; send() blocks while the gate is closed. */
    static final class Fake extends UdpTunnel {
        final List<Integer> got = Collections.synchronizedList(new ArrayList<Integer>());
        volatile CountDownLatch gate = new CountDownLatch(0);
        final CountDownLatch end = new CountDownLatch(1);
        volatile int writes;
        Fake() { super((AjkChannel) null); }
        @Override public void send(byte[] d, int o, int l) throws IOException { sendMany(Collections.singletonList(d)); }
        @Override public void sendMany(List<byte[]> l) throws IOException {
            try { gate.await(); } catch (InterruptedException e) { throw new IOException(e); }
            writes++;
            for (byte[] d : l) got.add(((d[0] & 255) << 8) | (d[1] & 255));
        }
        @Override public byte[] recv() { try { end.await(); } catch (InterruptedException ignored) { } return null; }
        @Override public void close() { end.countDown(); gate.countDown(); }
    }

    static byte[] pk(int n) { byte[] d = new byte[100]; d[0] = (byte) (n >> 8); d[1] = (byte) n; return d; }

    static boolean until(long ms, Callable<Boolean> c) throws Exception {
        for (long e = System.currentTimeMillis() + ms; System.currentTimeMillis() < e; Thread.sleep(5)) if (c.call()) return true;
        return c.call();
    }

    public static void main(String[] a) throws Exception {
        final Fake f = new Fake();
        final int[] opens = {0};
        final CountDownLatch slowOpen = new CountDownLatch(1);
        Upstream up = new Upstream() {
            public Tunnel openTcp(String h, int p) throws IOException { throw new IOException("n/a"); }
            public UdpTunnel openUdp(String h, int p) throws IOException {
                if (opens[0]++ == 0) throw new IOException("first try fails");
                try { slowOpen.await(); } catch (InterruptedException e) { throw new IOException(e); }
                return f;
            }
        };
        final int[] closed = {0};
        ExecutorService pool = Executors.newCachedThreadPool();
        UdpFlow u = new UdpFlow(up, pool, "1.2.3.4", 5000, new UdpFlow.Owner() {
            public void received(UdpFlow x, byte[] d) { }
            public void sent(int n) { }
            public void closed(UdpFlow x) { closed[0]++; }
        });
        u.start();
        long t = System.nanoTime();
        for (int i = 0; i < 20; i++) u.offer(pk(i));
        check("offer does not wait for the tunnel", System.nanoTime() - t < 50_000_000L);
        Thread.sleep(700);                                         // longer than STALE_MS: login packets must survive a slow open
        slowOpen.countDown();
        check("a failed open is tried again, first packets all arrive", until(2000, () -> f.got.size() == 20) && opens[0] == 2);
        check("they left together", f.writes <= 2);

        f.got.clear();
        f.gate = new CountDownLatch(1);                            // the link stalls for a second
        for (int i = 100; i < 160; i++) { u.offer(pk(i)); Thread.sleep(16); }
        f.gate.countDown();
        until(1000, () -> f.got.contains(159));
        check("newest packet delivered", f.got.contains(159));
        check("old ones dropped (" + f.got.size() + " of 60 sent)", f.got.size() < 40 && u.dropped > 20);
        List<Integer> s = new ArrayList<Integer>(f.got);
        Collections.sort(s);
        check("order kept", s.equals(f.got));

        u.close();
        u.close();
        check("closed once", closed[0] == 1);
        pool.shutdown();
        check("no thread left", pool.awaitTermination(2, TimeUnit.SECONDS));
        System.out.println(ok + " passed, " + bad + " failed");
        System.exit(bad == 0 ? 0 : 1);
    }
}
