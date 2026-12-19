package com.ajkvpn.kh.core;

import java.util.List;

/**
 * The Rust packet engine (libajkcore.so) on the VPN interface: TUN read / write, TCP/IP stack, UDP relay, DNS proxy.
 * WebSocket and XHTTP servers are also dialed natively ("native" mode); every other transport, and TLS / HTTP proxy /
 * payload dials, stay in Java and are reached over {@link CoreBridge}.
 */
public final class RustPlane implements DataPlane {
    private final CoreBridge bridge;
    private final boolean nativeMode;
    private volatile boolean stopped = false;

    private RustPlane(CoreBridge bridge, boolean nativeMode) {
        this.bridge = bridge;
        this.nativeMode = nativeMode;
    }

    /** Transports the Rust core dials itself; everything else goes through the Java client. */
    public static boolean nativeTransport(Profile p) {
        // XHTTP over HTTP/3 is carried by the Java client (Cronet QUIC); the Rust core then runs only the packet engine
        if (p.isH3()) return false;
        return Profile.TYPE_WS.equals(p.type) || Profile.TYPE_XHTTP.equals(p.type);
    }

    /**
     * Starts the engine (it probes the server itself in native mode). Throws with a user-facing message on failure;
     * the caller then falls back to the Java engine.
     */
    public static RustPlane start(Profile p, Upstream javaClient, List<String> dns, int cc, boolean dnsCache,
                                  boolean quic, boolean mux, int muxSessions) throws java.io.IOException {
        if (!RustCore.available()) throw new java.io.IOException("Rust core not loaded: " + RustCore.loadError());
        CoreBridge b = new CoreBridge(p, javaClient);
        boolean nat = nativeTransport(p);
        StringBuilder j = new StringBuilder(512);
        j.append('{');
        kv(j, "mode", nat ? "native" : "java").append(',');
        j.append("\"bridgePort\":").append(b.port()).append(',');
        kv(j, "bridgeToken", b.token()).append(',');
        j.append("\"profile\":{");
        kv(j, "type", p.type).append(',');
        kv(j, "address", p.address.trim()).append(',');
        j.append("\"port\":").append(p.port).append(',');
        kv(j, "path", p.path).append(',');
        kv(j, "hostHeader", p.hostHeader()).append(',');
        kv(j, "secret", p.secret).append(',');
        j.append("\"tls\":").append(p.isTls()).append(',');
        j.append("\"proxy\":").append(p.hasProxy());
        j.append("},");
        j.append("\"cc\":").append(cc).append(',');
        j.append("\"mux\":").append(mux).append(',');
        j.append("\"muxSessions\":").append(Math.max(1, muxSessions)).append(',');
        j.append("\"dnsCache\":").append(dnsCache).append(',');
        j.append("\"quic\":").append(quic).append(',');
        j.append("\"slowDns\":").append(p.isDns() || p.isDns2() || p.isVayDns()).append(',');
        j.append("\"dns\":[");
        for (int i = 0; i < dns.size(); i++) {
            if (i > 0) j.append(',');
            str(j, dns.get(i));
        }
        j.append("],");
        kv(j, "deviceId", AjkChannel.deviceIdValue()).append(',');
        kv(j, "deviceName", AjkChannel.deviceNameValue()).append(',');
        kv(j, "attest", AjkChannel.attestHex()).append(',');
        kv(j, "localIp", AjkChannel.localIp());
        j.append('}');
        String e;
        try {
            e = RustCore.start(j.toString());
        } catch (Throwable t) {
            e = "Rust core failed: " + t;
        }
        if (e != null && !e.isEmpty()) {
            b.close();
            throw new java.io.IOException(e);
        }
        return new RustPlane(b, nat);
    }

    /** Runs the engine on the VPN interface (the descriptor is duplicated: the caller keeps and closes its own). */
    public void attach(int tunFd) throws java.io.IOException {
        String e = RustCore.attachTun(tunFd);
        if (e != null && !e.isEmpty()) throw new java.io.IOException(e);
    }

    public boolean isNative() { return nativeMode; }

    private long[] stats() {
        long[] r = new long[3];
        if (stopped) return r;
        try {
            String[] w = RustCore.stats().split(" ");
            for (int i = 0; i < 3 && i < w.length; i++) r[i] = Long.parseLong(w[i]);
        } catch (Throwable ignored) { }
        return r;
    }

    @Override public long bytesUp() { return stats()[0]; }

    @Override public long bytesDown() { return stats()[1]; }

    public long activeFlows() { return stats()[2]; }

    /** e.g. "xhttp+mux", or "java" when the Java client carries the flows. */
    public String transport() {
        try {
            String[] w = RustCore.stats().split(" ");
            return w.length > 3 ? w[3] : "";
        } catch (Throwable t) { return ""; }
    }

    @Override public void networkChanged(boolean hard) {
        if (stopped) return;
        try { RustCore.networkChanged(hard, AjkChannel.localIp()); } catch (Throwable ignored) { }
    }

    public void checkNow() {
        if (stopped) return;
        try { RustCore.checkNow(); } catch (Throwable ignored) { }
    }

    @Override public void stop() {
        if (stopped) return;
        stopped = true;
        try { RustCore.stop(); } catch (Throwable ignored) { }
        bridge.close();
    }

    // ---------------------------------------------------------------------------------------------------- JSON

    private static StringBuilder kv(StringBuilder j, String k, String v) {
        str(j, k);
        j.append(':');
        return str(j, v);
    }

    private static StringBuilder str(StringBuilder j, String s) {
        j.append('"');
        if (s != null) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '"' || c == '\\') j.append('\\').append(c);
                else if (c < 32) j.append(String.format("\\u%04x", (int) c));
                else j.append(c);
            }
        }
        return j.append('"');
    }
}
