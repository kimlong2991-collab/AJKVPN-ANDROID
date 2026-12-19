package com.ajkvpn.kh.core;
import java.util.*;

/** Android FTCP client against the Python server. usage: FtcpTest <udp port> <tag> <echo tcp port> */
public class FtcpTest {
  static int failures = 0;
  static void check(boolean ok, String what) { System.out.println((ok ? "  ok   " : "  FAIL ") + what); if (!ok) failures++; }
  public static void main(String[] a) throws Exception {
    int port = Integer.parseInt(a[0]); String tag = a[1]; int echo = Integer.parseInt(a[2]);
    Profile p = Profile.parse("ajk://test-secret-123456@127.0.0.1:" + port + "?type=ftcp&security=none&path=%2Fajk&host=" + tag + "#FTCP");
    check(p.isFtcp() && p.isDnsLike() && p.port == port, "parse ftcp link");
    check(Profile.parse(p.toLink()).toLink().equals(p.toLink()) && !p.toLink().contains("dns_type"), "ftcp link round trip");
    check(Profile.parse("ajk://s@h?type=ftcp&host=abc").port == 443, "ftcp default port 443");
    try { Profile.parse("ajk://s@h:443?type=ftcp&host=ab").validate(); check(false, "short tag must be rejected"); } catch (IllegalArgumentException e) { check(true, "short tag rejected"); }
    AjkClient c = new AjkClient(p);
    Tunnel t = c.openTcp("127.0.0.1", echo);
    byte[] payload = new byte[1 << 20]; new Random(7).nextBytes(payload);
    long t0 = System.currentTimeMillis();
    final Tunnel tt = t;
    Thread w = new Thread(() -> { try { for (int i = 0; i < payload.length; i += 16384) tt.write(payload, i, Math.min(16384, payload.length - i)); } catch (Exception e) { e.printStackTrace(); } });
    w.start();
    byte[] got = new byte[payload.length]; int n = 0; byte[] d;
    while (n < got.length && (d = t.read()) != null) { System.arraycopy(d, 0, got, n, d.length); n += d.length; }
    check(n == payload.length && Arrays.equals(got, payload), "1 MiB echoed over FTCP (" + n + " bytes, " + (System.currentTimeMillis() - t0) + " ms)");
    t.close();
    System.out.println(failures == 0 ? "ALL FTCP TESTS PASSED" : "FAILURES: " + failures);
    System.exit(failures == 0 ? 0 : 1);
  }
}
