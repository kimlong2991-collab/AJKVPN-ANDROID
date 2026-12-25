package com.ajkvpn.kh.core;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * XHTTP client stream: downlink = one long chunked GET, uplink = ordered POSTs on a second connection.
 * Mirrors ajk/transport.py XHTTPClientStream.
 */
final class XhttpStream implements Stream {
    private static final int MAX_BUF = 1 << 20;
    private static final int MAX_POST = 262144;         // largest POST body (unchanged server-side limit)
    private static final int UP_BUDGET = 2 * MAX_POST;  // uplink bytes that may wait while a POST is in flight
    private static final byte[] CLOSE = new byte[0];
    private static final SecureRandom RND = new SecureRandom();

    private final Profile p;
    private final String base;
    private final String sid;

    // downlink buffer
    private final ArrayDeque<byte[]> chunks = new ArrayDeque<byte[]>();
    private int chunkOff = 0;
    private int total = 0;
    private boolean eof = false;
    private IOException err = null;

    // bounded by bytes, not by item count: 32 small items used to cap every POST (and so every round trip) at ~48 KB
    private final LinkedBlockingQueue<byte[]> upQ = new LinkedBlockingQueue<byte[]>();
    private final Semaphore upRoom = new Semaphore(UP_BUDGET);
    private volatile Socket downSock;
    private volatile boolean closed;
    private volatile boolean upUp, downUp;      // both connections open and the downlink request sent (warm-pool readiness)
    private final Thread downT;
    // Uplink: several POST connections in parallel. The server reorders POSTs by sequence number, so they may arrive in any
    // order; one connection doing "POST, wait for the answer, POST ..." was limited to (POST size / round trip) per flow.
    private static final int UP_CONNS = 4;
    private final Object upLock = new Object();           // take + merge + sequence number happen as one step
    private final java.util.ArrayList<Thread> upTs = new java.util.ArrayList<Thread>();
    private long upSeq = 0;
    private boolean upWide = false;
    private long upBytes = 0;                           // total written (only the writer thread touches it)
    private boolean upClosing = false;
    private final java.util.concurrent.CopyOnWriteArrayList<Socket> upSocks = new java.util.concurrent.CopyOnWriteArrayList<Socket>();

    XhttpStream(Profile p) {
        this.p = p;
        String b = p.path;
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        this.base = b;
        byte[] r = new byte[8];
        RND.nextBytes(r);
        StringBuilder sb = new StringBuilder();
        for (byte x : r) sb.append("0123456789abcdef".charAt((x >> 4) & 15)).append("0123456789abcdef".charAt(x & 15));
        this.sid = sb.toString();
        downT = new Thread(new Runnable() { public void run() { downLoop(); } }, "ajk-xhttp-down");
        downT.setDaemon(true);
        downT.start();
        startUp(true);
    }

    private synchronized void startUp(final boolean first) {
        if (closed || upTs.size() >= UP_CONNS) return;
        Thread t = new Thread(new Runnable() { public void run() { upLoop(first); } }, "ajk-xhttp-up");
        t.setDaemon(true);
        upTs.add(t);
        t.start();
    }

    private synchronized void fail(IOException e) {
        if (err == null) err = e;
        eof = true;
        notifyAll();
    }

