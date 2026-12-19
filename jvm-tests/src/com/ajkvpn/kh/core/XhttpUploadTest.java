package com.ajkvpn.kh.core;
import java.io.*; import java.net.*; import java.util.*; import java.util.concurrent.*;
public class XhttpUploadTest {
    static final TreeMap<Long, byte[]> got = new TreeMap<Long, byte[]>();
    static final Set<Integer> postPorts = new HashSet<Integer>();
    public static void main(String[] a) throws Exception {
        final int delay = 150;
        final ServerSocket ss = new ServerSocket(0);
        Thread acc = new Thread(() -> { try { while (true) { final Socket c = ss.accept(); new Thread(() -> serve(c, delay)).start(); } } catch (IOException e) {} });
        acc.setDaemon(true); acc.start();
        Profile p = new Profile(); p.address = "127.0.0.1"; p.port = ss.getLocalPort(); p.type = Profile.TYPE_XHTTP; p.path = "/x";
        XhttpStream x = new XhttpStream(p);
        Random r = new Random(1);
        byte[] all = new byte[4 << 20]; r.nextBytes(all);
        long t0 = System.currentTimeMillis();
        for (int off = 0; off < all.length; off += 16300) x.write(all, off, Math.min(16300, all.length - off));
        x.close();
        long ms = System.currentTimeMillis() - t0;
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        long expect = 0; boolean contiguous = true;
        synchronized (got) { for (Map.Entry<Long, byte[]> e : got.entrySet()) { if (e.getKey() != expect++) contiguous = false; bo.write(e.getValue()); } }
        boolean same = Arrays.equals(bo.toByteArray(), all);
        System.out.println("upload 4 MB: " + ms + " ms, POSTs=" + got.size() + ", upload conns=" + postPorts.size() + ", contiguous seq=" + contiguous + ", bytes identical=" + same);
        System.exit(same && contiguous ? 0 : 1);
    }
    static String line(InputStream in) throws IOException { StringBuilder sb = new StringBuilder(); int c; while ((c = in.read()) >= 0) { if (c == '\n') break; if (c != '\r') sb.append((char) c); } return c < 0 && sb.length() == 0 ? null : sb.toString(); }
    static void serve(Socket c, int delay) {
        try {
            InputStream in = new BufferedInputStream(c.getInputStream()); OutputStream o = c.getOutputStream();
            while (true) {
                String req = line(in); if (req == null) return;
                int cl = 0; String h; while ((h = line(in)) != null && !h.isEmpty()) if (h.toLowerCase().startsWith("content-length:")) cl = Integer.parseInt(h.substring(15).trim());
                if (req.startsWith("GET")) { o.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".getBytes()); o.flush(); while (in.read() >= 0) { } return; }
                byte[] b = new byte[cl]; new DataInputStream(in).readFully(b);
                String[] parts = req.split(" ")[1].split("/"); long seq = Long.parseLong(parts[parts.length - 1]);
                synchronized (got) { got.put(seq, b); postPorts.add(c.getPort()); }
                Thread.sleep(delay);
                o.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".getBytes()); o.flush();
            }
        } catch (Exception e) { }
    }
}
