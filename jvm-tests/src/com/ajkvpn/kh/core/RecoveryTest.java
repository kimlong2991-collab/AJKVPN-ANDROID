package com.ajkvpn.kh.core;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * "Connected but no internet": the phone's side (LocalSocks + AjkClient + NetGuard) against a small VLESS server behind a path that can
 * go silent, swallow or refuse connections, like a phone between Wi-Fi and mobile data. Self-contained, no other server needed.
 */
public class RecoveryTest {
  static int failures = 0;
  static void check(boolean ok, String what) { System.out.println((ok ? "  ok   " : "  FAIL ") + what); if (!ok) failures++; }
  static void go(Runnable r) { Thread t = new Thread(r, "sim"); t.setDaemon(true); t.start(); }
  static void quiet(AutoCloseable c) { try { c.close(); } catch (Exception ignored) { } }

  // ---- server: VLESS over TCP. Port 80 = web, UDP 53 = DNS, port 7 = silent (never answers, never closes)
  static volatile boolean userOk = true;
  static int server() throws IOException {
    ServerSocket ss = new ServerSocket(0, 500, InetAddress.getByName("127.0.0.1"));
    go(() -> { while (true) try { Socket c = ss.accept(); go(() -> vless(c)); } catch (IOException e) { return; } });
    return ss.getLocalPort();
  }
  static void vless(Socket c) {
    try {
      DataInputStream in = new DataInputStream(c.getInputStream()); OutputStream o = c.getOutputStream();
      byte[] h = new byte[17]; in.readFully(h); in.readFully(new byte[in.readUnsignedByte()]);
      int cmd = in.readUnsignedByte(), port = in.readUnsignedShort(), at = in.readUnsignedByte();
      in.readFully(new byte[at == 1 ? 4 : at == 3 ? 16 : in.readUnsignedByte()]);
      if (!userOk) { Thread.sleep(1500); c.close(); return; }                 // what Xray does: no word, closed later
      o.write(new byte[]{0, 0});
      if (cmd == 2) while (true) {
        byte[] d = new byte[in.readUnsignedShort()]; in.readFully(d);
        d[2] |= 0x80; ByteArrayOutputStream b = new ByteArrayOutputStream(); b.write(d.length >> 8); b.write(d.length); b.write(d); o.write(b.toByteArray());
      }
      if (port == 7) { while (in.read() >= 0) { } Thread.sleep(600000); }
      StringBuilder s = new StringBuilder(); int x;
      while ((x = in.read()) >= 0) { s.append((char) x); if (s.toString().endsWith("\r\n\r\n")) { s.setLength(0); o.write("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\n\r\n".getBytes()); } }
    } catch (Exception ignored) { } finally { quiet(c); }
  }

  // ---- the path between phone and server
  static final int OK = 0, SWALLOW = 1, REFUSE = 2;
  static volatile int mode = OK;
  static final Set<AtomicBoolean> links = ConcurrentHashMap.newKeySet();
  static final AtomicInteger opened = new AtomicInteger();
  static int path(int to) throws IOException {
    ServerSocket ss = new ServerSocket(0, 500, InetAddress.getByName("127.0.0.1"));
    go(() -> { while (true) try {
      Socket c = ss.accept(); opened.incrementAndGet();
      if (mode == REFUSE) { c.close(); continue; }
      AtomicBoolean live = new AtomicBoolean(mode == OK); links.add(live);
      Socket s = new Socket("127.0.0.1", to);
      go(() -> move(c, s, live)); go(() -> move(s, c, live));
    } catch (IOException e) { return; } });
    return ss.getLocalPort();
  }
  static void move(Socket a, Socket b, AtomicBoolean live) {
    byte[] x = new byte[16384];
    try { int n; while ((n = a.getInputStream().read(x)) > 0) if (live.get()) b.getOutputStream().write(x, 0, n); } catch (IOException ignored) { }
    if (live.get()) { quiet(a); quiet(b); }                                  // a silent path does not even tell about the end
  }
  /** Everything open now is dead, without a word. */
  static void silence() { for (AtomicBoolean l : links) l.set(false); links.clear(); }

