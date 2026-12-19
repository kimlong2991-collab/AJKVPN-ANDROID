package com.ajkvpn.kh.core;

/** Tiny base64 encoder (java.util.Base64 needs API 26). */
final class B64 {
    private static final char[] T = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    static String encode(byte[] d) {
        StringBuilder sb = new StringBuilder((d.length + 2) / 3 * 4);
        for (int i = 0; i < d.length; i += 3) {
            int b0 = d[i] & 0xff;
            int b1 = i + 1 < d.length ? d[i + 1] & 0xff : 0;
            int b2 = i + 2 < d.length ? d[i + 2] & 0xff : 0;
            sb.append(T[b0 >> 2]).append(T[((b0 & 3) << 4) | (b1 >> 4)]);
            sb.append(i + 1 < d.length ? T[((b1 & 15) << 2) | (b2 >> 6)] : '=');
            sb.append(i + 2 < d.length ? T[b2 & 63] : '=');
        }
        return sb.toString();
    }
}
