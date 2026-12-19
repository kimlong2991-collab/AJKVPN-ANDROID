package com.ajkvpn.kh.core;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Per-device key for "L2" locked links (ajk://L2.…), so a seller needs NO key from the app and the app needs no rebuild.
 *
 * The app owns one P-256 key pair (private part never leaves the device). It sends the PUBLIC part to the subscription URL
 * (header x-pubkey, or {pubkey} in the URL). The seller's script encrypts every link to that public key (ECDH + HKDF-SHA256 +
 * AES-256-GCM); only this install can read it, the user (or anyone who gets the subscription text) cannot.
 *
 * Link:  ajk://L2.<base64url( ephemeralPublicKey X.509 DER [91 bytes] | nonce[12] | AES-GCM ciphertext + 16 byte tag )>
 * Key  = HKDF-SHA256( ikm = ECDH shared secret [32], salt = none, info = "AJK-L2", 32 bytes );  AAD = "AJK-L2".
 */
public final class DeviceKey {
    public static final String PREFIX = "L2.";
    private static final byte[] INFO = "AJK-L2".getBytes(StandardCharsets.UTF_8);
    private static final int SPKI_LEN = 91;                    // X.509 DER of an uncompressed P-256 public key

    private static volatile PrivateKey priv;
    private static volatile byte[] pubDer = new byte[0];

    private DeviceKey() {}

    /** Make a new key pair; returns {privatePkcs8Base64Url, publicX509Base64Url}. */
    public static synchronized String[] generate() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair kp = g.generateKeyPair();
            priv = kp.getPrivate();
            pubDer = kp.getPublic().getEncoded();
            return new String[] { Profile.b64uEncode(priv.getEncoded()), Profile.b64uEncode(pubDer) };
        } catch (Exception e) {
            throw new IllegalStateException("cannot make device key: " + e.getMessage());
        }
    }

    /** Load a saved key pair. Returns false when it cannot be read (the caller then calls [generate]). */
    public static synchronized boolean load(String privB64u, String pubB64u) {
        try {
            if (privB64u == null || pubB64u == null || privB64u.isEmpty() || pubB64u.isEmpty()) return false;
            PrivateKey k = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(Profile.b64uDecode(privB64u)));
            byte[] pub = Profile.b64uDecode(pubB64u);
            if (pub.length != SPKI_LEN) return false;
            priv = k;
            pubDer = pub;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Public key, base64url (sent to the subscription URL). Empty until [load] / [generate] ran. */
    public static String publicKey() { return Profile.b64uEncode(pubDer); }

    private static byte[] hmac(byte[] key, byte[] data) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key, "HmacSHA256"));
        return m.doFinal(data);
    }

    /** HKDF-SHA256, empty salt, one 32 byte block. */
    private static byte[] hkdf(byte[] ikm) throws Exception {
        byte[] prk = hmac(new byte[32], ikm);
        byte[] t = new byte[INFO.length + 1];
        System.arraycopy(INFO, 0, t, 0, INFO.length);
        t[INFO.length] = 1;
        return hmac(prk, t);
    }

    /** Decrypt the blob after "ajk://L2." (already base64url-decoded) with this device's private key. */
    public static String decrypt(byte[] all) throws Exception {
        PrivateKey p = priv;
        if (p == null) throw new IllegalStateException("no device key");
        if (all.length < SPKI_LEN + 12 + 16) throw new IllegalArgumentException("Locked link is damaged");
        byte[] spki = new byte[SPKI_LEN];
        System.arraycopy(all, 0, spki, 0, SPKI_LEN);
        PublicKey eph = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(spki));
        if (!(eph instanceof java.security.interfaces.ECPublicKey)
                || ((java.security.interfaces.ECPublicKey) eph).getParams().getCurve().getField().getFieldSize() != 256) {
            throw new IllegalArgumentException("Locked link is damaged");
        }
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(p);
        ka.doPhase(eph, true);
        byte[] key = hkdf(ka.generateSecret());
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, all, SPKI_LEN, 12));
        c.updateAAD(INFO);
        int off = SPKI_LEN + 12;
        return new String(c.doFinal(all, off, all.length - off), StandardCharsets.UTF_8);
    }
}
