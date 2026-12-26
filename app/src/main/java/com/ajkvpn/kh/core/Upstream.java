package com.ajkvpn.kh.core;

import java.io.IOException;

/** Where the userspace network stack sends its flows. */
public interface Upstream {
    Tunnel openTcp(String host, int port) throws IOException;

    UdpTunnel openUdp(String host, int port) throws IOException;

    /** Open connections go on by themselves after the phone changed its network: the engine must not cut them. */
    default boolean survivesNetworkChange() { return false; }
}
