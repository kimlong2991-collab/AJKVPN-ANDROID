package com.ajkvpn.kh.core;
import java.util.*;
public class RoutesTest {
  static boolean in(long ip, long net, int pre) { long mask = pre == 0 ? 0 : (0xffffffffL << (32 - pre)) & 0xffffffffL; return (ip & mask) == (net & mask); }
  static long parse(String s) { String[] p = s.split("\\."); return (Long.parseLong(p[0]) << 24) | (Long.parseLong(p[1]) << 16) | (Long.parseLong(p[2]) << 8) | Long.parseLong(p[3]); }
  public static void main(String[] a) {
    List<Routes.Cidr> r = Routes.ipv4Except(Routes.LAN);
    System.out.println(r.size() + " routes: " + r);
    String[] ex = Routes.LAN; int bad = 0; Random rnd = new Random(3);
    for (int i = 0; i < 3000000; i++) {
      long ip = (i < 1000 ? (long) i * 4294967L : (rnd.nextLong() & 0xffffffffL));
      boolean excluded = false; for (String e : ex) { String[] p = e.split("/"); if (in(ip, parse(p[0]), Integer.parseInt(p[1]))) excluded = true; }
      int hits = 0; for (Routes.Cidr c : r) if (in(ip, parse(c.address), c.prefix)) hits++;
      if (excluded ? hits != 0 : hits != 1) { bad++; if (bad < 5) System.out.println("BAD " + ip + " excluded=" + excluded + " hits=" + hits); }
    }
    // boundaries
    for (String e : ex) { String[] p = e.split("/"); long n = parse(p[0]); long size = 1L << (32 - Integer.parseInt(p[1]));
      for (long ip : new long[]{n - 1, n, n + size - 1, n + size}) { if (ip < 0 || ip > 0xffffffffL) continue;
        boolean exc = false; for (String e2 : ex) { String[] q = e2.split("/"); if (in(ip, parse(q[0]), Integer.parseInt(q[1]))) exc = true; }
        int hits = 0; for (Routes.Cidr c : r) if (in(ip, parse(c.address), c.prefix)) hits++;
        if (exc ? hits != 0 : hits != 1) { bad++; System.out.println("BAD boundary " + ip); } } }
    System.out.println(bad == 0 ? "ROUTES OK (3M random + boundaries)" : "BAD=" + bad);
    System.out.println("no exclusions -> " + Routes.ipv4Except(new String[0]));
  }
}
