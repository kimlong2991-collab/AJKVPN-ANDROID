package com.ajkvpn.kh.core;

import java.io.IOException;

/**
 * ChaCha20-Poly1305 AEAD (RFC 8439) with associated data and an explicit 12-byte nonce, for the VayDNS Noise transport.
 *
 * Replaces the previous BigInteger Poly1305 (one allocation-heavy modular multiplication per 16 bytes) and the
 * array-per-block ChaCha20: every 4 KB Noise message of a download went through them on a single thread, which capped
 * the whole tunnel at roughly 20 Mbit/s on a phone.  This version is plain int/long arithmetic (poly1305-donna, 26-bit
 * limbs), no per-block allocation, and works on every Android version.  Output is bit-identical to RFC 8439.
 */
final class FastChaPoly {
    private FastChaPoly() { }

    static final int TAG = 16;

    // ---------------------------------------------------------------------------------------------------- helpers
    private static int le32(byte[] b, int o) {
        return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8 | (b[o + 2] & 0xff) << 16 | (b[o + 3] & 0xff) << 24;
    }

    private static long le32l(byte[] b, int o) { return le32(b, o) & 0xffffffffL; }

    private static void put32(byte[] b, int o, int v) {
        b[o] = (byte) v; b[o + 1] = (byte) (v >>> 8); b[o + 2] = (byte) (v >>> 16); b[o + 3] = (byte) (v >>> 24);
    }

    // ---------------------------------------------------------------------------------------------------- ChaCha20
    /** Key stream block for [counter] written to out[0..64). [s] is the 16-word state with the counter slot at 12. */
    private static void block(int[] s, int counter, byte[] out, int outOff) {
        int x0 = s[0], x1 = s[1], x2 = s[2], x3 = s[3], x4 = s[4], x5 = s[5], x6 = s[6], x7 = s[7];
        int x8 = s[8], x9 = s[9], x10 = s[10], x11 = s[11], x12 = counter, x13 = s[13], x14 = s[14], x15 = s[15];
        for (int i = 0; i < 10; i++) {
            x0 += x4; x12 ^= x0; x12 = (x12 << 16) | (x12 >>> 16);
            x8 += x12; x4 ^= x8; x4 = (x4 << 12) | (x4 >>> 20);
            x0 += x4; x12 ^= x0; x12 = (x12 << 8) | (x12 >>> 24);
            x8 += x12; x4 ^= x8; x4 = (x4 << 7) | (x4 >>> 25);

            x1 += x5; x13 ^= x1; x13 = (x13 << 16) | (x13 >>> 16);
            x9 += x13; x5 ^= x9; x5 = (x5 << 12) | (x5 >>> 20);
            x1 += x5; x13 ^= x1; x13 = (x13 << 8) | (x13 >>> 24);
            x9 += x13; x5 ^= x9; x5 = (x5 << 7) | (x5 >>> 25);

            x2 += x6; x14 ^= x2; x14 = (x14 << 16) | (x14 >>> 16);
            x10 += x14; x6 ^= x10; x6 = (x6 << 12) | (x6 >>> 20);
            x2 += x6; x14 ^= x2; x14 = (x14 << 8) | (x14 >>> 24);
            x10 += x14; x6 ^= x10; x6 = (x6 << 7) | (x6 >>> 25);

            x3 += x7; x15 ^= x3; x15 = (x15 << 16) | (x15 >>> 16);
            x11 += x15; x7 ^= x11; x7 = (x7 << 12) | (x7 >>> 20);
            x3 += x7; x15 ^= x3; x15 = (x15 << 8) | (x15 >>> 24);
            x11 += x15; x7 ^= x11; x7 = (x7 << 7) | (x7 >>> 25);

            x0 += x5; x15 ^= x0; x15 = (x15 << 16) | (x15 >>> 16);
            x10 += x15; x5 ^= x10; x5 = (x5 << 12) | (x5 >>> 20);
            x0 += x5; x15 ^= x0; x15 = (x15 << 8) | (x15 >>> 24);
            x10 += x15; x5 ^= x10; x5 = (x5 << 7) | (x5 >>> 25);

            x1 += x6; x12 ^= x1; x12 = (x12 << 16) | (x12 >>> 16);
            x11 += x12; x6 ^= x11; x6 = (x6 << 12) | (x6 >>> 20);
            x1 += x6; x12 ^= x1; x12 = (x12 << 8) | (x12 >>> 24);
            x11 += x12; x6 ^= x11; x6 = (x6 << 7) | (x6 >>> 25);

            x2 += x7; x13 ^= x2; x13 = (x13 << 16) | (x13 >>> 16);
            x8 += x13; x7 ^= x8; x7 = (x7 << 12) | (x7 >>> 20);
            x2 += x7; x13 ^= x2; x13 = (x13 << 8) | (x13 >>> 24);
            x8 += x13; x7 ^= x8; x7 = (x7 << 7) | (x7 >>> 25);

            x3 += x4; x14 ^= x3; x14 = (x14 << 16) | (x14 >>> 16);
            x9 += x14; x4 ^= x9; x4 = (x4 << 12) | (x4 >>> 20);
            x3 += x4; x14 ^= x3; x14 = (x14 << 8) | (x14 >>> 24);
            x9 += x14; x4 ^= x9; x4 = (x4 << 7) | (x4 >>> 25);
        }
        put32(out, outOff, x0 + s[0]);        put32(out, outOff + 4, x1 + s[1]);
        put32(out, outOff + 8, x2 + s[2]);    put32(out, outOff + 12, x3 + s[3]);
        put32(out, outOff + 16, x4 + s[4]);   put32(out, outOff + 20, x5 + s[5]);
        put32(out, outOff + 24, x6 + s[6]);   put32(out, outOff + 28, x7 + s[7]);
        put32(out, outOff + 32, x8 + s[8]);   put32(out, outOff + 36, x9 + s[9]);
        put32(out, outOff + 40, x10 + s[10]); put32(out, outOff + 44, x11 + s[11]);
        put32(out, outOff + 48, x12 + counter); put32(out, outOff + 52, x13 + s[13]);
        put32(out, outOff + 56, x14 + s[14]); put32(out, outOff + 60, x15 + s[15]);
    }

