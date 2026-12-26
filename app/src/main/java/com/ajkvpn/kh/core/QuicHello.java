package com.ajkvpn.kh.core;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The first packet of an HTTP/3 connection (QUIC v1 Initial, RFC 9001) with a TLS ClientHello that names an SNI. A UDP server with an SNI
 * gets one at the start of every path; it carries nothing of ours and the server ignores it.
 */
final class QuicHello {
    private static final Charset ASCII = Charset.forName("US-ASCII");
    private static final SecureRandom RND = new SecureRandom();
    private static final byte[] SALT = {0x38, 0x76, 0x2c, (byte) 0xf7, (byte) 0xf5, 0x59, 0x34, (byte) 0xb3, 0x4d, 0x17,
        (byte) 0x9a, (byte) 0xe6, (byte) 0xa4, (byte) 0xc8, 0x0c, (byte) 0xad, (byte) 0xcc, (byte) 0xbb, 0x7f, 0x0a};
    private static final int SIZE = 1200;

    private QuicHello() { }

    /** A host name that can stand in a ClientHello. */
    static boolean valid(String sni) {
        return sni != null && sni.length() <= 253 && sni.matches("[A-Za-z0-9]([A-Za-z0-9_-]*[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9_-]*[A-Za-z0-9])?)+");
    }

    /** TLS 1.3 HKDF-Expand-Label, up to 32 bytes. */
    static byte[] label(byte[] secret, String name, int len) throws GeneralSecurityException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] l = ("tls13 " + name).getBytes(ASCII);
        o.write(0); o.write(len);
        o.write(l.length); o.write(l, 0, l.length);
        o.write(0); o.write(1);
        return Arrays.copyOf(AjkChannel.hmac(secret, o.toByteArray()), len);
    }

    private static byte[] rnd(int n) { byte[] b = new byte[n]; RND.nextBytes(b); return b; }

    private static void u16(ByteArrayOutputStream o, int v) { o.write(v >> 8); o.write(v); }

    private static void ext(ByteArrayOutputStream o, int type, byte[] d) { u16(o, type); u16(o, d.length); o.write(d, 0, d.length); }

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    private static byte[] clientHello(String sni) {
        byte[] name = sni.getBytes(ASCII);
        ByteArrayOutputStream e = new ByteArrayOutputStream(), t = new ByteArrayOutputStream();
        u16(t, name.length + 3); t.write(0); u16(t, name.length); t.write(name, 0, name.length);
        ext(e, 0, t.toByteArray());                              // server_name
        ext(e, 5, hex("0100000000"));                            // status_request
        ext(e, 10, hex("0006001d00170018"));                     // groups: x25519, P-256, P-384
        ext(e, 13, hex("0012040308040401050308050501080606010201"));   // signature algorithms
        ext(e, 16, hex("0003026833"));                           // ALPN h3
        ext(e, 18, new byte[0]);
        ext(e, 43, hex("020304"));                               // TLS 1.3
        ext(e, 45, hex("0101"));
        t.reset();
        u16(t, 36); u16(t, 0x1d); u16(t, 32); t.write(rnd(32), 0, 32);
        ext(e, 51, t.toByteArray());                             // key share
        // transport parameters: idle 30 s, 1472, windows as Hysteria has them (8 MB / 20 MB), 1024 streams, empty source id
        ext(e, 57, hex("010480007530" + "030245c0" + "040481400000" + "050480800000" + "060480800000" + "070480800000"
            + "08024400" + "09024400" + "0f00"));
        ByteArrayOutputStream h = new ByteArrayOutputStream();
        u16(h, 0x0303); h.write(rnd(32), 0, 32);
        h.write(0);                                              // no session id in QUIC
        byte[] suites = hex("0006130113021303");
        h.write(suites, 0, suites.length);
        h.write(1); h.write(0);
        byte[] x = e.toByteArray();
        u16(h, x.length); h.write(x, 0, x.length);
        byte[] b = h.toByteArray();
        ByteArrayOutputStream m = new ByteArrayOutputStream();
        m.write(1); m.write(0); u16(m, b.length); m.write(b, 0, b.length);
        return m.toByteArray();
    }

    static byte[] make(String sni) throws GeneralSecurityException {
        byte[] dcid = rnd(8), hello = clientHello(sni);
        byte[] secret = label(AjkChannel.hmac(SALT, dcid), "client in", 32);
        byte[] key = label(secret, "quic key", 16), iv = label(secret, "quic iv", 12), hp = label(secret, "quic hp", 16);
        int head = 1 + 4 + 1 + 8 + 1 + 1 + 2 + 4;                 // ends with the packet number, 4 bytes = 0
        byte[] p = new byte[SIZE];
        p[0] = (byte) 0xc3;
        p[4] = 1;
        p[5] = 8;
        System.arraycopy(dcid, 0, p, 6, 8);
        int len = SIZE - head + 4;
        p[16] = (byte) (0x40 | len >> 8);
        p[17] = (byte) len;
        byte[] plain = new byte[SIZE - head - 16];                // CRYPTO frame, the rest is padding (0)
        plain[0] = 6;
        plain[2] = (byte) (0x40 | hello.length >> 8);
        plain[3] = (byte) hello.length;
        System.arraycopy(hello, 0, plain, 4, hello.length);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        c.updateAAD(p, 0, head);
        c.doFinal(plain, 0, plain.length, p, head);
        Cipher a = Cipher.getInstance("AES/ECB/NoPadding");
        a.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(hp, "AES"));
        byte[] mask = a.doFinal(p, head, 16);
        p[0] ^= mask[0] & 0x0f;
        for (int i = 0; i < 4; i++) p[head - 4 + i] ^= mask[1 + i];
        return p;
    }
}
