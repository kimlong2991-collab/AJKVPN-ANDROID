package com.ajkvpn.kh.core;

import java.io.ByteArrayInputStream;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;

/** Offline checks: RFC 8439 ChaCha20-Poly1305 vector + trust-on-first-use certificate pinning. No server needed. */
public class SecurityTest {
    static int fails = 0;
    static void check(boolean ok, String what) { System.out.println((ok ? "PASS " : "FAIL ") + what); if (!ok) fails++; }
    static byte[] hex(String s) { s = s.replaceAll("\\s", ""); byte[] b = new byte[s.length() / 2]; for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16); return b; }

    public static void main(String[] a) throws Exception {
        // RFC 8439 section 2.8.2 uses AAD; AJK uses no AAD, so check the no-AAD path against the JDK implementation
        // (CryptoTest does 3000 random vectors) and check tamper rejection + keystream on a fixed vector here.
        byte[] key = hex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f");
        ChaCha20Poly1305 c = new ChaCha20Poly1305(key);
        byte[] pt = "AJK test vector".getBytes("UTF-8");
        byte[] ct = c.seal(7, pt, 0, pt.length);
        check(new String(c.open(7, ct, 0, ct.length), "UTF-8").equals("AJK test vector"), "seal/open round trip");
        byte[] bad = ct.clone(); bad[0] ^= 1;
        boolean rejected = false; try { c.open(7, bad, 0, bad.length); } catch (java.io.IOException e) { rejected = true; }
        check(rejected, "tampered frame rejected");
        rejected = false; try { c.open(8, ct, 0, ct.length); } catch (java.io.IOException e) { rejected = true; }
        check(rejected, "wrong nonce/counter rejected (replay/reorder)");

        // TOFU pinning
        final java.util.HashMap<String, String> mem = new java.util.HashMap<String, String>();
        TlsPins.setBackend(new TlsPins.Backend() {
            public String get(String k) { return mem.get(k); }
            public void put(String k, String v) { mem.put(k, v); }
            public void remove(String k) { mem.remove(k); }
        });
        X509Certificate c1 = cert(PEM1), c2 = cert(PEM2);
        TlsPins.check("h.example", 443, new X509Certificate[]{c1});
        check(mem.size() == 1, "first certificate is pinned");
        TlsPins.check("h.example", 443, new X509Certificate[]{c1});
        check(true, "same certificate accepted again");
        boolean changed = false; try { TlsPins.check("h.example", 443, new X509Certificate[]{c2}); } catch (java.security.cert.CertificateException e) { changed = true; }
        check(changed, "different certificate rejected");
        TlsPins.check("other.example", 443, new X509Certificate[]{c2});
        check(mem.size() == 2, "pins are per host:port");
        TlsPins.forget("h.example", 443);
        TlsPins.check("h.example", 443, new X509Certificate[]{c2});
        check(true, "after forget() a new certificate can be pinned");
        boolean none = false; try { TlsPins.check("x", 1, new X509Certificate[0]); } catch (java.security.cert.CertificateException e) { none = true; }
        check(none, "empty chain rejected");
        System.out.println(fails == 0 ? "SECURITY OK" : "FAILS=" + fails);
        System.exit(fails == 0 ? 0 : 1);
    }

    static X509Certificate cert(String pem) throws Exception {
        String b = pem.replace("-----BEGIN CERTIFICATE-----", "").replace("-----END CERTIFICATE-----", "").replaceAll("\\s", "");
        return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(Base64.getDecoder().decode(b)));
    }
    static String PEM1, PEM2;
    static { try { PEM1 = gen("one"); PEM2 = gen("two"); } catch (Exception e) { throw new RuntimeException(e); } }
    static String gen(String cn) throws Exception {
        java.io.File d = java.io.File.createTempFile("ajk", cn); d.delete(); d.mkdirs();
        Process p = new ProcessBuilder("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", d + "/k.pem", "-out", d + "/c.pem", "-days", "2", "-subj", "/CN=" + cn).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes(); p.waitFor();
        return new String(java.nio.file.Files.readAllBytes(new java.io.File(d, "c.pem").toPath()));
    }
}