    private static int[] state(byte[] key, byte[] nonce) {
        int[] s = new int[16];
        s[0] = 0x61707865; s[1] = 0x3320646e; s[2] = 0x79622d32; s[3] = 0x6b206574;
        for (int i = 0; i < 8; i++) s[4 + i] = le32(key, i * 4);
        s[12] = 0;
        s[13] = le32(nonce, 0); s[14] = le32(nonce, 4); s[15] = le32(nonce, 8);
        return s;
    }

    /** XORs [len] bytes of in[inOff..] with the key stream starting at block 1. */
    private static void xor(int[] s, byte[] in, int inOff, byte[] out, int outOff, int len) {
        byte[] ks = new byte[64];
        int ctr = 1;
        int done = 0;
        while (done < len) {
            block(s, ctr++, ks, 0);
            int n = Math.min(64, len - done);
            if (n == 64) {
                for (int i = 0; i < 64; i += 4) {
                    int a = le32(in, inOff + done + i) ^ le32(ks, i);
                    put32(out, outOff + done + i, a);
                }
            } else {
                for (int i = 0; i < n; i++) out[outOff + done + i] = (byte) (in[inOff + done + i] ^ ks[i]);
            }
            done += n;
        }
    }

    // ---------------------------------------------------------------------------------------------------- Poly1305
    /** Streaming Poly1305 (26-bit limbs) fed with 16-byte blocks that all carry the 2^128 bit (AEAD construction). */
    private static final class Poly {
        private final long r0, r1, r2, r3, r4, s1, s2, s3, s4;
        private long h0, h1, h2, h3, h4;
        private final byte[] pad = new byte[16];

        Poly(byte[] k) {
            r0 = le32l(k, 0) & 0x3ffffffL;
            r1 = (le32l(k, 3) >>> 2) & 0x3ffff03L;
            r2 = (le32l(k, 6) >>> 4) & 0x3ffc0ffL;
            r3 = (le32l(k, 9) >>> 6) & 0x3f03fffL;
            r4 = (le32l(k, 12) >>> 8) & 0x00fffffL;
            s1 = r1 * 5; s2 = r2 * 5; s3 = r3 * 5; s4 = r4 * 5;
        }