    // ------------------------------------------------------------------ downlink
    private void downLoop() {
        try {
            Socket s = Transport.connect(p);
            downSock = s;
            if (closed) { s.close(); return; }
            OutputStream o = s.getOutputStream();
            o.write(("GET " + base + "/" + sid + " HTTP/1.1\r\nHost: " + p.hostHeader() + "\r\n"
                    + "Accept: */*\r\nUser-Agent: Mozilla/5.0\r\nCache-Control: no-store\r\nX-AJK-KA: 1\r\n\r\n").getBytes("ISO-8859-1"));
            o.flush();
            downUp = true;
            InputStream in = new BufferedInputStream(s.getInputStream(), 65536);
            s.setSoTimeout(15000);
            String head = Transport.readHead(in);
            s.setSoTimeout(0);
            if (!Transport.statusIs(head, "200")) throw new IOException("xhttp downlink refused (check path/host)");
            accepted = true;
            // A server that understands X-AJK-KA sends a keep-alive chunk at least every 15 s, so 45 s of silence
            // means the network is gone (before, a dead downlink hung until the OS gave up, minutes to hours later).
            // An older server never sends keep-alives, so the timeout stays off for it.
            if (head.toLowerCase(java.util.Locale.US).contains("\r\nx-ajk-ka:")) s.setSoTimeout(45000);
            while (true) {
                String line = Transport.readLine(in);
                int semi = line.indexOf(';');
                boolean keepAlive = false;
                if (semi >= 0) {
                    keepAlive = line.substring(semi + 1).trim().startsWith("ka");
                    line = line.substring(0, semi);
                }
                int size = Integer.parseInt(line.trim(), 16);
                if (size == 0) break;
                if (size < 0 || size > (1 << 24)) throw new IOException("xhttp downlink is not a chunked stream (CDN/host mismatch?)");
                byte[] data = new byte[size];
                readFully(in, data);
                in.read();
                in.read();   // CRLF
                if (!keepAlive) put(data);
            }
            synchronized (this) { eof = true; notifyAll(); }
        } catch (java.net.SocketTimeoutException e) {
            if (!closed) fail(new IOException("xhttp downlink timed out (network lost?)"));
            else synchronized (this) { eof = true; notifyAll(); }
        } catch (IOException e) {
            if (!closed) fail(e);
            else synchronized (this) { eof = true; notifyAll(); }
        } catch (NumberFormatException e) {
            fail(new IOException("bad chunk size (server did not speak XHTTP)"));
        } catch (InterruptedException e) {
            synchronized (this) { eof = true; notifyAll(); }
        } catch (RuntimeException e) {
            fail(new IOException("xhttp downlink error: " + e));
        } catch (OutOfMemoryError e) {
            fail(new IOException("xhttp downlink error: out of memory"));
        }
    }

    private static void readFully(InputStream in, byte[] b) throws IOException {
        int n = 0;
        while (n < b.length) {
            int r = in.read(b, n, b.length - n);
            if (r < 0) throw new EOFException();
            n += r;
        }
    }

    private synchronized void put(byte[] d) throws InterruptedException {
        while (total > MAX_BUF && !closed) wait();
        chunks.add(d);
        total += d.length;
        notifyAll();
    }

    // ------------------------------------------------------------------ uplink
    /** Takes the next chunk of upstream bytes (merging what is already queued) and its sequence number. Null = stream is closing. */
    private Object[] nextPost() throws InterruptedException {
        synchronized (upLock) {
            if (upClosing) return null;
            byte[] data = upQ.take();
            if (data == CLOSE) { upClosing = true; upQ.offer(CLOSE); return null; }   // wake the other workers too
            upRoom.release(cost(data.length));
            if (upQ.peek() != null && data.length < MAX_POST) {
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(data.length + 4096);
                bo.write(data, 0, data.length);
                byte[] nxt;
                while ((nxt = upQ.peek()) != null && nxt != CLOSE && bo.size() + nxt.length <= MAX_POST) {
                    upQ.poll();
                    upRoom.release(cost(nxt.length));
                    bo.write(nxt, 0, nxt.length);
                }
                data = bo.toByteArray();
            }
            // data still waiting after this POST: bring up another upload connection
            if (upQ.peek() != null && upQ.peek() != CLOSE) startUp(false);
            return new Object[]{data, Long.valueOf(upSeq++)};
        }
    }

    private void upLoop(boolean first) {
        try {
            Socket s;
            try {
                s = Transport.connect(p);
            } catch (IOException e) {
                if (first) throw e;
                return;                                       // an extra connection that did not open: the others carry on
            }
            upSocks.add(s);
            if (low) Transport.lowLatency(s);
            if (closed) { s.close(); return; }
            if (first) upUp = true;
            OutputStream o = s.getOutputStream();
            InputStream in = new BufferedInputStream(s.getInputStream(), 8192);
            while (true) {
                Object[] post = nextPost();
                if (post == null) break;
                byte[] data = (byte[]) post[0];
                long seq = ((Long) post[1]).longValue();
                byte[] head = ("POST " + base + "/" + sid + "/" + seq + " HTTP/1.1\r\nHost: " + p.hostHeader() + "\r\n"
                        + "Content-Type: application/octet-stream\r\nContent-Length: " + data.length + "\r\n\r\n").getBytes("ISO-8859-1");
                byte[] req = new byte[head.length + data.length];
                System.arraycopy(head, 0, req, 0, head.length);
                System.arraycopy(data, 0, req, head.length, data.length);
                o.write(req);
                o.flush();
                s.setSoTimeout(60000);
                String h = Transport.readHead(in);
                s.setSoTimeout(0);
                if (!Transport.statusIs(h, "200")) throw new IOException("xhttp uplink refused");
                int cl = Transport.contentLength(h);
                if (cl > 0) readFully(in, new byte[cl]);
            }
        } catch (IOException e) {
            if (!closed) fail(e);
        } catch (InterruptedException ignored) {
        } catch (RuntimeException e) {
            if (!closed) fail(new IOException("xhttp uplink error: " + e));
        } catch (OutOfMemoryError e) {
            if (!closed) fail(new IOException("xhttp uplink error: out of memory"));
        }
    }

