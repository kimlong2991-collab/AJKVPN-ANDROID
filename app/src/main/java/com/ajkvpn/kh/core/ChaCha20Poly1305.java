package com.ajkvpn.kh.core;

import java.io.IOException;

/**
 * ChaCha20-Poly1305 AEAD (RFC 8439), no AAD, 12-byte nonce built from a 64-bit
 * little-endian counter (exactly what the AJK wire protocol uses).
 *
 * Speed: every byte of every AJK transport (ws / xhttp / grpc / httpupgrade / dns / dns2 / mux) goes through here, so this
 * was the CPU ceiling of the whole tunnel. The old pure-Java code allocated an int[16] + a clone for every 64 bytes and
 * capped a phone core somewhere around 60-120 Mbit/s. Now:
 *   1. the platform's native AEAD (Conscrypt / BoringSSL on Android 9+, ARMv8 NEON) is used when it is there, after a
 *      self-test against the pure-Java result (so a broken provider can never corrupt the stream);
 *   2. otherwise the allocation-free {@link FastChaPoly} (also used by VayDNS).
 * The bytes on the wire are identical to before: old servers / clients are unaffected.
 */
final class ChaCha20Poly1305 {
    static final int TAG = 16;
    private static final byte[] NO_AAD = new byte[0];

    private final byte[] key;
    private final byte[] nonce = new byte[12];
    /** Native cipher (null = pure Java). One instance per direction: AjkChannel uses tx under its lock and rx on one thread. */
    private final javax.crypto.Cipher jce;
    private final javax.crypto.spec.SecretKeySpec jceKey;

    ChaCha20Poly1305(byte[] k) {
        if (k.length != 32) throw new IllegalArgumentException("key must be 32 bytes");
        this.key = k.clone();
        javax.crypto.Cipher c = null;
        javax.crypto.spec.SecretKeySpec ks = null;
        String alg = Native.ALG;
        if (alg != null) {
            try {
                c = javax.crypto.Cipher.getInstance(alg);
                ks = new javax.crypto.spec.SecretKeySpec(this.key, "ChaCha20");
            } catch (Exception e) { c = null; ks = null; }
        }
        this.jce = c;
        this.jceKey = ks;
    }

    private byte[] nonceFor(long counter) {
        for (int i = 0; i < 8; i++) nonce[i] = (byte) (counter >>> (8 * i));
        nonce[8] = nonce[9] = nonce[10] = nonce[11] = 0;
        return nonce;
    }

    /** Returns ciphertext || tag. */
    byte[] seal(long counter, byte[] in, int off, int len) {
        byte[] n = nonceFor(counter);
        if (jce != null) {
            try {
                jce.init(javax.crypto.Cipher.ENCRYPT_MODE, jceKey, new javax.crypto.spec.IvParameterSpec(n));
                return jce.doFinal(in, off, len);
            } catch (Exception ignored) {
                // fall through to the pure-Java code for this message (identical output)
            }
        }
        byte[] pt = (off == 0 && len == in.length) ? in : java.util.Arrays.copyOfRange(in, off, off + len);
        return FastChaPoly.seal(key, n, NO_AAD, pt);
    }

    /** Input is ciphertext || tag. Throws IOException on authentication failure. */
    byte[] open(long counter, byte[] in, int off, int len) throws IOException {
        if (len < TAG) throw new IOException("short frame");
        byte[] n = nonceFor(counter);
        if (jce != null) {
            try {
                jce.init(javax.crypto.Cipher.DECRYPT_MODE, jceKey, new javax.crypto.spec.IvParameterSpec(n));
                return jce.doFinal(in, off, len);
            } catch (javax.crypto.AEADBadTagException e) {
                throw new IOException("bad frame (authentication failed)");
            } catch (Exception ignored) {
                // provider trouble: pure Java below
            }
        }
        byte[] ct = (off == 0 && len == in.length) ? in : java.util.Arrays.copyOfRange(in, off, off + len);
        try {
            return FastChaPoly.open(key, n, NO_AAD, ct);
        } catch (IOException e) {
            throw new IOException("bad frame (authentication failed)");
        }
    }

    /** Picks the native AEAD once, and only if it matches the pure-Java output bit for bit. */
    static final class Native {
        static final String ALG = pick();

        private static String pick() {
            String[] names = {"ChaCha20/Poly1305/NoPadding", "ChaCha20-Poly1305"};
            byte[] k = new byte[32];
            for (int i = 0; i < 32; i++) k[i] = (byte) (i * 7 + 1);
            byte[] n = new byte[12];
            n[0] = 5; n[1] = 1;
            byte[] pt = new byte[1000];
            for (int i = 0; i < pt.length; i++) pt[i] = (byte) (i * 13);
            byte[] want = FastChaPoly.seal(k, n, NO_AAD, pt);
            for (String a : names) {
                try {
                    javax.crypto.Cipher c = javax.crypto.Cipher.getInstance(a);
                    javax.crypto.spec.SecretKeySpec ks = new javax.crypto.spec.SecretKeySpec(k, "ChaCha20");
                    c.init(javax.crypto.Cipher.ENCRYPT_MODE, ks, new javax.crypto.spec.IvParameterSpec(n));
                    byte[] got = c.doFinal(pt);
                    if (!java.util.Arrays.equals(got, want)) continue;
                    c.init(javax.crypto.Cipher.DECRYPT_MODE, ks, new javax.crypto.spec.IvParameterSpec(n));
                    if (!java.util.Arrays.equals(c.doFinal(got), pt)) continue;
                    // a second encrypt with a NEW nonce on the same object must work (some providers refuse re-init)
                    n[0] = 6;
                    c.init(javax.crypto.Cipher.ENCRYPT_MODE, ks, new javax.crypto.spec.IvParameterSpec(n));
                    if (!java.util.Arrays.equals(c.doFinal(pt), FastChaPoly.seal(k, n, NO_AAD, pt))) continue;
                    return a;
                } catch (Throwable ignored) { }
            }
            return null;
        }
    }
}
