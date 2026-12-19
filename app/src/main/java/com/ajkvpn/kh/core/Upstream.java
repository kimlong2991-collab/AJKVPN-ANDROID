package com.ajkvpn.kh.core;

import java.io.IOException;

/** Where the userspace network stack sends its flows. */
public interface Upstream {
    Tunnel openTcp(String host, int port) throws IOException;

    UdpTunnel openUdp(String host, int port) throws IOException;
}