        private void blocks(byte[] m, int off, int len) {
            long h0 = this.h0, h1 = this.h1, h2 = this.h2, h3 = this.h3, h4 = this.h4;
            final long r0 = this.r0, r1 = this.r1, r2 = this.r2, r3 = this.r3, r4 = this.r4;
            final long s1 = this.s1, s2 = this.s2, s3 = this.s3, s4 = this.s4;
            for (int end = off + len; off < end; off += 16) {
                h0 += le32l(m, off) & 0x3ffffffL;
                h1 += (le32l(m, off + 3) >>> 2) & 0x3ffffffL;
                h2 += (le32l(m, off + 6) >>> 4) & 0x3ffffffL;
                h3 += (le32l(m, off + 9) >>> 6) & 0x3ffffffL;
                h4 += (le32l(m, off + 12) >>> 8) | (1L << 24);

                long d0 = h0 * r0 + h1 * s4 + h2 * s3 + h3 * s2 + h4 * s1;
                long d1 = h0 * r1 + h1 * r0 + h2 * s4 + h3 * s3 + h4 * s2;
                long d2 = h0 * r2 + h1 * r1 + h2 * r0 + h3 * s4 + h4 * s3;
                long d3 = h0 * r3 + h1 * r2 + h2 * r1 + h3 * r0 + h4 * s4;
                long d4 = h0 * r4 + h1 * r3 + h2 * r2 + h3 * r1 + h4 * r0;
                long c;
                c = d0 >>> 26; h0 = d0 & 0x3ffffffL; d1 += c;
                c = d1 >>> 26; h1 = d1 & 0x3ffffffL; d2 += c;
                c = d2 >>> 26; h2 = d2 & 0x3ffffffL; d3 += c;
                c = d3 >>> 26; h3 = d3 & 0x3ffffffL; d4 += c;
                c = d4 >>> 26; h4 = d4 & 0x3ffffffL;
                h0 += c * 5; c = h0 >>> 26; h0 &= 0x3ffffffL; h1 += c;
            }
            this.h0 = h0; this.h1 = h1; this.h2 = h2; this.h3 = h3; this.h4 = h4;
        }

        /** Feeds [len] bytes zero-padded to a multiple of 16. */
        void update(byte[] m, int off, int len) {
            int full = len & ~15;
            if (full > 0) blocks(m, off, full);
            int rem = len - full;
            if (rem > 0) {
                java.util.Arrays.fill(pad, (byte) 0);
                System.arraycopy(m, off + full, pad, 0, rem);
                blocks(pad, 0, 16);
            }
        }

        /** Final block of the AEAD construction: len(aad) || len(ciphertext), 8 bytes little-endian each. */
        void lengths(long aadLen, long ctLen) {
            for (int i = 0; i < 8; i++) { pad[i] = (byte) (aadLen >>> (8 * i)); pad[8 + i] = (byte) (ctLen >>> (8 * i)); }
            blocks(pad, 0, 16);
        }

