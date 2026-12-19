package com.ajkvpn.kh.core;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** DNS cache: hit, TTL countdown, 0x20 case, coalescing, off switch, stale-while-revalidate. Needs backend.py + ajk.server. */
public class DnsCacheTest {
  static int failures = 0;
  static void check(boolean ok, String what) { System.out.println((ok ? "  ok   " : "  FAIL ") + what); if (!ok) failures++; }
  static final int APP = 0x0a000002, DNS = 0x7f000001;
  static final Path LOG = Paths.get("/home/claude/jtest/env/dnsq.log");

  static byte[] query(int id, String name) {
    java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
    o.write(id >> 8); o.write(id); o.write(1); o.write(0); o.write(0); o.write(1); for (int i = 0; i < 6; i++) o.write(0);
    for (String l : name.split("\\.")) { o.write(l.length()); byte[] b = l.getBytes(); o.write(b, 0, b.length); }
    o.write(0); o.write(0); o.write(1); o.write(0); o.write(1);
    return o.toByteArray();
  }
  static void send(NetStack st, int port, byte[] q) {
    byte[] b = new byte[28 + q.length];
    Pkt.ipHeader(b, b.length, port, Pkt.UDP, APP, DNS); Pkt.p16(b, 20, port); Pkt.p16(b, 22, 53); Pkt.p16(b, 24, 8 + q.length);
    System.arraycopy(q, 0, b, 28, q.length);
    Pkt.p16(b, 26, 0); Pkt.p16(b, 26, Pkt.transportChecksum(b, Pkt.UDP, APP, DNS, 8 + q.length));
    st.input(b, b.length);
  }
  static int upstream(String name) throws IOException {
    if (!Files.exists(LOG)) return 0;
    int n = 0;
    for (String l : Files.readAllLines(LOG)) if (l.equals(name)) n++;
    return n;
  }
  /** first TTL in the answer section (assumes name pointer 0xc00c right after the question) */
  static long ttlOf(byte[] udpPayload) {
    int pos = 12; while (udpPayload[pos] != 0) pos += (udpPayload[pos] & 0xff) + 1; pos += 5;
    return ((long) (udpPayload[pos + 6] & 0xff) << 24) | ((udpPayload[pos + 7] & 0xff) << 16) | ((udpPayload[pos + 8] & 0xff) << 8) | (udpPayload[pos + 9] & 0xff);
  }
  static byte[] payload(byte[] r) { return Arrays.copyOfRange(r, 28, r.length); }
  static byte[] next(BlockingQueue<byte[]> got, int ms) throws Exception { return got.poll(ms, TimeUnit.MILLISECONDS); }

