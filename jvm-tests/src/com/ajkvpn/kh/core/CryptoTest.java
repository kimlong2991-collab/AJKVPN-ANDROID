package com.ajkvpn.kh.core;
import javax.crypto.Cipher;
import javax.crypto.spec.*;
import java.util.*;
public class CryptoTest {
  public static void main(String[] a) throws Exception {
    Random rnd = new Random(1);
    int fails = 0;
    for (int t = 0; t < 3000; t++) {
      byte[] key = new byte[32]; rnd.nextBytes(key);
      int len = t < 200 ? t : rnd.nextInt(20000);
      byte[] data = new byte[len]; rnd.nextBytes(data);
      long ctr = t % 3 == 0 ? rnd.nextLong() >>> 1 : t;
      byte[] nonce = new byte[12];
      for (int i = 0; i < 8; i++) nonce[i] = (byte)(ctr >>> (8*i));
      Cipher c = Cipher.getInstance("ChaCha20-Poly1305");
      c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key,"ChaCha20"), new IvParameterSpec(nonce));
      byte[] ref = c.doFinal(data);
      ChaCha20Poly1305 mine = new ChaCha20Poly1305(key);
      byte[] got = mine.seal(ctr, data, 0, len);
      if (!Arrays.equals(ref, got)) { fails++; System.out.println("SEAL MISMATCH len="+len); }
      byte[] back = mine.open(ctr, ref, 0, ref.length);
      if (!Arrays.equals(back, data)) { fails++; System.out.println("OPEN MISMATCH len="+len); }
      if (len > 0) { ref[0] ^= 1; try { mine.open(ctr, ref, 0, ref.length); fails++; System.out.println("TAMPER NOT DETECTED"); } catch (java.io.IOException e) {} }
    }
    System.out.println(fails == 0 ? "CRYPTO OK (3000 vectors vs JDK)" : "FAILS=" + fails);
  }
}