        void finish(byte[] k, byte[] out, int outOff) {
            long h0 = this.h0, h1 = this.h1, h2 = this.h2, h3 = this.h3, h4 = this.h4, c;
            c = h1 >>> 26; h1 &= 0x3ffffffL; h2 += c;
            c = h2 >>> 26; h2 &= 0x3ffffffL; h3 += c;
            c = h3 >>> 26; h3 &= 0x3ffffffL; h4 += c;
            c = h4 >>> 26; h4 &= 0x3ffffffL; h0 += c * 5;
            c = h0 >>> 26; h0 &= 0x3ffffffL; h1 += c;

            long g0 = h0 + 5; c = g0 >>> 26; g0 &= 0x3ffffffL;
            long g1 = h1 + c; c = g1 >>> 26; g1 &= 0x3ffffffL;
            long g2 = h2 + c; c = g2 >>> 26; g2 &= 0x3ffffffL;
            long g3 = h3 + c; c = g3 >>> 26; g3 &= 0x3ffffffL;
            long g4 = h4 + c - (1L << 26);

            long mask = (g4 >>> 63) - 1;           // all ones when h >= p
            g0 &= mask; g1 &= mask; g2 &= mask; g3 &= mask; g4 &= mask;
            mask = ~mask;
            h0 = (h0 & mask) | g0; h1 = (h1 & mask) | g1; h2 = (h2 & mask) | g2;
            h3 = (h3 & mask) | g3; h4 = (h4 & mask) | g4;

            h0 = (h0 | (h1 << 26)) & 0xffffffffL;
            h1 = ((h1 >>> 6) | (h2 << 20)) & 0xffffffffL;
            h2 = ((h2 >>> 12) | (h3 << 14)) & 0xffffffffL;
            h3 = ((h3 >>> 18) | (h4 << 8)) & 0xffffffffL;

            long f;
            f = h0 + le32l(k, 16); h0 = f & 0xffffffffL;
            f = h1 + le32l(k, 20) + (f >>> 32); h1 = f & 0xffffffffL;
            f = h2 + le32l(k, 24) + (f >>> 32); h2 = f & 0xffffffffL;
            f = h3 + le32l(k, 28) + (f >>> 32); h3 = f & 0xffffffffL;
            put32(out, outOff, (int) h0); put32(out, outOff + 4, (int) h1);
            put32(out, outOff + 8, (int) h2); put32(out, outOff + 12, (int) h3);
        }
    }

    private static void mac(byte[] otk, byte[] aad, byte[] ct, int ctOff, int ctLen, byte[] tag) {
        Poly p = new Poly(otk);
        p.update(aad, 0, aad.length);
        p.update(ct, ctOff, ctLen);
        p.lengths(aad.length, ctLen);
        p.finish(otk, tag, 0);
    }

    // ---------------------------------------------------------------------------------------------------- AEAD
    /** Returns ciphertext || 16-byte tag. */
    /**
     * Plain ChaCha20 (no tag): XORs buf[off..off+len) in place with the key stream starting at block 0. Used to mask
     * the datagrams of the UDP transport (same as chacha20_xor(key, 0, nonce, ..) on the server, rpanel udpt.rs).
     */
    static void xor0(byte[] key, byte[] nonce, byte[] buf, int off, int len) {
        int[] s = state(key, nonce);
        byte[] ks = new byte[64];
        int ctr = 0;
        int done = 0;
        while (done < len) {
            block(s, ctr++, ks, 0);
            int n = Math.min(64, len - done);
            for (int i = 0; i < n; i++) buf[off + done + i] ^= ks[i];
            done += n;
        }
    }

    static byte[] seal(byte[] key, byte[] nonce, byte[] aad, byte[] pt) {
        int[] s = state(key, nonce);
        byte[] otk = new byte[64];
        block(s, 0, otk, 0);
        byte[] out = new byte[pt.length + TAG];
        xor(s, pt, 0, out, 0, pt.length);
        byte[] tag = new byte[16];
        mac(otk, aad, out, 0, pt.length, tag);
        System.arraycopy(tag, 0, out, pt.length, TAG);
        return out;
    }

    /** Input is ciphertext || tag; throws IOException when authentication fails. */
    static byte[] open(byte[] key, byte[] nonce, byte[] aad, byte[] ctTag) throws IOException {
        if (ctTag.length < TAG) throw new IOException("noise: short message");
        int n = ctTag.length - TAG;
        int[] s = state(key, nonce);
        byte[] otk = new byte[64];
        block(s, 0, otk, 0);
        byte[] tag = new byte[16];
        mac(otk, aad, ctTag, 0, n, tag);
        int diff = 0;
        for (int i = 0; i < TAG; i++) diff |= tag[i] ^ ctTag[n + i];
        if (diff != 0) throw new IOException("noise: decrypt failed");
        byte[] pt = new byte[n];
        xor(s, ctTag, 0, pt, 0, n);
        return pt;
    }
}