  public static void main(String[] a) throws Exception {
    Files.deleteIfExists(LOG);
    Profile p = Profile.parse("ajk://Test-Secret_123-abcDEF@127.0.0.1:18080?type=ws&security=none&path=%2Fajk");
    final AjkClient real = new AjkClient(p);
    Upstream mapped = new Upstream() {
      public Tunnel openTcp(String h, int port) throws IOException { return real.openTcp(h, port); }
      public UdpTunnel openUdp(String h, int port) throws IOException { return real.openUdp(h, port == 53 ? 15353 : port); }
    };
    final BlockingQueue<byte[]> got = new LinkedBlockingQueue<>();
    NetStack st = new NetStack((b, off, len) -> got.add(Arrays.copyOfRange(b, off, off + len)), mapped);

    // 1. miss then hit, different id / port, answer id follows the asker
    send(st, 40001, query(0x1111, "cache1.example.com"));
    byte[] r1 = next(got, 5000);
    check(r1 != null && Pkt.u16(r1, 28) == 0x1111, "first lookup answered (upstream)");
    send(st, 40002, query(0x2222, "cache1.example.com"));
    long t0 = System.nanoTime();
    byte[] r2 = next(got, 5000);
    long ms = (System.nanoTime() - t0) / 1000000;
    check(r2 != null && Pkt.u16(r2, 28) == 0x2222 && Pkt.u16(r2, 22) == 40002, "second lookup answered with its own id/port");
    check(upstream("cache1") == 1, "only ONE upstream query for two lookups (" + upstream("cache1") + ")");
    check(ms < 100, "cache hit is instant (" + ms + " ms)");
    check(r2 != null && (r2[30] & 0x80) != 0 && payload(r2)[7] == 1, "cached reply is a response with ANCOUNT=1");
    long ttl = ttlOf(payload(r2));
    check(ttl >= 1 && ttl <= 60, "ttl counted down (" + ttl + ")");

    // 2. 0x20 case preserved
    send(st, 40003, query(0x3333, "CaChE1.ExAmPlE.com"));
    byte[] r3 = next(got, 5000);
    check(r3 != null && new String(r3, 28 + 13, 6).equals("CaChE1"), "question case echoed (0x20)");
    check(upstream("cache1") == 1, "case-insensitive hit");

    // 3. coalescing 5 identical in-flight queries (backend sleeps 0.3 s for 'slow')
    for (int i = 0; i < 5; i++) send(st, 41000 + i, query(0x4000 + i, "slow.example.com"));
    Map<Integer, byte[]> by = new HashMap<>();
    long end = System.currentTimeMillis() + 5000;
    while (by.size() < 5 && System.currentTimeMillis() < end) { byte[] r = next(got, 200); if (r != null) by.put(Pkt.u16(r, 22), r); }
    boolean ok = by.size() == 5;
    for (int i = 0; i < 5 && ok; i++) ok &= by.get(41000 + i) != null && Pkt.u16(by.get(41000 + i), 28) == 0x4000 + i;
    check(ok, "5 concurrent identical queries -> 5 correct answers");
    check(upstream("slow") == 1, "...from ONE upstream query (" + upstream("slow") + ")");

    // 4. cache off
    st.setDnsCache(false);
    send(st, 42001, query(0x5001, "cache2.example.com")); check(next(got, 5000) != null, "cache off: answered");
    send(st, 42002, query(0x5002, "cache2.example.com")); check(next(got, 5000) != null, "cache off: answered again");
    check(upstream("cache2") == 2, "cache off -> every lookup goes upstream (" + upstream("cache2") + ")");
    st.setDnsCache(true);

    // 5. stale-while-revalidate: ttl 1 s is clamped to 20 s; after that the old answer is served at once and refreshed
    send(st, 43001, query(0x6001, "stale1.example.com")); check(next(got, 5000) != null, "stale1 first lookup");
    check(upstream("stale1") == 1, "stale1 cached");
    System.out.println("  ... waiting 22 s for the entry to expire");
    Thread.sleep(22000);
    send(st, 43002, query(0x6002, "stale1.example.com"));
    t0 = System.nanoTime();
    byte[] rs = next(got, 5000);
    ms = (System.nanoTime() - t0) / 1000000;
    check(rs != null && Pkt.u16(rs, 28) == 0x6002 && ms < 100, "expired entry answered instantly (" + ms + " ms)");
    check(rs != null && ttlOf(payload(rs)) <= 5, "stale answer carries a short ttl");
    Thread.sleep(800);
    check(upstream("stale1") == 2, "background refresh went upstream (" + upstream("stale1") + ")");
    send(st, 43003, query(0x6003, "stale1.example.com"));
    byte[] rf = next(got, 5000);
    check(rf != null && ttlOf(payload(rf)) > 5, "after refresh the entry is fresh again (ttl " + (rf == null ? -1 : ttlOf(payload(rf))) + ")");
    check(upstream("stale1") == 2, "no extra upstream query");

    st.stop();
    System.out.println(failures == 0 ? "DNS CACHE TESTS PASSED" : "FAILURES " + failures);
    System.exit(failures == 0 ? 0 : 1);
  }
}
