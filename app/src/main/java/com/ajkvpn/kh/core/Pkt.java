package com.ajkvpn.kh.core;

/** IPv4 / TCP / UDP byte helpers. */
public final class Pkt {
    public static final int TCP = 6, UDP = 17;
    public static final int FIN = 0x01, SYN = 0x02, RST = 0x04, PSH = 0x08, ACK = 0x10;

    public static int u8(byte[] b, int o) { return b[o] & 0xff; }

    public static int u16(byte[] b, int o) { return ((b[o] & 0xff) << 8) | (b[o + 1] & 0xff); }

    public static int i32(byte[] b, int o) {
        return ((b[o] & 0xff) << 24) | ((b[o + 1] & 0xff) << 16) | ((b[o + 2] & 0xff) << 8) | (b[o + 3] & 0xff);
    }

    public static void p16(byte[] b, int o, int v) { b[o] = (byte) (v >> 8); b[o + 1] = (byte) v; }

    public static void p32(byte[] b, int o, int v) {
        b[o] = (byte) (v >> 24); b[o + 1] = (byte) (v >> 16); b[o + 2] = (byte) (v >> 8); b[o + 3] = (byte) v;
    }

    /** Adds bytes to a running 32-bit one's complement sum. */
    public static int sum(int acc, byte[] b, int off, int len) {
        int i = off, end = off + len;
        while (i + 1 < end) { acc += ((b[i] & 0xff) << 8) | (b[i + 1] & 0xff); i += 2; }
        if (i < end) acc += (b[i] & 0xff) << 8;
        return acc;
    }

    public static int fold(int acc) {
        while ((acc >>> 16) != 0) acc = (acc & 0xffff) + (acc >>> 16);
        return (~acc) & 0xffff;
    }

    /** Writes a 20 byte IPv4 header (DF set, TTL 64) and its checksum at offset 0. */
    public static void ipHeader(byte[] b, int totalLen, int id, int proto, int src, int dst) {
        b[0] = 0x45; b[1] = 0;
        p16(b, 2, totalLen);
        p16(b, 4, id);
        p16(b, 6, 0x4000);
        b[8] = 64; b[9] = (byte) proto;
        b[10] = 0; b[11] = 0;
        p32(b, 12, src);
        p32(b, 16, dst);
        p16(b, 10, fold(sum(0, b, 0, 20)));
    }

    /** Transport checksum with the IPv4 pseudo header. Segment starts at offset 20. */
    public static int transportChecksum(byte[] b, int proto, int src, int dst, int segLen) {
        int acc = 0;
        acc += (src >>> 16) + (src & 0xffff);
        acc += (dst >>> 16) + (dst & 0xffff);
        acc += proto;
        acc += segLen;
        acc = sum(acc, b, 20, segLen);
        return fold(acc);
    }

    public static String ip(int a) {
        return ((a >>> 24) & 0xff) + "." + ((a >>> 16) & 0xff) + "." + ((a >>> 8) & 0xff) + "." + (a & 0xff);
    }
}
