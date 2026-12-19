package com.ajkvpn.kh.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** Computes "all IPv4 except these ranges" as a minimal CIDR list (VpnService.Builder has no excludeRoute before API 33). */
public final class Routes {
    public static final class Cidr {
        public final String address;
        public final int prefix;
        Cidr(long ip, int prefix) {
            this.address = ((ip >> 24) & 255) + "." + ((ip >> 16) & 255) + "." + ((ip >> 8) & 255) + "." + (ip & 255);
            this.prefix = prefix;
        }
        @Override public String toString() { return address + "/" + prefix; }
    }

    /** Private, loopback, link-local, multicast and reserved space: reachable directly, never through the tunnel. */
    public static final String[] LAN = {
            "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "127.0.0.0/8", "224.0.0.0/3"
    };

    public static List<Cidr> ipv4Except(String[] excluded) {
        long[][] ex = new long[excluded.length][2];
        for (int i = 0; i < excluded.length; i++) {
            String[] p = excluded[i].split("/");
            long ip = parse(p[0]);
            int bits = Integer.parseInt(p[1]);
            long size = 1L << (32 - bits);
            long start = ip & ~(size - 1);
            ex[i][0] = start;
            ex[i][1] = start + size - 1;
        }
        Arrays.sort(ex, new Comparator<long[]>() {
            public int compare(long[] a, long[] b) { return a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0; }
        });
        List<Cidr> out = new ArrayList<Cidr>();
        long cursor = 0;
        for (long[] r : ex) {
            if (r[0] > cursor) range(cursor, r[0] - 1, out);
            if (r[1] + 1 > cursor) cursor = r[1] + 1;
        }
        if (cursor <= 0xffffffffL) range(cursor, 0xffffffffL, out);
        return Collections.unmodifiableList(out);
    }

    private static void range(long start, long end, List<Cidr> out) {
        while (start <= end) {
            int maxAlign = start == 0 ? 32 : Long.numberOfTrailingZeros(start);
            int maxLen = 63 - Long.numberOfLeadingZeros(end - start + 1);
            int bits = Math.min(maxAlign, maxLen);
            out.add(new Cidr(start, 32 - bits));
            start += 1L << bits;
        }
    }

    private static long parse(String s) {
        String[] p = s.split("\\.");
        return (Long.parseLong(p[0]) << 24) | (Long.parseLong(p[1]) << 16) | (Long.parseLong(p[2]) << 8) | Long.parseLong(p[3]);
    }
}
