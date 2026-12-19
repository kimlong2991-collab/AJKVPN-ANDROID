package com.ajkvpn.kh.core;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

public class DnsTest {
  static int failures = 0;
  static void check(boolean ok, String what) { System.out.println((ok ? "  ok   " : "  FAIL ") + what); if (!ok) failures++; }
  static byte[] query(int id, String name) {
    java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
    o.write(id >> 8); o.write(id); o.write(1); o.write(0); o.write(0); o.write(1); for (int i = 0; i < 6; i++) o.write(0);
    for (String l : name.split("\\.")) { o.write(l.length()); byte[] b = l.getBytes(); o.write(b, 0, b.length); }
    o.write(0); o.write(0); o.write(1); o.write(0); o.write(1);
    return o.toByteArray();
  }
  public static void main(String[] a) throws Exception {
    Profile p = Profile.parse("ajk://Test-Secret_123-abcDEF@127.0.0.1:18080?type=ws&security=none&path=%2Fajk");
    final AjkClient real = new AjkClient(p);
    Upstream mapped = new Upstream() {   // test resolver listens on 15353 instead of 53
      public Tunnel openTcp(String h, int port) throws IOException { return real.openTcp(h, port); }
      public UdpTunnel openUdp(String h, int port) throws IOException { return real.openUdp(h, port == 53 ? 15353 : port); }
    };
    final BlockingQueue<byte[]> got = new LinkedBlockingQueue<>();
    NetStack st = new NetStack((b, off, len) -> got.add(Arrays.copyOfRange(b, off, off + len)), mapped);
    int APP = 0x0a000002, DNS = 0x7f000001;
    // fire 40 queries from 40 source ports, ids unique, names unique
    for (int i = 0; i < 40; i++) {
      byte[] q = query(1000 + i, "host" + i + ".example.com");
      byte[] b = new byte[28 + q.length];
      Pkt.ipHeader(b, b.length, i, Pkt.UDP, APP, DNS); Pkt.p16(b, 20, 50000 + i); Pkt.p16(b, 22, 53); Pkt.p16(b, 24, 8 + q.length);
      System.arraycopy(q, 0, b, 28, q.length);
      Pkt.p16(b, 26, 0); Pkt.p16(b, 26, Pkt.transportChecksum(b, Pkt.UDP, APP, DNS, 8 + q.length));
      st.input(b, b.length);
    }
    Map<Integer, byte[]> byPort = new HashMap<>();
    long t0 = System.currentTimeMillis();
    while (byPort.size() < 40 && System.currentTimeMillis() - t0 < 10000) {
      byte[] r = got.poll(200, TimeUnit.MILLISECONDS); if (r == null) continue;
      check(Pkt.fold(Pkt.sum(0, r, 0, 20)) == 0, "reply ip checksum");  if (failures > 0) break;
      int dport = Pkt.u16(r, 22);
      byte[] q = Arrays.copyOf(r, r.length); int ck = Pkt.u16(q, 26); q[26] = 0; q[27] = 0;
      int calc = Pkt.transportChecksum(q, Pkt.UDP, Pkt.i32(r, 12), Pkt.i32(r, 16), r.length - 20); if (calc == 0) calc = 0xffff;
      if (ck != calc) { failures++; System.out.println("  FAIL udp checksum"); }
      if (Pkt.u16(r, 20) != 53) { failures++; System.out.println("  FAIL source port"); }
      byPort.put(dport, r);
    }
    boolean ok = byPort.size() == 40;
    for (int i = 0; i < 40 && ok; i++) {
      byte[] r = byPort.get(50000 + i); if (r == null) { ok = false; break; }
      int id = Pkt.u16(r, 28);
      ok &= id == 1000 + i;
      String expect = "host" + i;
      ok &= new String(r, 28 + 13, expect.length()).equals(expect);
      ok &= (r[30] & 0x80) != 0;
    }
    check(ok, "40 concurrent DNS queries answered to the right source ports (" + byPort.size() + " replies)");
    // oversize -> truncated
    got.clear();
    byte[] q = query(7777, "big.example.com"); byte[] b = new byte[28 + q.length];
    Pkt.ipHeader(b, b.length, 1, Pkt.UDP, APP, DNS); Pkt.p16(b, 20, 51000); Pkt.p16(b, 22, 53); Pkt.p16(b, 24, 8 + q.length);
    System.arraycopy(q, 0, b, 28, q.length); st.input(b, b.length);
    byte[] r = got.poll(5, TimeUnit.SECONDS);
    check(r != null && (r[30] & 0x02) != 0 && r.length < 200, "oversize answer truncated with TC bit (" + (r == null ? -1 : r.length) + " bytes)");
    // non-DNS UDP dropped silently
    got.clear(); byte[] u = new byte[28 + 4]; Pkt.ipHeader(u, u.length, 1, Pkt.UDP, APP, DNS); Pkt.p16(u, 20, 51001); Pkt.p16(u, 22, 443); Pkt.p16(u, 24, 12);
    st.input(u, u.length); check(got.poll(500, TimeUnit.MILLISECONDS) == null, "UDP/443 (QUIC) dropped");
    // IPv6 dropped
    byte[] v6 = new byte[60]; v6[0] = 0x60; st.input(v6, 60); check(got.poll(300, TimeUnit.MILLISECONDS) == null, "IPv6 dropped");
    st.stop();
    System.out.println(failures == 0 ? "DNS TESTS PASSED" : "FAILURES " + failures);
    System.exit(failures == 0 ? 0 : 1);
  }
}
