package com.ajkvpn.kh.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * AJK framed AEAD channel. Mirrors ajk/proto.py.
 *
 * HELLO = nonce(16) | unix_time(8, BE) | HMAC-SHA256(secret, "AJK-auth"|nonce|time)[:16]
 * keys  = HKDF-SHA256(secret, salt=nonce, info="AJK c2s" / "AJK s2c")
 * frame = AEAD(len:2)(18 bytes) | AEAD(payload)(len+16)       len == 0 -> EOF
 */
public final class AjkChannel {
    static final int MAX_PAYLOAD = 16384;
    static final int VERSION = 1;
    static final int CMD_TCP = 1;
    static final int CMD_UDP = 2;
    /** AJK-MUX session (see {@link Mux}); servers without it close the channel, and the client falls back. */
    static final int CMD_MUX = 3;
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final SecureRandom RND = new SecureRandom();
    private static final byte[] EMPTY = new byte[0];

    private final Stream s;
    private final ChaCha20Poly1305 tx, rx;
    private long txn = 0, rxn = 0;
    private byte[] prefix;
    private final Object txLock = new Object();

    private AjkChannel(Stream s, byte[] sendKey, byte[] recvKey, byte[] hello) {
        this.s = s;
        this.tx = new ChaCha20Poly1305(sendKey);
        this.rx = new ChaCha20Poly1305(recvKey);
        this.prefix = hello;
    }

    static AjkChannel client(Stream s, String secret) throws IOException {
        try {
            byte[] key = secret.getBytes(UTF8);
            byte[] nonce = new byte[16];
            RND.nextBytes(nonce);
            long now = System.currentTimeMillis() / 1000L;
            byte[] ts = new byte[8];
            for (int i = 0; i < 8; i++) ts[i] = (byte) (now >>> (8 * (7 - i)));
            byte[] msg = new byte[8 + 16 + 8];
            System.arraycopy("AJK-auth".getBytes(UTF8), 0, msg, 0, 8);
            System.arraycopy(nonce, 0, msg, 8, 16);
            System.arraycopy(ts, 0, msg, 24, 8);
            byte[] tag = hmac(key, msg);
            byte[] hello = new byte[40];
            System.arraycopy(nonce, 0, hello, 0, 16);
            System.arraycopy(ts, 0, hello, 16, 8);
            System.arraycopy(tag, 0, hello, 24, 16);
            return new AjkChannel(s, hkdf(key, nonce, "AJK c2s"), hkdf(key, nonce, "AJK s2c"), hello);
        } catch (GeneralSecurityException e) {
            throw new IOException("crypto init failed: " + e);
        }
    }

    /** The 40-byte AJK login (nonce | time | tag) alone: the UDP IP tunnel sends it inside its Noise handshake. */
    static byte[] loginHello(String secret) throws IOException {
        try {
            byte[] key = secret.getBytes(UTF8);
            byte[] nonce = new byte[16];
            RND.nextBytes(nonce);
            long now = System.currentTimeMillis() / 1000L;
            byte[] ts = new byte[8];
            for (int i = 0; i < 8; i++) ts[i] = (byte) (now >>> (8 * (7 - i)));
            byte[] msg = new byte[8 + 16 + 8];
            System.arraycopy("AJK-auth".getBytes(UTF8), 0, msg, 0, 8);
            System.arraycopy(nonce, 0, msg, 8, 16);
            System.arraycopy(ts, 0, msg, 24, 8);
            byte[] tag = hmac(key, msg);
            byte[] hello = new byte[40];
            System.arraycopy(nonce, 0, hello, 0, 16);
            System.arraycopy(ts, 0, hello, 16, 8);
            System.arraycopy(tag, 0, hello, 24, 16);
            return hello;
        } catch (GeneralSecurityException e) {
            throw new IOException("crypto init failed: " + e);
        }
    }

