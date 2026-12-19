package com.ajkvpn.kh.core;
import java.io.IOException;
import java.util.*;

/** Warm connection pool + BBR / CUBIC command trailer against the real Python server. */
public class PoolTest {
  static int failures = 0;
  static void check(boolean ok, String what) { System.out.println((ok ? "  ok   " : "  FAIL ") + what); if (!ok) failures++; }

  static boolean echo(AjkClient c, String msg) throws Exception {
    Tunnel t = c.openTcp("127.0.0.1", 18998);
    byte[] m = msg.getBytes();
    t.write(m, 0, m.length);
    byte[] got = new byte[0];
    long end = System.currentTimeMillis() + 5000;
    while (got.length < m.length && System.currentTimeMillis() < end) {
      byte[] d = t.read(); if (d == null) break;
      byte[] n = Arrays.copyOf(got, got.length + d.length); System.arraycopy(d, 0, n, got.length, d.length); got = n;
    }
    t.close();
    return Arrays.equals(got, m);
  }

  public static void main(String[] a) throws Exception {
    String mode = a.length > 0 ? a[0] : "ws";
    String sec = a.length > 1 ? a[1] : "none";
    String link = sec.equals("tls")
        ? "ajk://Test-Secret_123-abcDEF@127.0.0.1:18443?type=" + mode + "&security=tls&path=%2Fajk&insecure=1"
        : "ajk://Test-Secret_123-abcDEF@127.0.0.1:18080?type=" + mode + "&security=none&path=%2Fajk";
    AjkClient c = new AjkClient(Profile.parse(link));

    // every congestion setting must still carry traffic (older / newer servers ignore or apply it)
    for (int cc = 0; cc <= 2; cc++) {
      c.setCongestion(cc);
      check(echo(c, "hello cc=" + cc), "echo through tunnel with congestion id " + cc);
    }
    c.setCongestion(1);

    boolean ws = mode.equals("ws");
    c.enablePool(true);
    Thread.sleep(700);
    check(c.warmCount() == (ws ? 2 : 0), "pool filled in background (" + c.warmCount() + ")");
    long t0 = System.nanoTime();
    check(echo(c, "pooled-1"), "echo over a pooled connection");
    System.out.println("       pooled open+echo: " + (System.nanoTime() - t0) / 1000000 + " ms");
    Thread.sleep(700);
    check(c.warmCount() == (ws ? 2 : 0), "pool refilled after use (" + c.warmCount() + ")");
    boolean ok = true;
    for (int i = 0; i < 20; i++) ok &= echo(c, "burst-" + i);
    check(ok, "20 sequential flows over the pool");
    if (ws) {
      System.out.println("  ... idling 8 s so pooled sockets pass their lifetime");
      Thread.sleep(8000);
      check(echo(c, "after-idle"), "expired pool entries are skipped, flow still works");
    }
    c.shutdown();
    check(c.warmCount() == 0, "shutdown empties the pool");
    check(echo(c, "no-pool"), "still works without a pool");
    System.out.println(failures == 0 ? "POOL TESTS PASSED" : "FAILURES " + failures);
    System.exit(failures == 0 ? 0 : 1);
  }
}
