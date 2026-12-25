package com.ajkvpn.kh.core;

/** What the VPN service needs from the packet engine: the Rust core ({@link RustPlane}) or the Java {@link NetStack}. */
public interface DataPlane {
    long bytesUp();

    long bytesDown();

    /** Bytes of app connections without DNS (V2RAY / SOCKS5 lookups may not go through the server). Default: everything. */
    default long flowUp() { return bytesUp(); }

    default long flowDown() { return bytesDown(); }

    /** Lookups keep failing. */
    default boolean trouble() { return false; }

    /** The phone switched network: drop what was bound to the old one. hard = the old path is surely gone. */
    void networkChanged(boolean hard);

    void stop();
}
