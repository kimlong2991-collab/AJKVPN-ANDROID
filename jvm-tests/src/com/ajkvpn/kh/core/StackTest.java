package com.ajkvpn.kh.core;

import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Drives NetStack with a fake kernel-side TCP/UDP "app" and checks the byte streams against the real AJK server. */
public class StackTest {
  static final int APP_IP = 0x0a000002, LOCAL = 0x7f000001;
  static NetStack stack;
  static final ConcurrentHashMap<Integer, BlockingQueue<byte[]>> routes = new ConcurrentHashMap<>();
  static volatile double lossRate = 0;
  static final Random lossRnd = new Random(42);
  static final AtomicInteger dropped = new AtomicInteger();
  static final AtomicInteger udpReplies = new AtomicInteger();
  static BlockingQueue<byte[]> udpQ = new LinkedBlockingQueue<>();
  static final List<byte[]> unrouted = Collections.synchronizedList(new ArrayList<>());

  static class AppConn {
    final int sport, dport; final BlockingQueue<byte[]> inq = new LinkedBlockingQueue<>();
    int snd, sndUna, rcvNxt, peerWnd = 0; boolean established, gotFin, gotRst, gotSynAck;
    final ByteArrayOutputStream rx = new ByteArrayOutputStream();
    volatile boolean stop; Thread th; long synAckAt;
    AppConn(int sport, int dport) { this.sport = sport; this.dport = dport; routes.put(sport, inq); }
    void start() { th = new Thread(this::loop, "app-" + sport); th.setDaemon(true); th.start(); }
    byte[] pkt(int flags, int seq, int ack, byte[] data, int off, int len, boolean mssOpt) {
      int hl = mssOpt ? 24 : 20; byte[] b = new byte[20 + hl + len];
      Pkt.ipHeader(b, b.length, 1, Pkt.TCP, APP_IP, LOCAL);
      Pkt.p16(b, 20, sport); Pkt.p16(b, 22, dport); Pkt.p32(b, 24, seq); Pkt.p32(b, 28, ack);
      b[32] = (byte)((hl / 4) << 4); b[33] = (byte) flags; Pkt.p16(b, 34, 65535);
      if (mssOpt) { b[40] = 2; b[41] = 4; Pkt.p16(b, 42, 1460); }
      if (len > 0) System.arraycopy(data, off, b, 20 + hl, len);
      Pkt.p16(b, 36, Pkt.transportChecksum(b, Pkt.TCP, APP_IP, LOCAL, hl + len));
      return b;
    }
    void emit(byte[] b) { stack.input(b, b.length); }
    synchronized void connect() throws Exception {
      snd = new Random().nextInt(); sndUna = snd + 1;
      emit(pkt(Pkt.SYN, snd, 0, null, 0, 0, true)); snd++;
      long t0 = System.currentTimeMillis();
      while (!established) { if (gotRst) throw new IOException("RST during connect"); if (System.currentTimeMillis() - t0 > 10000) throw new IOException("connect timeout"); wait(20); }
    }
    void loop() {
      try {
        while (!stop) {
          byte[] p = inq.poll(50, TimeUnit.MILLISECONDS);
          if (p == null) continue;
          handle(p);
        }
      } catch (Exception e) { e.printStackTrace(); }
    }
    synchronized void handle(byte[] p) {
      int ihl = (p[0] & 0xf) * 4; int flags = p[ihl + 13] & 0x3f; int seq = Pkt.i32(p, ihl + 4), ack = Pkt.i32(p, ihl + 8);
      int doff = ((p[ihl + 12] >> 4) & 0xf) * 4; int wnd = Pkt.u16(p, ihl + 14); int len = p.length - ihl - doff;
      // verify checksums the way a kernel would
      int src = Pkt.i32(p, 12), dst = Pkt.i32(p, 16);
      byte[] q = new byte[p.length]; System.arraycopy(p, 0, q, 0, p.length);
      int got = Pkt.u16(q, ihl + 16); q[ihl + 16] = 0; q[ihl + 17] = 0;
      if (ihl != 20) throw new RuntimeException("ihl");
      if (Pkt.fold(Pkt.sum(0, p, 0, 20)) != 0) throw new RuntimeException("bad ip checksum");
      if (Pkt.transportChecksum(q, Pkt.TCP, src, dst, p.length - 20) != got) throw new RuntimeException("bad tcp checksum");
      if ((flags & Pkt.RST) != 0) { gotRst = true; notifyAll(); return; }
      if ((flags & Pkt.SYN) != 0 && (flags & Pkt.ACK) != 0) {
        if (!gotSynAck) { gotSynAck = true; rcvNxt = seq + 1; peerWnd = wnd; sndUna = ack; established = true; emit(pkt(Pkt.ACK, snd, rcvNxt, null, 0, 0, false)); notifyAll(); }
        else emit(pkt(Pkt.ACK, snd, rcvNxt, null, 0, 0, false));
        return;
      }
      if ((flags & Pkt.ACK) != 0) { if (ack - sndUna > 0) sndUna = ack; peerWnd = wnd; notifyAll(); }
      boolean needAck = false;
      if (len > 0) {
        needAck = true;
        if (seq == rcvNxt) { rx.write(p, ihl + doff, len); rcvNxt += len; drainOoo(); }
        else if (seq - rcvNxt > 0) ooo.put((long) seq, Arrays.copyOfRange(p, ihl + doff, ihl + doff + len));
      }
      if ((flags & Pkt.FIN) != 0) { if (seq + len == rcvNxt && !gotFin) { gotFin = true; rcvNxt++; } needAck = true; notifyAll(); }
      if (needAck) emit(pkt(Pkt.ACK, snd, rcvNxt, null, 0, 0, false));
    }
    final TreeMap<Long, byte[]> ooo = new TreeMap<>();   // keyed by absolute seq (no wrap in tests: seqs are compared as ints below)
    void drainOoo() {
      boolean moved = true;
      while (moved) { moved = false;
        for (Iterator<Map.Entry<Long, byte[]>> it = ooo.entrySet().iterator(); it.hasNext(); ) {
          Map.Entry<Long, byte[]> e = it.next(); int s = (int)(long) e.getKey(); byte[] d = e.getValue();
          int diff = s - rcvNxt;
          if (diff + d.length <= 0) { it.remove(); continue; }
          if (diff <= 0) { rx.write(d, -diff, d.length + diff); rcvNxt += d.length + diff; it.remove(); moved = true; break; }
        }
      }
    }
    void write(byte[] d) throws Exception {
      int off = 0;
      while (off < d.length) {
        int n; byte[] seg;
        synchronized (this) {
          int inflight = snd - sndUna; int allowed = peerWnd - inflight;
          if (gotRst) throw new IOException("RST while writing");
          if (allowed <= 0) { wait(5); continue; }
          n = Math.min(1460, Math.min(allowed, d.length - off));
          seg = pkt(Pkt.ACK | Pkt.PSH, snd, rcvNxt, d, off, n, false); snd += n;
        }
        emit(seg); off += n;
      }
      synchronized (this) { long t0 = System.currentTimeMillis(); while (snd - sndUna > 0) { if (System.currentTimeMillis() - t0 > 20000) throw new IOException("uplink never acked"); wait(10);} }
    }
    void fin() { int s; synchronized (this) { s = snd; snd++; } emit(pkt(Pkt.FIN | Pkt.ACK, s, rcvNxt, null, 0, 0, false)); }
    byte[] readToFin(long timeoutMs) throws Exception {
      long t0 = System.currentTimeMillis();
      synchronized (this) { while (!gotFin && !gotRst) { if (System.currentTimeMillis() - t0 > timeoutMs) throw new IOException("timeout waiting FIN, got " + rx.size()); wait(20); } }
      if (gotRst) throw new IOException("RST, got " + rx.size());
      return rx.toByteArray();
    }
    void done() { stop = true; routes.remove(sport); }
  }

