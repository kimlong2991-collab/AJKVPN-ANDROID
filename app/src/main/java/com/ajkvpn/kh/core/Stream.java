package com.ajkvpn.kh.core;

import java.io.IOException;

/** Byte stream under the AJK channel (WebSocket or XHTTP). Blocking. */
interface Stream {
    void readFully(byte[] b, int off, int len) throws IOException;

    void write(byte[] b, int off, int len) throws IOException;

    void close();

    /**
     * This stream carries game / call UDP: keep little unsent data in the kernel, so that after a stall of the link
     * fresh packets do not queue behind seconds of old ones (see {@link Transport#lowLatency}).
     */
    default void lowLatency() { }

    /** The socket to the server that carries the upload / the download; null = none of its own (DNS types). */
    default java.net.Socket socket(boolean up) { return null; }
}