  // ---- an app on the phone
  static Socket app(LocalSocks ls, int port) throws IOException {
    Socket s = new Socket("127.0.0.1", ls.port()); s.setSoTimeout(1500);
    ByteArrayOutputStream b = new ByteArrayOutputStream(); byte[] u = ls.user.getBytes(), p = ls.pass.getBytes();
    b.write(new byte[]{5, 1, 2, 1, (byte) u.length}); b.write(u); b.write(p.length); b.write(p); b.write(new byte[]{5, 1, 0, 1, 1, 1, 1, 1, 0, (byte) port});
    s.getOutputStream().write(b.toByteArray()); new DataInputStream(s.getInputStream()).readFully(new byte[2 + 2 + 10]);
    return s;
  }
  static boolean web(LocalSocks ls) {
    try (Socket s = app(ls, 80)) {
      s.getOutputStream().write("HEAD / HTTP/1.1\r\n\r\n".getBytes());
      return s.getInputStream().read() == 'H';
    } catch (IOException e) { return false; }
  }
  static long untilWeb(LocalSocks ls, long max) throws Exception {
    long t0 = System.nanoTime();
    while ((System.nanoTime() - t0) / 1000000 < max) { if (web(ls)) return (System.nanoTime() - t0) / 1000000; Thread.sleep(100); }
    return -1;
  }
  static class Dns implements AutoCloseable {
    final Socket c; final DatagramSocket d = new DatagramSocket(); final int port;
    Dns(LocalSocks ls) throws IOException {
      c = new Socket("127.0.0.1", ls.port()); byte[] u = ls.user.getBytes(), p = ls.pass.getBytes(); ByteArrayOutputStream b = new ByteArrayOutputStream();
      b.write(new byte[]{5, 1, 2, 1, (byte) u.length}); b.write(u); b.write(p.length); b.write(p); b.write(new byte[]{5, 3, 0, 1, 0, 0, 0, 0, 0, 0});
      c.getOutputStream().write(b.toByteArray()); byte[] r = new byte[14]; new DataInputStream(c.getInputStream()).readFully(r);
      port = (r[12] & 255) << 8 | r[13] & 255; d.setSoTimeout(300);
    }
    boolean ask(String name) {
      try {
        ByteArrayOutputStream b = new ByteArrayOutputStream(); b.write(new byte[]{0, 0, 0, 1, 9, 9, 9, 9, 0, 53, 1, 2, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0});
        b.write(name.length()); b.write(name.getBytes()); b.write(new byte[]{0, 0, 1, 0, 1});
        byte[] q = b.toByteArray(); d.send(new DatagramPacket(q, q.length, InetAddress.getByName("127.0.0.1"), port));
        DatagramPacket r = new DatagramPacket(new byte[2000], 2000); d.receive(r); return (r.getData()[13] & 15) == 0;
      } catch (IOException e) { return false; }
    }
    public void close() { quiet(c); d.close(); }
  }
  static int n;
  static long untilDns(LocalSocks ls, long max) throws Exception {
    long t0 = System.nanoTime();
    while ((System.nanoTime() - t0) / 1000000 < max) { try (Dns x = new Dns(ls)) { if (x.ask("name" + n++)) return (System.nanoTime() - t0) / 1000000; } }
    return -1;
  }

  static volatile boolean online = true, on = true;
  static final AtomicInteger resets = new AtomicInteger();
  static NetGuard guard(AjkClient c, LocalSocks ls) {
    NetGuard g = new NetGuard(new NetGuard.Env() {
      public boolean running() { return on; }
      public long up() { return ls.flowUp(); }
      public long down() { return ls.flowDown(); }
      public boolean trouble() { return ls.trouble() || c.failing(); }
      public boolean online() { return online; }
      public boolean check() { return SmartPick.check(c); }
      public void reset() { resets.incrementAndGet(); c.resetConnections(); ls.networkChanged(true); }
      public void state(boolean r) { }
      public boolean dead(int t) { return false; }
    });
    g.start();
    return g;
  }

