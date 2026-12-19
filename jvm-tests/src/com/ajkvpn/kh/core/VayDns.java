package com.ajkvpn.kh.core;

import java.io.IOException;

/** JVM-test stub: the real VayDns is Kotlin (core/VayTunnel.kt) and only exists in the Android build. */
public final class VayDns {
    private VayDns() {}

    public static VaySmuxStream open(Profile p) throws IOException { throw new IOException("VayDNS needs the Kotlin core (Android build)"); }

    public static void reset() {}
}