    private static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key.length == 0 ? new byte[1] : key, "HmacSHA256"));
        return m.doFinal(data);
    }

    /** HKDF-SHA256 (RFC 5869), single output block (32 bytes). */
    private static byte[] hkdf(byte[] ikm, byte[] salt, String info) throws GeneralSecurityException {
        byte[] prk = hmac(salt, ikm);
        byte[] inf = info.getBytes(UTF8);
        byte[] in = new byte[inf.length + 1];
        System.arraycopy(inf, 0, in, 0, inf.length);
        in[inf.length] = 1;
        return hmac(prk, in);
    }

    // ------------------------------------------------------------------ send
    void send(byte[] data, int off, int len) throws IOException {
        synchronized (txLock) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(len + len / 800 * 36 + 80);
            if (prefix != null) { out.write(prefix, 0, prefix.length); prefix = null; }
            int pos = 0;
            while (pos < len) {
                int n = Math.min(MAX_PAYLOAD, len - pos);
                byte[] hdr = {(byte) (n >> 8), (byte) n};
                byte[] a = tx.seal(txn++, hdr, 0, 2);
                byte[] b = tx.seal(txn++, data, off + pos, n);
                out.write(a, 0, a.length);
                out.write(b, 0, b.length);
                pos += n;
            }
            if (out.size() > 0) {
                byte[] w = out.toByteArray();
                s.write(w, 0, w.length);
            }
        }
    }

    /** Several messages (UDP datagrams), one write. */
    void sendMany(java.util.List<byte[]> l) throws IOException {
        synchronized (txLock) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
            if (prefix != null) { out.write(prefix, 0, prefix.length); prefix = null; }
            for (byte[] d : l) {
                byte[] a = tx.seal(txn++, new byte[]{(byte) (d.length >> 8), (byte) d.length}, 0, 2);
                byte[] b = tx.seal(txn++, d, 0, d.length);
                out.write(a, 0, a.length);
                out.write(b, 0, b.length);
            }
            byte[] w = out.toByteArray();
            s.write(w, 0, w.length);
        }
    }

    void sendEof() throws IOException {
        synchronized (txLock) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(40 + 18);
            if (prefix != null) { out.write(prefix, 0, prefix.length); prefix = null; }
            byte[] a = tx.seal(txn++, new byte[]{0, 0}, 0, 2);
            out.write(a, 0, a.length);
            byte[] w = out.toByteArray();
            s.write(w, 0, w.length);
        }
    }

    /** Returns the next payload; an empty array means EOF (half close). */
    byte[] recv() throws IOException {
        byte[] hdr = new byte[2 + ChaCha20Poly1305.TAG];
        s.readFully(hdr, 0, hdr.length);
        byte[] l = rx.open(rxn++, hdr, 0, hdr.length);
        int n = ((l[0] & 0xff) << 8) | (l[1] & 0xff);
        if (n == 0) return EMPTY;
        byte[] body = new byte[n + ChaCha20Poly1305.TAG];
        s.readFully(body, 0, body.length);
        return rx.open(rxn++, body, 0, body.length);
    }

    void close() {
        s.close();
    }

    // ------------------------------------------------------------------ command
    static byte[] encodeCommand(int cmd, String host, int port) throws IOException {
        return encodeCommand(cmd, host, port, 0);
    }

    /** cc: 0 = server default, 1 = BBR, 2 = CUBIC. Sent as an optional trailer that older servers ignore. */
    static byte[] encodeCommand(int cmd, String host, int port, int cc) throws IOException {
        return encodeCommand(cmd, host, port, cc, null);
    }

    /** Stable device ID and name sent with every command (set once at app start). The server counts the device limit by ID. */
    private static volatile String deviceId = "";
    private static volatile String deviceName = "";

    public static void setDevice(String id, String name) {
        deviceId = cleanId(id);
        deviceName = cleanName(name);
    }

    /** SHA-256 of this app's signing certificate (32 bytes), sent so the server can verify the APK. null = not sent. */
    private static volatile byte[] attest = null;

    public static void setAttest(String hex) {
        byte[] out = null;
        if (hex != null) {
            String h = hex.trim().replace(":", "");
            if (h.length() == 64) {
                try {
                    byte[] b = new byte[32];
                    for (int i = 0; i < 32; i++) b[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
                    out = b;
                } catch (NumberFormatException ignored) { }
            }
        }
        attest = out;
    }

    /** For the Rust core: the same identity goes into its command trailer. */
    static String deviceIdValue() { return deviceId; }
    static String deviceNameValue() { return deviceName; }
    static String attestHex() {
        byte[] a = attest;
        if (a == null) return "";
        StringBuilder sb = new StringBuilder(64);
        for (byte b : a) sb.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        return sb.toString();
    }

    static String cleanId(String v) {
        if (v == null) return "";
        v = v.trim();
        return v.matches("[A-Za-z0-9._\\-]{8,40}") ? v : "";
    }

    static String cleanName(String v) {
        if (v == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length(); i++) { char c = v.charAt(i); if (c >= 32 && c != 127) sb.append(c); }
        String t = sb.toString().trim();
        while (t.getBytes(UTF8).length > 40) t = t.substring(0, t.length() - 1);
        return t;
    }

    /**
     * dev: this device's own local IP. Trailer: 0xCC cc 0xDD n ip [0xEE n id] [0xEF n name]. The ID is what the server's
     * device limit counts; the name is shown in the panel. Older servers read the first part and ignore the rest.
     */
    static byte[] encodeCommand(int cmd, String host, int port, int cc, String dev) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(VERSION);
        o.write(cmd);
        byte[] ip4 = parseIPv4(host);
        if (ip4 != null) {
            o.write(1);
            o.write(ip4, 0, 4);
        } else if (host.indexOf(':') >= 0) {
            byte[] ip6 = java.net.InetAddress.getByName(host).getAddress();   // literal only, no DNS
            if (ip6.length == 4) { o.write(1); } else { o.write(4); }
            o.write(ip6, 0, ip6.length);
        } else {
            byte[] h = host.getBytes(UTF8);
            if (h.length > 255) throw new IOException("host too long");
            o.write(3);
            o.write(h.length);
            o.write(h, 0, h.length);
        }
        o.write(port >> 8);
        o.write(port);
        byte[] d = dev == null ? new byte[0] : dev.getBytes(UTF8);
        if (d.length > 45) d = new byte[0];
        byte[] id = deviceId.getBytes(UTF8);
        byte[] nm = deviceName.getBytes(UTF8);
        int ccv = cc >= 1 && cc <= 4 ? cc : 0;          // 1 BBR, 2 CUBIC, 3 BBR v2, 4 BBR v3
        byte[] at = attest;
        if (d.length > 0 || id.length > 0 || nm.length > 0 || at != null) {
            o.write(0xCC); o.write(ccv);
            o.write(0xDD); o.write(d.length); o.write(d, 0, d.length);
            if (id.length > 0) { o.write(0xEE); o.write(id.length); o.write(id, 0, id.length); }
            if (nm.length > 0) { o.write(0xEF); o.write(nm.length); o.write(nm, 0, nm.length); }
            if (at != null) {                                   // Android attestation: platform "a" + signing-cert SHA-256
                o.write(0xF0); o.write(1); o.write('a');
                o.write(0xF1); o.write(32); o.write(at, 0, 32);
            }
        } else if (ccv != 0) { o.write(0xCC); o.write(ccv); }
        return o.toByteArray();
    }

    private static volatile String localIpCache;

    /** This device's own address on its network (first non-loopback IPv4/IPv6, VPN tun skipped); "127.0.0.1" if none. */
    static String localIp() {
        String c = localIpCache;
        if (c != null) return c;
        String found = "127.0.0.1";
        try {
            java.util.Enumeration<java.net.NetworkInterface> ifs = java.net.NetworkInterface.getNetworkInterfaces();
            String v6 = null;
            outer:
            while (ifs != null && ifs.hasMoreElements()) {
                java.net.NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.getName().startsWith("tun")) continue;
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                    if (a instanceof java.net.Inet4Address) { found = a.getHostAddress(); break outer; }
                    if (v6 == null) v6 = a.getHostAddress().split("%")[0];
                }
            }
            if (found.equals("127.0.0.1") && v6 != null) found = v6;
        } catch (Exception ignored) { }
        localIpCache = found;
        return found;
    }

    static byte[] parseIPv4(String s) {
        String[] p = s.split("\\.", -1);
        if (p.length != 4) return null;
        byte[] r = new byte[4];
        for (int i = 0; i < 4; i++) {
            if (p[i].isEmpty() || p[i].length() > 3) return null;
            int v = 0;
            for (int j = 0; j < p[i].length(); j++) {
                char c = p[i].charAt(j);
                if (c < '0' || c > '9') return null;
                v = v * 10 + (c - '0');
            }
            if (v > 255) return null;
            r[i] = (byte) v;
        }
        return r;
    }
}
