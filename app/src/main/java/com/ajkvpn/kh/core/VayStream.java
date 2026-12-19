package com.ajkvpn.kh.core;

import java.io.IOException;

/** Adapts a VayDNS smux stream (Kotlin core, see VayTunnel.kt) to the blocking {@link Stream} the AJK channel reads and writes. */
final class VayStream implements Stream {
    private final VaySmuxStream s;

    VayStream(VaySmuxStream s) { this.s = s; }

    @Override public void readFully(byte[] b, int off, int len) throws IOException {
        int o = 0;
        while (o < len) {
            int n = s.read(b, off + o, len - o);
            if (n < 0) throw new IOException("VDNS stream closed");
            o += n;
        }
    }

    @Override public void write(byte[] b, int off, int len) throws IOException { s.write(b, off, len); }

    @Override public void close() { s.close(); }
}
