package com.ajkvpn.kh.core;

import java.nio.charset.Charset;

/**
 * JNI entry points of libajkcore.so (rust/ajkcore). Only byte arrays, ints and booleans go in; strings come back as
 * plain ASCII. Every call is safe to make when the library is missing: {@link #available()} is then false and the app
 * keeps using the Java engine.
 */
public final class RustCore {
    private RustCore() { }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final boolean LOADED;
    private static String loadError = "";

    static {
        boolean ok = false;
        try {
            System.loadLibrary("ajkcore");
            ok = true;
        } catch (Throwable t) {                     // UnsatisfiedLinkError, SecurityException ...
            loadError = String.valueOf(t.getMessage());
        }
        LOADED = ok;
    }

    public static boolean available() { return LOADED; }

    public static String loadError() { return loadError; }

    /** e.g. "1.4.0-rust", or "" without the library. */
    public static String version() {
        if (!LOADED) return "";
        try { return nativeVersion(); } catch (Throwable t) { return ""; }
    }

    /** null when started, else the error message. */
    static String start(String configJson) {
        return nativeStart(configJson.getBytes(UTF8));
    }

    /** null when the engine runs on the TUN, else the error message. The engine duplicates the descriptor. */
    static String attachTun(int fd) { return nativeAttachTun(fd); }

    static void stop() { nativeStop(); }

    static void networkChanged(boolean hard, String localIp) {
        nativeNetworkChanged(hard, (localIp == null ? "" : localIp).getBytes(UTF8));
    }

    static void checkNow() { nativeCheckNow(); }

    /** "up down flows transport" */
    static String stats() { return nativeStats(); }

    private static native String nativeVersion();
    private static native String nativeStart(byte[] config);
    private static native String nativeAttachTun(int fd);
    private static native void nativeStop();
    private static native void nativeNetworkChanged(boolean hard, byte[] localIp);
    private static native void nativeCheckNow();
    private static native String nativeStats();
}