  static int count(String name) { int k = 0; for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().startsWith(name)) k++; return k; }

  public static void main(String[] a) throws Exception {
    int port = path(server());
    Profile p = Profile.parse("ajk://11111111-2222-3333-4444-555555555555@127.0.0.1:" + port + "?type=v2ray&proto=vless&net=tcp&security=none");
    AjkClient c = new AjkClient(p);
    LocalSocks ls = new LocalSocks(c);
    c.enablePool(true); ls.warmDns(Arrays.asList("9.9.9.9"));
    NetGuard g = guard(c, ls);
    check(SmartPick.check(c), "the check sees a working server");
    check(web(ls) && untilDns(ls, 2000) >= 0, "web and DNS work");

    // Wi-Fi -> mobile: everything dead, the new network swallows for 2.5 s, its second event comes 1 s after the first
    mode = SWALLOW; silence(); g.changed(); Thread.sleep(1000); g.changed(); Thread.sleep(1500); mode = OK;
    long w = untilWeb(ls, 30000), d = untilDns(ls, 30000);
    check(w >= 0 && w < 6000 && d >= 0 && d < 6000, "network change, slow start: web back after " + w + " ms, DNS " + d + " ms");

    // the change is seen only at the end: two events 1 s apart, all that was opened between them is dead too
    Thread.sleep(3000); silence(); g.changed(); Thread.sleep(1000); web(ls); silence(); g.changed();
    w = untilWeb(ls, 30000); d = untilDns(ls, 30000);
    check(w >= 0 && w < 4000 && d >= 0 && d < 4000, "two changes within 1 s: web " + w + " ms, DNS " + d + " ms");

    // airplane mode: no network for 5 s, refused at first
    Thread.sleep(3000); online = false; mode = REFUSE; silence(); g.changed(); Thread.sleep(5000); online = true; g.changed(); Thread.sleep(700); mode = OK;
    w = untilWeb(ls, 30000); check(w >= 0 && w < 6000, "airplane mode off: web " + w + " ms");

    // the path dies and nobody tells (no event at all): an open app keeps asking on its old connection
    Thread.sleep(3000);
    Socket old = app(ls, 80); old.getOutputStream().write("HEAD / HTTP/1.1\r\n\r\n".getBytes()); old.getInputStream().read();
    int r0 = resets.get(); mode = SWALLOW; silence();
    long t0 = System.nanoTime(); go(() -> { try { while (true) { old.getOutputStream().write("HEAD / HTTP/1.1\r\n\r\n".getBytes()); Thread.sleep(500); } } catch (Exception ignored) { } });
    while (resets.get() == r0 && (System.nanoTime() - t0) / 1000000 < 40000) Thread.sleep(50);
    long seen = (System.nanoTime() - t0) / 1000000; mode = OK; w = untilWeb(ls, 30000);
    check(resets.get() > r0 && seen < 20000 && w >= 0 && w < 8000, "silent death noticed after " + seen + " ms, web back " + w + " ms later");

    // only lookups are stuck: an opening that hangs must not block all of them
    Thread.sleep(2500); mode = SWALLOW; silence(); go(() -> { try { untilDns(ls, 6000); } catch (Exception ignored) { } }); Thread.sleep(4000); mode = OK;
    d = untilDns(ls, 40000); check(d >= 0 && d < 15000, "DNS after a silent path: " + d + " ms");

    // a quiet phone and a site that never answers: nothing may be cut
    untilWeb(ls, 10000); Thread.sleep(3000); r0 = resets.get();
    Socket dead = app(ls, 7), game = app(ls, 80); dead.getOutputStream().write(1);
    Thread.sleep(12000); dead.getOutputStream().write(1); Thread.sleep(9000);
    game.getOutputStream().write("HEAD / HTTP/1.1\r\n\r\n".getBytes());
    check(resets.get() == r0 && game.getInputStream().read() == 'H', "one dead site: other connections stay");
    quiet(dead); quiet(game);

    // an account that has ended: accepted without a word by V2RAY servers
    userOk = false; c.resetConnections(); check(!SmartPick.check(c), "an ended V2RAY account does not pass the check"); userOk = true;
    c.resetConnections();

    // apps that hang up while the server's side stays open
    for (int i = 0; i < 60; i++) { Socket s = app(ls, 7); s.getOutputStream().write(1); s.close(); }
    Thread.sleep(1500); int before = Transport.openCount(); Thread.sleep(LocalSocks.LINGER_MS + 14000);
    check(Transport.openCount() < 12, "60 abandoned connections: " + before + " open, " + Transport.openCount() + " after the limit");

    on = false; g.stop(); ls.stop(); c.shutdown();

    // ---- WebSocket: one "502" of the CDN
    AtomicInteger ws = new AtomicInteger(), xh = new AtomicInteger(); AtomicBoolean bad = new AtomicBoolean(true);
    ServerSocket ss = new ServerSocket(0, 100, InetAddress.getByName("127.0.0.1"));
    go(() -> { while (true) try { Socket s = ss.accept(); go(() -> { try {
      String h = Transport.readHead(s.getInputStream()); OutputStream o = s.getOutputStream();
      if (!h.contains("Upgrade: websocket")) { xh.incrementAndGet(); o.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes()); s.close(); return; }
      ws.incrementAndGet();
      if (bad.get()) { o.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".getBytes()); s.close(); return; }
      String k = h.substring(h.indexOf("Sec-WebSocket-Key: ") + 19); k = k.substring(0, k.indexOf('\r'));
      o.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
          + Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-1").digest((k + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes())) + "\r\n\r\n").getBytes());
      while (s.getInputStream().read() >= 0) { }
    } catch (Exception ignored) { } }); } catch (IOException e) { return; } });
    AjkClient w1 = new AjkClient(Profile.parse("ajk://Test-Secret_123-abcDEF@127.0.0.1:" + ss.getLocalPort() + "?type=ws&security=none&path=%2Fajk"));
    try { w1.openTcp("1.1.1.1", 80); } catch (IOException ignored) { }
    bad.set(false); int x0 = xh.get(), w0 = ws.get();
    boolean open = false; try { w1.openTcp("1.1.1.1", 80); open = true; } catch (IOException ignored) { }
    check(open && ws.get() > w0 && xh.get() == x0, "one 502: the next connection uses WebSocket again (" + w1.transportInUse() + ")");

    System.out.println(failures == 0 ? "RECOVERY TESTS PASSED" : "FAILURES " + failures);
    System.exit(failures == 0 ? 0 : 1);
  }
}
