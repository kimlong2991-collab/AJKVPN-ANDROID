package com.ajkvpn.kh.core;
public class Dns2Probe {
  public static void main(String[] a) throws Exception {
    String link = a[0]; int bulk = Integer.parseInt(a[1]); int total = Integer.parseInt(a[2]);
    Profile p = Profile.parse(link);
    AjkClient c = new AjkClient(p);
    long t0 = System.nanoTime();
    Tunnel t = c.openTcp("127.0.0.1", bulk);
    t.awaitConnected();
    long t1 = System.nanoTime();
    long n = 0; boolean ok = true; byte[] blk = new byte[16384]; for (int i = 0; i < blk.length; i++) blk[i] = (byte) ((i * 7) & 255);
    while (n < total) {
      byte[] d = t.read(); if (d == null) break;
      for (int i = 0; i < d.length; i++) if (d[i] != blk[(int) ((n + i) % 16384)]) { ok = false; break; }
      n += d.length;
    }
    double s = (System.nanoTime() - t1) / 1e9;
    System.out.printf("JAVA dns2: connect %.0f ms, received %d bytes ok=%b in %.2f s = %.2f MB/s (%.1f Mbit/s)%n", (t1 - t0) / 1e6, n, ok, s, n / 1e6 / s, n * 8 / 1e6 / s);
    System.exit(ok && n >= total ? 0 : 1);
  }
}
