package com.ajkvpn.kh.core;

import java.io.IOException;

/**
 * JNI entry points of libajaktun.so (rust/ajaktun), our own TUN engine: it reads the raw IP packets of the VPN interface, ends the
 * apps' TCP connections and hands TCP content and UDP datagrams to {@link TunPlane}. No SOCKS5 and no local port in between.
 */
public final class AjakTun {
    /**
     * Interface MTU (every engine; WARP has its own). 1420; TcpFlow.OUR_MSS (both cores) and DnsProxy.MAX_REPLY fit it. 8500 gave
     * fewer packets per MB, but some phones / ROMs drop or never deliver packets above the normal size on a VPN interface, so the
     * VPN showed "connected", pings worked (small packets) and downloads stayed at 0.
     */
    public static final int MTU = 1420;
    /** {@link #nativeUdpRead} wants room for the largest datagram. */
    static final int UDP_BUFFER = 128 * 1024;
    static final int UDP_HEAD = 14;

    private static final String loadError;

    static {
        String err = null;
        try {
            System.loadLibrary("ajaktun");
        } catch (Throwable t) {
            err = t.getMessage() == null ? t.toString() : t.getMessage();
        }
        loadError = err;
    }

    private AjakTun() { }

    public static boolean available() { return loadError == null; }

    public static String loadError() { return loadError; }

    /** Runs on a copy of [fd]; [ownIp] = the interface's address. Returns the number all other calls want. */
    static int start(int fd, int mtu, boolean quic, int ownIp) throws IOException {
        if (!available()) throw new IOException("ajaktun not loaded: " + loadError);
        int h = nativeStart(fd, mtu, quic, ownIp);
        if (h <= 0) throw new IOException("ajaktun did not start (error " + -h + ")");
        return h;
    }

    private static native int nativeStart(int fd, int mtu, boolean quic, int ownIp);

    /** Resets every connection, ends all waiting calls and closes its copy of the interface before it returns. */
    static native void nativeStop(int engine);

    static native void nativeResetAll(int engine);

    /** Waits for the next connection of an app; -1 = stopped. */
    static native int nativeAccept(int engine);

    /** IPv4 address << 16 | port; -1 = the app has already hung up. */
    static native long nativeTarget(int engine, int flow);

    /** Waits for data; 0 = the app has sent everything, -1 = broken off. */
    static native int nativeRead(int engine, int flow, byte[] b, int max);

    /** Waits while the app does not read; false = the connection is gone. */
    static native boolean nativeWrite(int engine, int flow, byte[] b, int off, int len);

    /** Nothing more comes from the server. */
    static native void nativeFinish(int engine, int flow);

    /** Must be called once for every accepted connection. hard = reset. */
    static native void nativeClose(int engine, int flow, boolean hard);

    /** Waits for datagrams; whole records [length 2][src 4][dst 4][sport 2][dport 2][data]. Returns the bytes, 0 = stopped. */
    static native int nativeUdpRead(int engine, byte[] b, int max);

    /** setsockopt with a number, on a socket of ours. False = this kernel does not have it. */
    static native boolean nativeSetOpt(int fd, int level, int name, int value);

    /** Round trip of a TCP connection as the kernel measures it, in microseconds; upper 32 bits: the lowest so far. 0 = unknown. */
    static native long nativeRtt(int fd);

    static native void nativeUdpWrite(int engine, int fromIp, int fromPort, int toIp, int toPort, byte[] b, int len);
}
