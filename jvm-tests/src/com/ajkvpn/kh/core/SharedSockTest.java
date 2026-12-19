package com.ajkvpn.kh.core;

import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/** Fake AJKDNS2 server on loopback: echoes every DATA chunk back. Checks N sessions share one source port and all get their data. */
public class SharedSockTest {
    static String B32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    static byte[] unb32(String s) {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        int bits = 0, n = 0;
        for (char c : s.toUpperCase().toCharArray()) { bits = (bits << 5) | B32.indexOf(c); n += 5; if (n >= 8) { n -= 8; o.write((bits >> n) & 0xff); } }
        return o.toByteArray();
    }
    public static void main(String[] a) throws Exception {
        final DatagramSocket srv = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        final Set<Integer> ports = ConcurrentHashMap.newKeySet();
        final Map<String, Integer> txSeq = new ConcurrentHashMap<String, Integer>();
        Thread st = new Thread(() -> {
            byte[] buf = new byte[4096];
            try { while (true) {
                DatagramPacket dp = new DatagramPacket(buf, buf.length); srv.receive(dp);
                ports.add(dp.getPort());
                byte[] q = Arrays.copyOf(buf, dp.getLength());
                // qname labels
                int off = 12; StringBuilder b = new StringBuilder(); List<String> labels = new ArrayList<String>();
                while (q[off] != 0) { int n = q[off] & 0xff; labels.add(new String(q, off + 1, n)); off += 1 + n; }
                int qEnd = off + 1 + 4;
                String data = String.join("", labels.subList(0, labels.size() - 3));
                byte[] raw = unb32(data);
                byte[] sid = Arrays.copyOf(raw, 4);
                long seq = ((raw[4]&0xffL)<<24)|((raw[5]&0xffL)<<16)|((raw[6]&0xffL)<<8)|(raw[7]&0xffL);
                int flags = raw[12] & 0xff;
                byte[] pay = Arrays.copyOfRange(raw, 13, raw.length);
                byte[] out;
                String key = Arrays.toString(sid);
                if ((flags & 1) != 0) {
                    int ts = txSeq.merge(key, 1, Integer::sum) - 1;
                    out = new byte[13 + pay.length];
                    System.arraycopy(sid, 0, out, 0, 4);
                    long ack = seq + 1;
                    out[4]=(byte)(ts>>>24);out[5]=(byte)(ts>>>16);out[6]=(byte)(ts>>>8);out[7]=(byte)ts;
                    out[8]=(byte)(ack>>>24);out[9]=(byte)(ack>>>16);out[10]=(byte)(ack>>>8);out[11]=(byte)ack;
                    out[12] = 3; System.arraycopy(pay, 0, out, 13, pay.length);
                } else {
                    out = new byte[13]; System.arraycopy(sid, 0, out, 0, 4); out[12] = 2;
                    long ack = seq; out[8]=(byte)(ack>>>24);out[9]=(byte)(ack>>>16);out[10]=(byte)(ack>>>8);out[11]=(byte)ack;
                }
                byte[] txt = Base64.getEncoder().encode(out);
                java.io.ByteArrayOutputStream r = new java.io.ByteArrayOutputStream();
                r.write(q, 0, 2); r.write(0x84); r.write(0x00); r.write(0); r.write(1); r.write(0); r.write(1); r.write(0); r.write(0); r.write(0); r.write(0);
                r.write(q, 12, qEnd - 12);
                r.write(0xc0); r.write(0x0c); r.write(0); r.write(16); r.write(0); r.write(1); r.write(0);r.write(0);r.write(0);r.write(0);
                int rdlen = txt.length + (txt.length + 254) / 255;
                r.write(rdlen >> 8); r.write(rdlen & 0xff);
                for (int i = 0; i < txt.length; i += 255) { int n = Math.min(255, txt.length - i); r.write(n); r.write(txt, i, n); }
                byte[] resp = r.toByteArray();
                srv.send(new DatagramPacket(resp, resp.length, dp.getSocketAddress()));
            } } catch (Exception e) { }
        });
        st.setDaemon(true); st.start();

        final int N = 8;
        final Profile p = Profile.parse("ajk://SECRET@127.0.0.1:" + srv.getLocalPort() + "?type=dns2&security=none&path=%2Fajk&dns_type=txt&host=abc12#t");
        List<DnsStream> ss = new ArrayList<DnsStream>();
        for (int i = 0; i < N; i++) ss.add(new DnsStream(p));
        int ok = 0;
        for (int i = 0; i < N; i++) {
            byte[] msg = ("hello-session-" + i + "-").getBytes();
            ss.get(i).write(msg, 0, msg.length);
        }
        for (int i = 0; i < N; i++) {
            byte[] msg = ("hello-session-" + i + "-").getBytes();
            byte[] got = new byte[msg.length];
            ss.get(i).readFully(got, 0, got.length);
            if (Arrays.equals(msg, got)) ok++;
        }
        System.out.println((ok == N ? "PASS" : "FAIL") + " " + ok + "/" + N + " sessions got their own data back");
        System.out.println((ports.size() == 1 ? "PASS" : "FAIL") + " server saw " + ports.size() + " source port(s) for " + N + " sessions");
        for (DnsStream s : ss) s.close();
        Thread.sleep(200);
        DnsStream again = new DnsStream(p);
        byte[] m = "after-close".getBytes(); again.write(m, 0, m.length);
        byte[] g = new byte[m.length]; again.readFully(g, 0, g.length);
        System.out.println((Arrays.equals(m, g) ? "PASS" : "FAIL") + " new session works after all others closed (fresh socket)");
        again.close();
        System.exit(0);
    }
}
