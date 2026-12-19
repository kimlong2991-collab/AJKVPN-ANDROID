package com.ajkvpn.kh.core;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

public class E2E {
  static final String SECRET = "Test-Secret_123-abcDEF";
  static Profile prof(String type, String sec) {
    String link = "ajk://" + SECRET + "@127.0.0.1:" + (sec.equals("tls") ? 18443 : 18080)
      + "?type=" + type + "&security=" + sec + "&path=%2Fajk&host=example.com&sni=example.com&insecure=1#T-" + type + "-" + sec;
    return Profile.parse(link);
  }
  static byte[] httpGet(AjkClient c, String path) throws Exception {
    Tunnel t = c.openTcp("127.0.0.1", 18999);
    byte[] req = ("GET " + path + " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n").getBytes();
    t.write(req, 0, req.length);
    ByteArrayOutputStream bo = new ByteArrayOutputStream();
    byte[] d;
    while ((d = t.read()) != null) bo.write(d);
    t.close();
    byte[] all = bo.toByteArray();
    int i = new String(all, "ISO-8859-1").indexOf("\r\n\r\n");
    return Arrays.copyOfRange(all, i + 4, all.length);
  }
  public static void main(String[] a) throws Exception {
    int fail = 0;
    // --- profile parsing round trip
    Profile p0 = Profile.parse("ajk://SECRET@127.0.0.1:80?type=ws&security=none&path=%2Fajk&host=example.com#AJK-ws");
    Profile p1 = Profile.parse("ajk://SECRET@127.0.0.1:443?type=xhttp&security=tls&path=%2Fajk&host=example.com&sni=example.com#AJK-xhttp-tls");
    check(p0.type.equals("ws") && p0.port == 80 && p0.host.equals("example.com") && p0.name.equals("AJK-ws") && p0.path.equals("/ajk"), "parse p0");
    check(p1.type.equals("xhttp") && p1.isTls() && p1.sni.equals("example.com") && p1.port == 443, "parse p1");
    Profile rt = Profile.parse(p1.toLink());
    check(rt.toLink().equals(p1.toLink()), "link round trip: " + rt.toLink());
    Profile weird = Profile.parse("ajk://a%40b%2Fc%20d@[::1]:8443?type=ws&security=tls&path=%2Fx%2Fy#na%20me%20%E2%9C%93");
    check(weird.secret.equals("a@b/c d") && weird.address.equals("::1") && weird.name.equals("na me \u2713"), "weird parse: " + weird.secret + "|" + weird.address + "|" + weird.name);
    check(Profile.parse(weird.toLink()).secret.equals("a@b/c d"), "weird round trip");
    for (String bad : new String[]{"vless://x", "ajk://host:80", "ajk://@h:1", "ajk://s@h:99999", "ajk://s@h:80?type=zz"}) {
      try { Profile.parse(bad); check(false, "should reject " + bad); } catch (IllegalArgumentException e) { }
    }
    System.out.println("profile parsing OK");

    MessageDigest md = MessageDigest.getInstance("SHA-256");
    byte[] ref = null;
    for (String type : new String[]{"ws", "xhttp"}) for (String sec : new String[]{"none", "tls"}) {
      AjkClient c = new AjkClient(prof(type, sec));
      long t0 = System.currentTimeMillis();
      byte[] small = httpGet(c, "/");
      check(new String(small).equals("hello from backend\n"), type + "/" + sec + " small");
      long ms = c.probe("127.0.0.1", 18999, 5000);
      byte[] big = httpGet(c, "/big");
      byte[] h = md.digest(big);
      if (ref == null) ref = h;
      check(big.length == 6 * 1024 * 1024 && Arrays.equals(h, ref), type + "/" + sec + " big len=" + big.length);
      // echo with half close
      Tunnel t = c.openTcp("127.0.0.1", 18998);
      byte[] payload = new byte[300000]; new Random(7).nextBytes(payload);
      final Tunnel tt = t;
      Thread w = new Thread(() -> { try { tt.write(payload, 0, payload.length); tt.shutdownOutput(); } catch (Exception e) { e.printStackTrace(); } });
      w.start();
      ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] d;
      while ((d = t.read()) != null) bo.write(d);
      w.join(); t.close();
      check(Arrays.equals(bo.toByteArray(), payload), type + "/" + sec + " echo half-close");
      // concurrency
      ExecutorService ex = Executors.newFixedThreadPool(12); List<Future<Boolean>> fs = new ArrayList<>();
      for (int i = 0; i < 24; i++) fs.add(ex.submit(() -> new String(httpGet(c, "/")).equals("hello from backend\n")));
      boolean ok = true; for (Future<Boolean> f : fs) ok &= f.get(30, TimeUnit.SECONDS);
      ex.shutdown();
      check(ok, type + "/" + sec + " 24 concurrent");
      // refused destination reports failure
      try { Tunnel bad = c.openTcp("127.0.0.1", 9); bad.read(); check(false, "closed port should fail"); } catch (IOException e) { }
      System.out.println(type + "/" + sec + " OK  probe=" + ms + "ms  total=" + (System.currentTimeMillis() - t0) + "ms");
    }
    // wrong secret must be rejected
    Profile badp = prof("ws", "none"); badp.secret = "wrong-secret";
    try { new AjkClient(badp).probe("127.0.0.1", 18999, 4000); check(false, "wrong secret accepted"); } catch (IOException e) { System.out.println("wrong secret rejected: " + e.getMessage()); }
    // UDP tunnel
    AjkClient c = new AjkClient(prof("ws", "none"));
    UdpTunnel u = c.openUdp("127.0.0.1", 15353);
    byte[] q = {0x12, 0x34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 3, 'f', 'o', 'o', 0, 0, 1, 0, 1};
    u.send(q, 0, q.length);
    byte[] r = u.recv();
    check(r != null && r[0] == 0x12 && r[1] == 0x34 && (r[2] & 0x80) != 0, "udp reply");
    u.close();
    System.out.println("udp tunnel OK");
    System.out.println(failures == 0 ? "ALL E2E PASSED" : "FAILURES: " + failures);
    System.exit(failures == 0 ? 0 : 1);
  }
  static int failures = 0;
  static void check(boolean ok, String what) { if (!ok) { failures++; System.out.println("FAIL: " + what); } }
}
