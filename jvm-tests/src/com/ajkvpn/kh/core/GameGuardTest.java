package com.ajkvpn.kh.core;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/** {@link GameGuard} on real sockets of this PC: limits only while a game runs, everything is given back afterwards. */
public class GameGuardTest {
    static int bad;
    static void ok(boolean c, String what) {
        System.out.println((c ? "  ok   " : "  FAIL ") + what);
        if (!c) bad++;
    }

    /** A server connection whose other end only swallows. */
    static final class End implements Stream {
        final Socket s, peer;
        End(ServerSocket ss) throws IOException {
            s = new Socket("127.0.0.1", ss.getLocalPort());
            s.setReceiveBufferSize(1 << 20);
            peer = ss.accept();
        }
        public void readFully(byte[] b, int off, int n) { }
        public void write(byte[] b, int off, int n) throws IOException { s.getOutputStream().write(b, off, n); }
        public void close() { }
        @Override public Socket socket(boolean up) { return s; }
        AjkChannel chan() throws IOException { return AjkChannel.client(this, "test"); }
    }

    public static void main(String[] a) throws Exception {
        ok(GameGuard.kernelAtLeast("5.15.123-android13-8", 5, 15) && GameGuard.kernelAtLeast("6.1.0", 5, 15), "new kernels");
        ok(!GameGuard.kernelAtLeast("5.10.198-android12", 5, 15) && !GameGuard.kernelAtLeast("4.19.1", 5, 15) && !GameGuard.kernelAtLeast(null, 5, 15), "old kernels, unknown kernel");
        ServerSocket ss = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        End game = new End(ss), load = new End(ss);
        game.chan().send(new byte[40], 0, 40);                   // a first round trip for the kernel to measure
        Thread.sleep(100);
        GameGuard g = new GameGuard();
        ok(g.idle(), "nothing to do without UDP");
        GameGuard.Bulk b = g.open(new Tunnel(load.chan()));
        int before = load.s.getReceiveBufferSize();
        GameGuard.Game u = g.game();
        u.tunnel = new UdpTunnel(game.chan());
        long t = 1000;
        for (int i = 0; i < 6; i++, t += 500) { u.packets += 15; u.bytes += 15 * 1300; b.down += 1 << 20; g.tick(t); }
        ok(load.s.getReceiveBufferSize() == before, "large UDP packets (video, P2P) are no game");
        for (int i = 0; i < 6; i++, t += 500) { u.packets += 2; u.bytes += 120; b.down += 1 << 20; g.tick(t); }
        ok(load.s.getReceiveBufferSize() == before, "a few packets (push, keepalive) are no game");
        for (int i = 0; i < 6; i++, t += 500) { u.packets += 15; u.bytes += 900; b.down += 1 << 20; g.tick(t); }
        int during = load.s.getReceiveBufferSize();
        ok(during < before && during > 16000, "game: the download's window is limited (" + before / 1024 + " -> " + during / 1024 + " KB)");
        End second = new End(ss);
        g.open(new Tunnel(second.chan()));
        ok(second.s.getReceiveBufferSize() < before, "a new download starts limited");
        for (int i = 0; i < 12; i++, t += 500) g.tick(t);
        ok(load.s.getReceiveBufferSize() >= before && second.s.getReceiveBufferSize() >= before, "game over: full speed again");
        g.close(u);
        ok(g.idle(), "nothing left to watch");
        System.out.println(bad == 0 ? "GAME GUARD TESTS PASSED" : bad + " FAILED");
        System.exit(bad == 0 ? 0 : 1);
    }
}
