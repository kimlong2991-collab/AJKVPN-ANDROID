package com.ajkvpn.kh.core;
public class Dns2Echo {
  public static void main(String[] a) throws Exception {
    Profile p = Profile.parse(a[0]); int port = Integer.parseInt(a[1]); final int total = Integer.parseInt(a[2]);
    AjkClient c = new AjkClient(p);
    final Tunnel t = c.openTcp("127.0.0.1", port);
    final byte[] data = new byte[total]; new java.util.Random(5).nextBytes(data);
    long t0 = System.nanoTime();
    Thread w = new Thread(new Runnable() { public void run() { try { for (int i = 0; i < total; i += 8000) t.write(data, i, Math.min(8000, total - i)); } catch (Exception e) { e.printStackTrace(); } } });
    w.start();
    int n = 0; boolean ok = true;
    while (n < total) { byte[] d = t.read(); if (d == null) break; for (int i = 0; i < d.length; i++) if (d[i] != data[n + i]) ok = false; n += d.length; }
    double s = (System.nanoTime() - t0) / 1e9;
    System.out.printf("JAVA echo (upload+download %d bytes): ok=%b %.2f s%n", n, ok, s);
    System.exit(ok && n == total ? 0 : 1);
  }
}
