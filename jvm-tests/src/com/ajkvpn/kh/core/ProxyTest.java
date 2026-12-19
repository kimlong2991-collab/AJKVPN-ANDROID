package com.ajkvpn.kh.core;
import java.io.*;
import java.util.*;

/** WebSocket + proxy and XHTTP + proxy: CONNECT tunnel, payload injection (merged handshake / front requests), TLS over payload. */
public class ProxyTest {
  static final String SECRET = "Test-Secret_123-abcDEF";
  static int fails = 0;
  static void check(boolean ok, String what) { if (!ok) { fails++; System.out.println("FAIL: " + what); } }

  static final String FULL = Injector.EXAMPLE;
  static final String FRONT = "GET /cdn-cgi/trace HTTP/1.1[crlf]Host: www.cdn.com[crlf][crlf]";

  static Profile prof(String type, String sec, String proxy, String payload) {
    String link = "ajk://" + SECRET + "@127.0.0.1:" + (sec.equals("tls") ? 18443 : 18080)
      + "?type=" + type + "&security=" + sec + "&path=%2Fajk&host=example.com&sni=example.com&insecure=1#P";
    Profile p = Profile.parse(link);
    p.proxy = proxy; p.payload = payload;
    p.validate();
    return Profile.parse(p.toLink());          // through the link, like the app stores it
  }
  static byte[] httpGet(AjkClient c, String path) throws Exception {
    Tunnel t = c.openTcp("127.0.0.1", 18999);
    byte[] req = ("GET " + path + " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n").getBytes();
    t.write(req, 0, req.length);
    ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] d;
    while ((d = t.read()) != null) bo.write(d);
    t.close();
    byte[] all = bo.toByteArray();
    int i = new String(all, "ISO-8859-1").indexOf("\r\n\r\n");
    return Arrays.copyOfRange(all, i + 4, all.length);
  }
  static void run(String name, Profile p) throws Exception {
    long t0 = System.currentTimeMillis();
    AjkClient c = new AjkClient(p);
    check(new String(httpGet(c, "/")).equals("hello from backend\n"), name + " small get");
    c.probe("127.0.0.1", 18999, 5000);
    Tunnel t = c.openTcp("127.0.0.1", 18998);
    byte[] payload = new byte[200000]; new Random(3).nextBytes(payload);
    final Tunnel tt = t;
    Thread w = new Thread(() -> { try { tt.write(payload, 0, payload.length); tt.shutdownOutput(); } catch (Exception e) { e.printStackTrace(); } });
    w.start();
    ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] d;
    while ((d = t.read()) != null) bo.write(d);
    w.join(); t.close();
    check(Arrays.equals(bo.toByteArray(), payload), name + " echo half-close");
    System.out.println(name + " OK  " + (System.currentTimeMillis() - t0) + "ms");
  }

  public static void main(String[] a) throws Exception {
    // ---------------- Injector unit checks
    Profile u = prof("ws", "none", "www.cdn.com:80", FULL);
    check(u.proxy.equals("www.cdn.com:80") && u.proxyHost().equals("www.cdn.com") && u.proxyPort() == 80, "proxy parse");
    check(u.payload.equals(FULL), "payload survives link round trip");
    Injector.Plan pl = Injector.build(u, "KEY123==", true);
    String all = ""; for (byte[] b : pl.parts) all += new String(b, "ISO-8859-1");
    check(pl.requests == 2 && pl.handshake, "full example: 2 requests, handshake merged");
    check(all.contains("GET-RAY /ajk HTTP/1.1\r\nHost: example.com\r\nConnection: AJK Upgrade\r\n"), "bare / became the AJK path, [hostdomainvpscdn] expanded");
    check(all.contains("Upgrade:websocket: AJK\r\nSec-WebSocket-Key: KEY123==\r\nSec-WebSocket-Version: 13\r\n\r\n"), "ws key + version appended");
    check(all.startsWith("GET /cdn-cgi/trace HTTP/1.1\r\nHost: www.cdn.com\r\n\r\n"), "front request untouched");
    check(!all.contains("[ua]") && all.contains("Mozilla/5.0"), "[ua] expanded");
    Injector.Plan px = Injector.build(u, null, false);
    check(px.requests == 2 && !px.handshake, "xhttp: payload is all front requests");
    u.hostcdn = "front.example.net";
    String all2 = new String(Injector.build(u, "K", true).parts[0], "ISO-8859-1") + "";
    check(Injector.render(u, "Host: [hostcdn]|[host]|[port]|[path]|[PROTOCOL]|[crlf]", null).equals("Host: front.example.net|example.com|18080|/ajk|HTTP/1.1|\r\n"), "placeholders");
    check(Injector.build(prof("ws", "none", "p:1", "GET / HTTP/1.1[split]\nHost: a[crlf][crlf]"), "K", true).parts.length == 2, "[split] makes two writes");
    try { prof("ws", "none", "p:99999", ""); check(false, "bad proxy port accepted"); } catch (IllegalArgumentException e) { }
    System.out.println("injector unit checks done");

    // ---------------- proxy is WS only (none or tls)
    for (String[] c : new String[][]{{"xhttp", "none"}, {"xhttp", "tls"}}) {
      try { prof(c[0], c[1], "127.0.0.1:18081", ""); check(false, "proxy accepted for " + c[0] + "/" + c[1]); }
      catch (IllegalArgumentException e) { }
    }
    check(prof("xhttp", "tls", "", FULL).proxy.isEmpty(), "xhttp/tls without proxy still fine");
    check(Profile.autoProxy("203.0.113.7", false, 443).equals("203.0.113.7:80") && Profile.autoProxy("vpn.example.com", true, 8443).equals("vpn.example.com:8443") && Profile.autoProxy("::1", false, 80).equals("[::1]:80"), "autoProxy");
    String ap = Profile.autoPayload("vpn.example.com");
    check(ap.startsWith("GET /cdn-cgi/trace HTTP/1.1[crlf]Host: vpn.example.com[crlf][crlf]GET-RAY / HTTP/1.1[crlf]Host: [hostdomainvpscdn]") && ap.contains("User-Agent:https://vpn.example.com/ [ua]") && !ap.contains("www.cdn.com"), "autoPayload uses the server address, no www.cdn.com");
    System.out.println("proxy rules OK");

    // ---------------- end to end through the mock proxy (127.0.0.1:18081)
    String PX = "127.0.0.1:18081";
    run("ws/none CONNECT proxy", prof("ws", "none", PX, ""));
    run("ws/none proxy+payload (front only)", prof("ws", "none", PX, FRONT));
    run("ws/none proxy+payload (cdn example)", prof("ws", "none", PX, FULL));
    run("ws/none proxy+payload (auto from address)", prof("ws", "none", PX, Profile.autoPayload("127.0.0.1")));
    // a refusing proxy gives a clear error
    try { new AjkClient(prof("ws", "none", "127.0.0.1:1", "")).probe("127.0.0.1", 18999, 3000); check(false, "dead proxy accepted"); }
    catch (IOException e) { System.out.println("dead proxy rejected: " + e.getMessage()); }
    System.out.println(fails == 0 ? "ALL PASS" : fails + " FAILED");
    System.exit(fails == 0 ? 0 : 1);
  }
}
