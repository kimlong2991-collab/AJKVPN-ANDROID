package com.ajkvpn.kh.core;

import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Trust-on-first-use pinning for servers that use a self-signed certificate ("Allow self-signed certificate").
 *
 * The old behaviour accepted ANY certificate on every connection. Now the SHA-256 of the server's leaf certificate is
 * remembered the first time it is seen (per host:port) and every later connection must present the same certificate.
 * Pure Java: the app plugs persistent (encrypted) storage in with {@link #setBackend}.
 */
public final class TlsPins {
    /** Persistent storage supplied by the app. */
    public interface Backend {
        String get(String key);
        void put(String key, String fingerprint);
        void remove(String key);
    }

    private static volatile Backend backend;
    private static final ConcurrentHashMap<String, String> MEM = new ConcurrentHashMap<String, String>();

    private TlsPins() {}

    public static void setBackend(Backend b) { backend = b; }

    static String key(String host, int port) {
        return (host == null ? "" : host.toLowerCase()) + ":" + port;
    }

    static String load(String key) {
        Backend b = backend;
        String v = b != null ? b.get(key) : null;
        return v != null ? v : MEM.get(key);
    }

    static void store(String key, String fp) {
        MEM.put(key, fp);
        Backend b = backend;
        if (b != null) b.put(key, fp);
    }

    /** Forget the pinned certificate of a server (called when the server is edited or deleted). */
    public static void forget(String host, int port) {
        String k = key(host, port);
        MEM.remove(k);
        Transport.forgetPinned(k);
        Backend b = backend;
        if (b != null) b.remove(k);
    }

    public static String fingerprint(X509Certificate c) throws CertificateException {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(c.getEncoded());
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format("%02x", x & 0xff));
            return sb.toString();
        } catch (Exception e) {
            throw new CertificateException("cannot fingerprint certificate", e);
        }
    }

    /** Checks (and on first use records) the leaf certificate of host:port. */
    static void check(String host, int port, X509Certificate[] chain) throws CertificateException {
        if (chain == null || chain.length == 0) throw new CertificateException("No certificate presented");
        String fp = fingerprint(chain[0]);
        String k = key(host, port);
        String known = load(k);
        if (known == null || known.isEmpty()) {
            store(k, fp);                     // first connection: trust and remember
        } else if (!known.equalsIgnoreCase(fp)) {
            throw new CertificateException("Server certificate changed (not the one pinned on first use). "
                    + "If you replaced it on purpose, edit and save the server to reset trust.");
        }
    }
}
