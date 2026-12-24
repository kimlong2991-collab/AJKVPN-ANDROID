package com.ajkvpn.kh.core;
import java.io.*;
import java.net.*;
import java.util.*;

/** Smart connect: fastest working server, V2RAY servers that accept but carry nothing are refused. No network needed. */
public class SmartPickTest {
    static final String ID = "00112233-4455-6677-8899-aabbccddeeff";

    /** VLESS over plain TCP; answers every web request after delay ms. mode: 0 works, 1 closes after the login, 2 never answers, 3 speaks garbage. */
    static int server(final int delay, final int mode) throws IOException {
        final ServerSocket ss = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    final Socket s = ss.accept();
                    Thread w = new Thread(() -> { try { serve(s, delay, mode); } catch (Exception e) { } finally { try { s.close(); } catch (IOException x) { } } });
                    w.setDaemon(true); w.start();
                } catch (IOException e) { return; }
            }
        });
        t.setDaemon(true); t.start();
        return ss.getLocalPort();
    }

    static void serve(Socket s, int delay, int mode) throws Exception {
        DataInputStream in = new DataInputStream(s.getInputStream());
        OutputStream out = s.getOutputStream();
        in.readFully(new byte[18]);                       // version, uuid, no addons
        in.readFully(new byte[4]);                        // command, port, address type
        in.readFully(new byte[4]);                        // IPv4 (1.1.1.1); a name is not used by a working server here
        if (mode == 1) return;
        boolean first = true;
        StringBuilder b = new StringBuilder();
        while (true) {
            int c = in.read();
            if (c < 0) return;
            b.append((char) c);
            if (b.indexOf("\r\n\r\n") < 0) continue;
            b.setLength(0);
            if (mode == 2) continue;
            Thread.sleep(delay + (first ? 60 : 0));       // the first answer includes the server's own connect
            if (first) out.write(new byte[]{0, 0});
            first = false;
            out.write(mode == 3 ? "SSH-2.0-x\r\n\r\n".getBytes() : "HTTP/1.1 301 Moved\r\nServer: x\r\n\r\n".getBytes());
            out.flush();
        }
    }

    static Profile vless(int port) { return Profile.parse("vless://" + ID + "@127.0.0.1:" + port + "?type=tcp&security=none#x"); }

    static SmartPick.Item real(String id, int port) {
        final Profile p = vless(port);
        return new SmartPick.Item(id, false, () -> { try { return SmartPick.INSTANCE.measure(p); } catch (IOException e) { throw new RuntimeException(e); } });
    }
    static SmartPick.Item fake(String id, boolean slow, final long wait, final long ms) {
        return new SmartPick.Item(id, slow, () -> { try { Thread.sleep(wait); } catch (InterruptedException e) { } if (ms < 0) throw new RuntimeException("dead"); return ms; });
    }

    static int bad = 0;
    static void check(String name, boolean ok, Object got) { System.out.println((ok ? "ok   " : "FAIL ") + name + "  " + got); if (!ok) bad++; }
    static String pick(List<SmartPick.Item> l) { SmartPick.Result r = SmartPick.INSTANCE.best(l, () -> true); return r == null ? "none" : r.getId(); }

    public static void main(String[] a) throws Exception {
        long t0 = System.nanoTime();
        long ms = SmartPick.INSTANCE.measure(vless(server(80, 0)));
        check("measures the clean round trip", ms >= 80 && ms < 130, ms + " ms");
        for (int mode = 1; mode <= 3; mode++) {
            String got;
            try { got = SmartPick.INSTANCE.measure(vless(server(10, mode))) + " ms"; } catch (IOException e) { got = "refused: " + e.getMessage(); }
            check("server that carries nothing, kind " + mode, got.startsWith("refused"), got);
        }
        ServerSocket gone = new ServerSocket(0); int closed = gone.getLocalPort(); gone.close();
        t0 = System.nanoTime();
        String r = pick(Arrays.asList(real("dead", closed), real("login ended", server(1, 1)), real("silent", server(1, 2)),
            real("300ms", server(300, 0)), real("40ms", server(40, 0)), real("120ms", server(120, 0))));
        long took = (System.nanoTime() - t0) / 1000000;
        check("fastest working of 6", r.equals("40ms"), r + " after " + took + " ms");
        check("does not wait for the dead ones", took < 2500, took + " ms");
        r = pick(Arrays.asList(fake("dns", true, 10, 5), fake("ws", false, 800, 200)));
        check("DNS only when nothing else works", r.equals("ws"), r);
        r = pick(Arrays.asList(fake("dns", true, 10, 5), fake("ws", false, 300, -1)));
        check("DNS when the rest is dead", r.equals("dns"), r);
        check("all dead", pick(Arrays.asList(fake("a", false, 10, -1), fake("b", false, 20, -1))).equals("none"), "");
        check("empty list", pick(new ArrayList<SmartPick.Item>()).equals("none"), "");
        final long until = System.currentTimeMillis() + 300;
        t0 = System.nanoTime();
        SmartPick.Result x = SmartPick.INSTANCE.best(Arrays.asList(fake("a", false, 5000, 10)), () -> System.currentTimeMillis() < until);
        took = (System.nanoTime() - t0) / 1000000;
        check("stops when the user disconnects", x == null && took < 700, took + " ms");
        System.out.println(bad == 0 ? "ALL OK" : bad + " FAILED");
        System.exit(bad == 0 ? 0 : 1);
    }
}
