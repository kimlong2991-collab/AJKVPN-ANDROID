package com.ajkvpn.kh.core;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * hev-socks5-tunnel (heiher/hev-socks5-tunnel, C, lwIP) as the packet engine: it reads raw IP packets from the VPN
 * interface, terminates TCP / UDP, and hands every flow to {@link LocalSocks} over SOCKS5 (user / password).
 * Native library libhev-socks5-tunnel.so, built by tools/build_hev_android.sh with
 * PKGNAME=com/ajkvpn/kh/core CLSNAME=HevTunnel, so its JNI_OnLoad registers the four natives below on this class.
 * The VPN interface's fd is NOT closed by hev (an fd passed in stays the caller's).
 */
public final class HevTunnel {
    private static final String loadError;

    static {
        String err = null;
        try {
            System.loadLibrary("hev-socks5-tunnel");
        } catch (Throwable t) {
            err = t.getMessage() == null ? t.toString() : t.getMessage();
        }
        loadError = err;
    }

    private HevTunnel() { }

    public static boolean available() { return loadError == null; }

    public static String loadError() { return loadError; }

    /**
     * Writes the config to [dir]/hev-socks5-tunnel.yml and starts the engine on the VPN interface [fd].
     * TCP buffer 256 KB per direction (the 64 KB default capped one download); UDP through SOCKS5 UDP ASSOCIATE.
     */
    /**
     * Interface MTU (every engine; WARP has its own). 1420; TcpFlow.OUR_MSS (both cores) and DnsProxy.MAX_REPLY fit it. 8500 gave fewer packets per MB, but some phones / ROMs drop or never
     * deliver packets above the normal size on a VPN interface, so the VPN showed "connected", pings worked (small packets)
     * and downloads stayed at 0.
     */
    public static final int MTU = 1420;

    /** Which start is running. The end of the last connection is cleaned up in the background: it must not stop the engine of the next one. */
    private static int run;

    /** Returns the number {@link #stop} wants. */
    public static synchronized int start(File dir, int fd, int mtu, int socksPort, String user, String pass) throws IOException {
        if (!available()) throw new IOException("hev-socks5-tunnel not loaded: " + loadError);
        if (TProxyIsRunning()) TProxyStopService();
        String yml =
            "tunnel:\n" +
            "  mtu: " + mtu + "\n" +
            "  ipv4: 10.233.0.2\n" +
            "socks5:\n" +
            "  port: " + socksPort + "\n" +
            "  address: 127.0.0.1\n" +
            "  udp: 'udp'\n" +
            "  username: '" + user + "'\n" +
            "  password: '" + pass + "'\n" +
            "  pipeline: true\n" +                         // greeting + login + CONNECT in one write: no local round trips per new connection
            "misc:\n" +
            "  task-stack-size: 86016\n" +
            "  tcp-buffer-size: 262144\n" +
            "  udp-recv-buffer-size: 1048576\n" +         // games / calls: a burst of UDP is not dropped
            "  udp-copy-buffer-nums: 32\n" +
            "  connect-timeout: 10000\n" +
            // a game that is quiet for a minute (lobby, loading) kept losing its UDP session at hev's default of 60 s and came
            // back to the game server from another port = "reconnecting". Same limit as rpanel now.
            "  udp-read-write-timeout: 180000\n" +
            "  udp-new-timeout: 60000\n" +
            "  log-level: warn\n";
        File f = new File(dir, "hev-socks5-tunnel.yml");
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(yml.getBytes(StandardCharsets.UTF_8));
        }
        int me = ++run;
        if (!TProxyStartService(f.getAbsolutePath(), fd)) throw new IOException("hev-socks5-tunnel did not start");
        // the engine runs on its own thread: a bad config ends it at once
        try { Thread.sleep(150); } catch (InterruptedException ignored) { }
        if (!TProxyIsRunning()) throw new IOException("hev-socks5-tunnel stopped right after start");
        return me;
    }

    /** Ends the engine of that {@link #start}; does nothing when a newer one is running. */
    public static synchronized void stop(int which) {
        if (which == run && available()) TProxyStopService();
    }

    /** {tx packets, tx bytes, rx packets, rx bytes} of the VPN interface, or null. */
    public static long[] stats() {
        return available() ? TProxyGetStats() : null;
    }

    // registered by hev's JNI_OnLoad (names / signatures must match src/hev-jni.c)
    private static native boolean TProxyStartService(String configPath, int fd);

    private static native boolean TProxyStopService();

    private static native boolean TProxyIsRunning();

    private static native long[] TProxyGetStats();
}