    private static int cost(int len) { return Math.min(len, UP_BUDGET); }

    /** Open, no error, not closed: usable for a new flow. */
    synchronized boolean isAlive() { return !closed && !eof && err == null; }

    /** Waits until both connections are established (TCP + TLS done), for the pre-warmed pool. */
    boolean awaitReady(long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (upUp && downUp) return isAlive();
            if (!isAlive()) return false;
            try { Thread.sleep(15); } catch (InterruptedException e) { return false; }
        }
        return false;
    }

    private volatile boolean accepted;

    /** Waits until the server has answered the download request with 200: XHTTP really works on this path. */
    boolean awaitAccepted(long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (accepted) return true;
            if (!isAlive()) return false;
            try { Thread.sleep(15); } catch (InterruptedException e) { return false; }
        }
        return false;
    }

    // ------------------------------------------------------------------ Stream
    @Override public synchronized void readFully(byte[] b, int off, int len) throws IOException {
        while (total < len) {
            if (eof) {
                if (err != null) throw new IOException(err.getMessage());
                throw new EOFException();
            }
            try { wait(); } catch (InterruptedException e) { throw new IOException("interrupted"); }
        }
        int done = 0;
        while (done < len) {
            byte[] c = chunks.peek();
            int n = Math.min(len - done, c.length - chunkOff);
            System.arraycopy(c, chunkOff, b, off + done, n);
            chunkOff += n;
            done += n;
            if (chunkOff >= c.length) { chunks.poll(); chunkOff = 0; }
        }
        total -= len;
        notifyAll();
    }

    @Override public void write(byte[] b, int off, int len) throws IOException {
        IOException e;
        synchronized (this) { e = err; }
        if (e != null) throw new IOException(e.getMessage());
        if (closed) throw new IOException("stream closed");
        byte[] copy = new byte[len];
        System.arraycopy(b, off, copy, 0, len);
        try {
            while (!upRoom.tryAcquire(cost(len), 1, TimeUnit.SECONDS)) {
                synchronized (this) { if (err != null || closed) throw new IOException("stream closed"); }
            }
            upQ.offer(copy);
            // A real upload (photo / video): open the other upload connections NOW, together. They used to open one at a time,
            // only once data was already waiting, and each needs TCP + TLS (2-3 round trips = 1-2 s at 300-700 ms) before it helps.
            if (!upWide && (upBytes += len) >= 24 * 1024) { upWide = true; for (int i = 1; i < UP_CONNS; i++) startUp(false); }
        } catch (InterruptedException ex) {
            throw new IOException("interrupted");
        }
    }

    @Override public void close() {
        if (closed) return;
        upQ.offer(CLOSE);
        java.util.ArrayList<Thread> ts;
        synchronized (this) { ts = new java.util.ArrayList<Thread>(upTs); }
        long end = System.currentTimeMillis() + 3000;       // flush pending uplink
        for (Thread t : ts) {
            long left = end - System.currentTimeMillis();
            if (left <= 0) break;
            try { t.join(left); } catch (InterruptedException ignored) { }
        }
        closed = true;
        synchronized (this) { eof = true; notifyAll(); }
        for (Socket s : upSocks) closeQuiet(s);
        closeQuiet(downSock);
        for (Thread t : ts) t.interrupt();
        downT.interrupt();
    }

    /**
     * Games over XHTTP: a POST waits for its answer, so with one upload connection every packet sent meanwhile waited up to a
     * whole round trip. All upload connections open now instead of only once packets are already late.
     */
    @Override public void lowLatency() {
        low = true;
        if (!upWide) { upWide = true; for (int i = 1; i < UP_CONNS; i++) startUp(false); }
        for (Socket s : upSocks) Transport.lowLatency(s);
    }

    private volatile boolean low;

    @Override public Socket socket(boolean up) {
        if (!up) return downSock;
        for (Socket s : upSocks) return s;
        return null;
    }

    private static void closeQuiet(Socket s) {
        if (s != null) try { s.close(); } catch (IOException ignored) { }
    }
}