  static byte[] body(byte[] all) throws Exception {
    int i = new String(all, "ISO-8859-1").indexOf("\r\n\r\n"); return Arrays.copyOfRange(all, i + 4, all.length);
  }

  static int failures = 0;
  static void check(boolean ok, String what) { System.out.println((ok ? "  ok   " : "  FAIL ") + what); if (!ok) failures++; }

  static int portSeq = 40000;
  static synchronized int nextPort() { return portSeq++; }

  public static void main(String[] a) throws Exception {
    String type = a.length > 0 ? a[0] : "ws", sec = a.length > 1 ? a[1] : "none";
    Profile p = Profile.parse("ajk://Test-Secret_123-abcDEF@127.0.0.1:" + (sec.equals("tls") ? 18443 : 18080) + "?type=" + type + "&security=" + sec + "&path=%2Fajk&host=example.com&sni=example.com&insecure=1");
    AjkClient client = new AjkClient(p);
    stack = new NetStack((b, off, len) -> {
      byte[] c = Arrays.copyOfRange(b, off, off + len);
      int proto = c[9] & 0xff;
      if (proto == Pkt.UDP) { udpQ.add(c); return; }
      int ihl = 20; int dport = Pkt.u16(c, ihl + 2); int doff = ((c[ihl + 12] >> 4) & 0xf) * 4;
      int plen = len - ihl - doff;
      if (lossRate > 0 && plen > 0 && lossRnd.nextDouble() < lossRate) { dropped.incrementAndGet(); return; }
      BlockingQueue<byte[]> q = routes.get(dport);
      if (q != null) q.add(c); else unrouted.add(c);
    }, client);

    MessageDigest md = MessageDigest.getInstance("SHA-256");
    System.out.println("== mode " + type + "/" + sec);

    // 1. HTTP download 6 MB
    {
      long t0 = System.currentTimeMillis();
      AppConn c = new AppConn(nextPort(), 18999); c.start(); c.connect();
      c.write("GET /big HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes());
      byte[] all = c.readToFin(60000); byte[] b = body(all);
      byte[] ref = new byte[0]; // compare with sha chain
      ByteArrayOutputStream exp = new ByteArrayOutputStream(); for (int i = 0; exp.size() < 6 * 1024 * 1024; i++) exp.write(md.digest(String.valueOf(i).getBytes()));
      check(Arrays.equals(b, exp.toByteArray()), "6MB download through TUN stack, len=" + b.length + " in " + (System.currentTimeMillis() - t0) + "ms");
      c.fin(); Thread.sleep(300);
      check(c.gotFin && c.sndUna == c.snd, "graceful close (FIN both ways acked)");
      c.done();
    }
    // 2. echo with half close, 2MB upload
    {
      AppConn c = new AppConn(nextPort(), 18998); c.start(); c.connect();
      byte[] payload = new byte[2 * 1024 * 1024]; new Random(5).nextBytes(payload);
      Thread w = new Thread(() -> { try { c.write(payload); c.fin(); } catch (Exception e) { e.printStackTrace(); } }); w.start();
      byte[] got = c.readToFin(60000); w.join();
      check(Arrays.equals(got, payload), "2MB echo upload+download with half-close, len=" + got.length);
      c.done();
    }
    // 3. refused destination -> RST
    {
      AppConn c = new AppConn(nextPort(), 9); c.start();
      try { c.connect(); } catch (IOException e) { }
      long t0 = System.currentTimeMillis(); while (!c.gotRst && System.currentTimeMillis() - t0 < 8000) Thread.sleep(20);
      check(c.gotRst, "connection to closed port is reset");
      c.done();
    }
    // 4. stray segment for unknown flow -> RST
    {
      AppConn c = new AppConn(nextPort(), 18999); c.start();
      c.emit(c.pkt(Pkt.ACK | Pkt.PSH, 1000, 5000, "hi".getBytes(), 0, 2, false));
      long t0 = System.currentTimeMillis(); while (!c.gotRst && System.currentTimeMillis() - t0 < 3000) Thread.sleep(20);
      check(c.gotRst, "stray segment gets RST");
      c.done();
    }
    // 5. 30 parallel small HTTP flows
    {
      ExecutorService ex = Executors.newFixedThreadPool(30); List<Future<Boolean>> fs = new ArrayList<>();
      for (int i = 0; i < 30; i++) fs.add(ex.submit(() -> {
        AppConn c = new AppConn(nextPort(), 18999); c.start(); c.connect();
        c.write("GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes());
        boolean ok = new String(body(c.readToFin(30000))).equals("hello from backend\n"); c.fin(); Thread.sleep(400); c.done(); return ok; }));
      boolean ok = true; for (Future<Boolean> f : fs) ok &= f.get(60, TimeUnit.SECONDS); ex.shutdown();
      check(ok, "30 parallel flows");
    }
    // 6. DNS
    {
      byte[] q = {0x12, 0x34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 3, 'f', 'o', 'o', 0, 0, 1, 0, 1};
      byte[] b = new byte[28 + q.length];
      Pkt.ipHeader(b, b.length, 1, Pkt.UDP, APP_IP, LOCAL); Pkt.p16(b, 20, 50000); Pkt.p16(b, 22, 53 + 0); Pkt.p16(b, 24, 8 + q.length);
      System.arraycopy(q, 0, b, 28, q.length);
      // DNS to 127.0.0.1:53 is forwarded by the stack to dst:53; test resolver listens on 15353 so use proxy hook below
      System.out.println("  (dns end-to-end is covered separately in DnsTest)");
    }
    // 7. loss on the downlink: 2% of data segments dropped
    if (a.length < 3) {
      lossRate = 0.02; dropped.set(0);
      long t0 = System.currentTimeMillis();
      AppConn c = new AppConn(nextPort(), 18999); c.start(); c.connect();
      c.write("GET /big HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes());
      byte[] b = body(c.readToFin(120000));
      ByteArrayOutputStream exp = new ByteArrayOutputStream(); for (int i = 0; exp.size() < 6 * 1024 * 1024; i++) exp.write(md.digest(String.valueOf(i).getBytes()));
      check(Arrays.equals(b, exp.toByteArray()), "6MB download with 2% packet loss (" + dropped.get() + " segments dropped) in " + (System.currentTimeMillis() - t0) + "ms");
      lossRate = 0; c.fin(); Thread.sleep(400); c.done();
    }
    Thread.sleep(1500);
    System.out.println("active flows left: " + stack.activeFlows() + ", unrouted packets: " + unrouted.size());
    check(stack.activeFlows() == 0, "all flows cleaned up");
    stack.stop();
    System.out.println(failures == 0 ? "STACK TESTS PASSED" : "FAILURES: " + failures);
    System.exit(failures == 0 ? 0 : 1);
  }
}
