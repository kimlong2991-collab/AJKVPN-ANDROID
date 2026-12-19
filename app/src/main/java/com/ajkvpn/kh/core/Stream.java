package com.ajkvpn.kh.core;

import java.io.IOException;

/** Byte stream under the AJK channel (WebSocket or XHTTP). Blocking. */
interface Stream {
    void readFully(byte[] b, int off, int len) throws IOException;

    void write(byte[] b, int off, int len) throws IOException;

    void close();
}
