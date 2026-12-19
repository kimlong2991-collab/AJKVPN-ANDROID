package com.ajkvpn.kh.core;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Hotspot proxy (HTTP, CONNECT, SOCKS5). Needs no AJK server. */
public class ShareProxyTest {
  static int bad = 0;
  static void check(boolean ok, String what) { System.out.println((ok ? "ok   " : "FAIL ") + what); if (!ok) bad++; }

  static String talk(int port, byte[]... parts) throws Exception {
    try (Socket s = new Socket(java.net.Proxy.NO_PROXY)) {
      s.connect(new InetSocketAddress("127.0.0.1", port), 3000);
      s.setSoTimeout(5000);
      ByteArrayOutputStream o = new ByteArrayOutputStream();
      try {
        for (byte[] p : parts) { s.getOutputStream().write(p); s.getOutputStream().flush(); Thread.sleep(30); }
        byte[] b = new byte[4096];
        for (int n; (n = s.getInputStream().read(b)) > 0; ) o.write(b, 0, n);
      } catch (SocketException e) { /* closed by the proxy */ }
      return o.toString("ISO-8859-1");
    }
  }
  static byte[] a(String s) { return s.getBytes(StandardCharsets.ISO_8859_1); }

  public static void main(String[] args) throws Exception {
    HttpServer web = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    web.createContext("/", x -> {
      byte[] body = x.getRequestBody().readAllBytes();
      byte[] r = a(x.getRequestMethod() + " " + x.getRequestHeaders().getFirst("Host") + x.getRequestURI() + " "
          + x.getRequestHeaders().containsKey("Proxy-connection") + " " + new String(body));
      x.sendResponseHeaders(200, r.length);
      x.getResponseBody().write(r);
      x.close();
    });
    web.start();
    int webPort = web.getAddress().getPort();
    List<String> asked = Collections.synchronizedList(new ArrayList<>());
    Upstream up = new Upstream() {
      public Tunnel openTcp(String host, int port) throws IOException {
        asked.add(host + ":" + port);
        if (host.equals("dead.example")) throw new IOException("no");
        Socket s = new Socket(java.net.Proxy.NO_PROXY);
        s.connect(new InetSocketAddress("127.0.0.1", webPort));
        return new Tunnel(s);
      }
      public UdpTunnel openUdp(String h, int p) throws IOException { throw new IOException("no udp"); }
    };
    ShareProxy p = new ShareProxy(up, "127.0.0.1", 0, (l, r) -> true);
    String req = "POST /a?b=1 HTTP/1.1\r\nHost: t.example\r\nContent-Length: 4\r\nConnection: close\r\n\r\n";
    String r = talk(p.port(), a("POST http://t.example/a?b=1 HTTP/1.1\r\nHost: t.example\r\nProxy-Connection: keep-alive\r\nConnection: keep-alive\r\nX: "
        + "y".repeat(9000) + "\r\nContent-Length: 4\r\n\r\nbo"), a("dy"));
    check(r.startsWith("HTTP/1.1 200") && r.endsWith("POST t.example/a?b=1 false body"), "http request");
    r = talk(p.port(), a("CONNECT t.example:8443 HTTP/1.1\r\nHost: t.example:8443\r\n\r\n"), a(req + "body"));
    check(r.startsWith("HTTP/1.1 200 Connection established\r\n\r\nHTTP/1.1 200") && r.endsWith("false body"), "CONNECT");
    r = talk(p.port(), new byte[]{5, 1, 0}, a("\5\1\0\3\11t.example\0\120"), a(req + "body"));
    check(r.startsWith("\5\0\5\0\0\1") && r.endsWith("false body"), "SOCKS5 with a name");
    check(asked.toString().equals("[t.example:80, t.example:8443, t.example:80]"), "names and ports through the tunnel " + asked);
    check(talk(p.port(), a("CONNECT dead.example:443 HTTP/1.1\r\n\r\n")).startsWith("HTTP/1.1 502"), "server refused");
    for (String b : new String[]{"GET / HTTP/1.1\r\n\r\n", "x\r\n\r\n", "CONNECT a:99999 HTTP/1.1\r\n\r\n", "GET http://[::1]/ HTTP/1.1\r\n\r\n"})
      check(talk(p.port(), a(b)).startsWith("HTTP/1.1 400"), "bad request " + b.trim());
    check(p.bytesUp() > 9000 && p.bytesDown() > 300, "traffic counted");
    int port = p.port();
    p.stop();
    p = new ShareProxy(up, "127.0.0.1", port, (l, g) -> false);
    check(talk(port, a("CONNECT t.example:443 HTTP/1.1\r\n\r\n")).isEmpty(), "stranger gets nothing, port usable again");
    p.stop();

    web.stop(0);
    System.out.println(bad == 0 ? "ALL PASS" : bad + " FAILED");
    System.exit(bad == 0 ? 0 : 1);
  }
}
