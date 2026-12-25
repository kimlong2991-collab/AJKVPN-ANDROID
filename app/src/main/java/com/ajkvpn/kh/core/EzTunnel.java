package com.ajkvpn.kh.core;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.HashMap;
import java.util.concurrent.Semaphore;

/**
 * EZ Tunnel servers (rpanel 0.6.0+): runs the unmodified "eztunnel" program (github.com/B3hnamR/EZTunnel, AGPL-3.0) and gives an
 * {@link AjkClient} that goes through it. The program does the transport (ws, xhttp, grpc, reality, fec-udp ...); inside it the app
 * speaks VLESS to the panel, with the client's own UUID.
 *
 *   app connections -> VLESS -> 127.0.0.1:port -> eztunnel == transport ==> eztunnel on the server -> INNER (the panel)
 *
 * One process per server, shared by the VPN and by tests of the same server. It ends when nobody has used it for a while.
 * The app is outside its own VPN, and so is this child process: its sockets need no protect().
 */
public final class EzTunnel {
    /** Where the tunnel ends on the server: same constant as INNER in rpanel's src/ez.rs. */
    private static final String INNER = "127.90.84.1:1090";
    private static final long IDLE_MS = 15000;

    /** Names of the link's net= parameter, and what the app shows for them. */
    public static final String[] NETS = {"tcp", "ws", "wss", "http", "https", "xhttp", "xhttps", "grpc", "http2", "reality", "parallax",
            "kcp", "fec-udp", "game", "srtp", "dtls", "icmp"};
    public static final String[] LABELS = {"TCP", "WS", "WSS", "HTTPUPGRADE", "HTTPUPGRADE + TLS", "XHTTP", "XHTTP + TLS", "gRPC", "HTTP/2", "REALITY",
            "PARALLAX", "KCP", "FEC-UDP", "GAME", "SRTP", "DTLS", "ICMP"};

    public static int index(String net) {
        for (int i = 0; i < NETS.length; i++) if (NETS[i].equals(net)) return i;
        return -1;
    }
    public static String label(String net) { int i = index(net); return i < 0 ? net : LABELS[i]; }
    public static boolean isUdp(String n) { return "kcp".equals(n) || "fec-udp".equals(n) || "game".equals(n) || "srtp".equals(n) || "dtls".equals(n) || "icmp".equals(n); }
    public static boolean hasCert(String n) { return "wss".equals(n) || "https".equals(n) || "xhttps".equals(n) || "grpc".equals(n) || "http2".equals(n); }
    public static boolean usesHttp(String n) { return hasCert(n) || "ws".equals(n) || "http".equals(n) || "xhttp".equals(n); }

    // ------------------------------------------------------------------ set once by App
    private static volatile File binary;
    private static volatile File dir;
    private static volatile IcmpRelay.Opener pings;

    /** [bin]: the program (null / missing = this phone's CPU is not supported). [work]: a private folder. */
    public static void init(File bin, File work, IcmpRelay.Opener opener) {
        binary = bin;
        dir = work;
        pings = opener;
        File[] old = work.listFiles();                       // configurations of a killed app hold tunnel keys
        if (old != null) for (File f : old) f.delete();
    }

    public static boolean available() { File b = binary; return b != null && b.exists(); }

    /** Each test of a server that is not in use runs a process of its own (about 30 MB): only a few at a time. */
    static final Semaphore TESTS = new Semaphore(4, true);

    // ------------------------------------------------------------------ one process per server
    private static final HashMap<String, EzTunnel> ALL = new HashMap<String, EzTunnel>();

    private final Profile p;
    private final String key;
    private int holds;                                      // VPN sessions using it (guarded by ALL)
    private volatile long lastUse = System.currentTimeMillis();
    private Process proc;                                   // the rest: guarded by this
    private AjkClient inner;
    private IcmpRelay relay;
    private File conf;
    private volatile String lastLine = "";
    private volatile int local;
    private volatile boolean up;                            // the tunnel has carried a connection since the program started
    private final Object gate = new Object();
    private long failedAt;
    private String failure = "";
    private static final long UP_MS = 6000;

    private EzTunnel(Profile p, String key) { this.p = p; this.key = key; }

    static EzTunnel of(Profile p) {
        // the same server for two users is the same tunnel, but the UUID is part of the inner client
        String k = p.secret + "|" + p.address + "|" + p.port + "|" + p.net + "|" + p.security + "|" + p.path + "|" + p.host + "|" + p.sni + "|" + p.ezKey + "|" + p.site;
        synchronized (ALL) {
            EzTunnel e = ALL.get(k);
            if (e == null) { e = new EzTunnel(p.copy(), k); ALL.put(k, e); if (ALL.size() == 1) reaper(); }
            e.lastUse = System.currentTimeMillis();
            return e;
        }
    }

    void hold(boolean on) {
        synchronized (ALL) {
            holds = Math.max(0, holds + (on ? 1 : -1));
            if (ALL.get(key) == null && on) { ALL.put(key, this); if (ALL.size() == 1) reaper(); }
        }
        lastUse = System.currentTimeMillis();
    }

    private static void reaper() {
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (true) {
                    try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
                    java.util.ArrayList<EzTunnel> end = new java.util.ArrayList<EzTunnel>();
                    boolean none;
                    synchronized (ALL) {
                        long now = System.currentTimeMillis();
                        for (java.util.Iterator<EzTunnel> it = ALL.values().iterator(); it.hasNext(); ) {
                            EzTunnel e = it.next();
                            if (e.holds == 0 && now - e.lastUse > IDLE_MS) { it.remove(); end.add(e); }
                        }
                        none = ALL.isEmpty();
                    }
                    for (EzTunnel e : end) e.stop();
                    if (none) return;
                }
            }
        }, "ez-reaper");
        t.setDaemon(true);
        t.start();
    }

    /** The client that goes through the tunnel; starts the program when it is not running. Blocks for a moment then. */
    AjkClient client() throws IOException {
        long until = System.currentTimeMillis() + UP_MS;
        AjkClient c;
        synchronized (this) {
            lastUse = System.currentTimeMillis();
            if (inner == null || !running()) {
                // a program that cannot run is not started again for every single connection
                if (System.currentTimeMillis() - failedAt < 1500) throw new IOException(failure);
                try { start(); }
                catch (IOException e) { failedAt = System.currentTimeMillis(); failure = e.getMessage(); throw e; }
            }
            c = inner;
        }
        if (!up) awaitUp(until);
        return c;
    }

    /**
     * The program listens at once but hangs up on every connection until its tunnel stands (TLS, a slow network: a few hundred ms).
     * One thread tries; the others wait for the result, and all of them give up at their own time limit.
     */
    private void awaitUp(long until) throws IOException {
        synchronized (gate) {
            while (!up) {
                synchronized (this) { if (!running()) throw new IOException("EZ Tunnel stopped" + (lastLine.isEmpty() ? "" : ": " + lastLine)); }
                if (carries(local)) { up = true; return; }
                if (System.currentTimeMillis() > until) throw new IOException("EZ Tunnel: the server does not answer" + (lastLine.isEmpty() ? "" : " (" + lastLine + ")"));
                try { Thread.sleep(25); } catch (InterruptedException e) { throw new IOException("interrupted"); }
            }
        }
    }

    /** A connection that is not hung up on: the server's side is there and waits for the login. */
    private static boolean carries(int port) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), port), 500);
            s.setSoTimeout(60);
            return s.getInputStream().read() >= 0;
        } catch (java.net.SocketTimeoutException e) {
            return s.isConnected();
        } catch (IOException e) {
            return false;
        } finally {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    private boolean running() {
        if (proc == null) return false;
        try { proc.exitValue(); return false; } catch (IllegalThreadStateException e) { return true; }
    }

    /** Another network: the old sockets are dead. A new process connects at once; the old one ends by itself. */
    synchronized void restart() { stop(); }

    synchronized void stop() {
        final Process old = proc;
        proc = null;
        inner = null;
        up = false;
        if (relay != null) { relay.close(); relay = null; }
        if (conf != null) { conf.delete(); conf = null; }
        if (old != null) old.destroy();
    }


    private void start() throws IOException {
        stop();
        File bin = binary, d = dir;
        if (bin == null || d == null || !bin.exists()) throw new IOException("EZ Tunnel needs a 64-bit (arm64) phone");
        lastLine = "";
        String host = p.address.trim();
        InetAddress ip = pick(Transport.lookup(host));        // the program has no Android name lookups of its own
        int port = p.port;
        if ("icmp".equals(p.net)) {
            IcmpRelay.Opener o = pings;
            if (o == null) throw new IOException("This phone cannot send pings");
            relay = new IcmpRelay(o.open(), ip, p.port);
            ip = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
            port = relay.port();
        }
        ServerSocket s = new ServerSocket();
        try { s.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0)); local = s.getLocalPort(); } finally { s.close(); }

        d.mkdirs();
        conf = File.createTempFile("tunnel", ".json", d);
        // the program refuses a key that others could read
        conf.setReadable(false, false); conf.setWritable(false, false); conf.setReadable(true, true); conf.setWritable(true, true);
        FileOutputStream out = new FileOutputStream(conf);
        try { out.write(config(p, ip, port, local).getBytes(Charset.forName("UTF-8"))); } finally { out.close(); }

        ProcessBuilder b = new ProcessBuilder(bin.getPath(), "-c", conf.getPath()).directory(d).redirectErrorStream(true);
        b.environment().put("RUST_LOG", "warn");
        b.environment().put("NO_COLOR", "1");
        final Process pr;
        try { pr = b.start(); } catch (IOException e) { stop(); throw new IOException("EZ Tunnel could not start: " + e.getMessage()); }
        proc = pr;
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    BufferedReader r = new BufferedReader(new InputStreamReader(pr.getInputStream(), "UTF-8"));
                    String l;
                    while ((l = r.readLine()) != null) if (l.trim().length() > 0) lastLine = clean(l);
                } catch (IOException ignored) { }
            }
        }, "ez-log");
        t.setDaemon(true);
        t.start();

        long end = System.currentTimeMillis() + 4000;         // ready when it listens (normally 20-50 ms)
        while (true) {
            Socket c = new Socket();
            try {
                c.connect(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), local), 500);
                break;
            } catch (IOException e) {
                if (!running() || System.currentTimeMillis() > end) {
                    try { Thread.sleep(50); } catch (InterruptedException x) { Thread.currentThread().interrupt(); }
                    String why = lastLine;
                    stop();
                    throw new IOException("EZ Tunnel stopped" + (why.isEmpty() ? "" : ": " + why));
                }
                try { Thread.sleep(15); } catch (InterruptedException x) { stop(); throw new IOException("interrupted"); }
            } finally {
                try { c.close(); } catch (IOException ignored) { }
            }
        }
        Profile v = new Profile();
        v.type = Profile.TYPE_V2RAY;
        v.proto = "vless";
        v.net = "tcp";
        v.secret = p.secret;
        v.address = "127.0.0.1";
        v.port = local;
        v.name = p.name;
        inner = new AjkClient(v);
    }

    private static InetAddress pick(InetAddress[] all) throws IOException {
        if (all == null || all.length == 0) throw new IOException("Server address not found");
        for (InetAddress a : all) if (a instanceof java.net.Inet4Address) return a;
        return all[0];
    }

    /** "2026-12-25T00:13:08Z  WARN eztunnel::engine: text" -> "text"; colour codes out. */
    static String clean(String l) {
        l = l.replaceAll("\u001b\\[[0-9;]*m", "").replaceAll(" address=\\S+", "").trim();     // no server address in messages (locked servers)
        int i = l.indexOf(": ");
        if (l.matches("^\\d{4}-\\d\\d-\\d\\dT.*") && i > 0) l = l.substring(i + 2);
        if (l.startsWith("Error: ")) l = l.substring(7);
        return l.length() > 160 ? l.substring(0, 160) : l;
    }

    // ------------------------------------------------------------------ configuration (client_config in rpanel's src/ez.rs)
    private static String q(String s) {
        StringBuilder o = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') o.append('\\').append(c);
            else if (c < 32) o.append(String.format("\\u%04x", (int) c));
            else o.append(c);
        }
        return o.append('"').toString();
    }

    static boolean isIp(String h) { return h.indexOf(':') >= 0 || h.matches("\\d{1,3}(\\.\\d{1,3}){3}"); }

    static String config(Profile p, InetAddress ip, int port, int local) {
        String n = p.net, host = p.host.trim().length() > 0 ? p.host.trim() : p.address.trim();
        String a = ip.getHostAddress();
        int z = a.indexOf('%');
        if (z >= 0) a = a.substring(0, z);
        if (a.indexOf(':') >= 0) a = "[" + a + "]";
        StringBuilder l = new StringBuilder("{\"addr\":").append(q(a + ":" + port));
        if ("fec-udp".equals(n)) l.append(",\"transport\":\"fec-udp\",\"fec\":{\"knock\":false}");
        else if ("game".equals(n)) l.append(",\"transport\":\"fec-udp\",\"fec\":{\"knock\":false,\"profile\":\"gaming\"}");
        else if ("srtp".equals(n) || "dtls".equals(n)) l.append(",\"transport\":\"fec-udp\",\"fec\":{\"lookalike\":").append(q(n)).append('}');
        else if ("icmp".equals(n)) l.append(",\"transport\":\"fec-udp\",\"fec\":{\"lookalike\":\"srtp\",\"mtu\":1200}");
        else l.append(",\"transport\":").append(q(n));
        if (usesHttp(n)) {
            if (p.path.length() > 0) l.append(",\"http_path\":").append(q(p.path));
            l.append(",\"xhttp\":{\"host\":").append(q(host.indexOf(':') >= 0 && !host.startsWith("[") && isIp(host) ? "[" + host + "]" : host)).append('}');
        }
        if (hasCert(n)) {
            if (!p.isTls()) l.append(",\"tls_auto\":true");
            String name = p.sni.trim().length() > 0 ? p.sni.trim() : host;
            if (!isIp(name)) l.append(",\"server_name\":").append(q(name));
            l.append(",\"tls_profile\":\"chrome\"");
        }
        if ("reality".equals(n)) l.append(",\"reality\":{\"site\":").append(q(p.site)).append('}');
        l.append(",\"connection_pool\":").append(isUdp(n) ? 1 : 2).append(",\"connection_pool_max\":4,\"maps\":[{\"type\":\"tcp\",\"bind\":\"127.0.0.1:")
                .append(local).append("\",\"target\":\"").append(INNER).append("\"}]}");
        return "{\"mode\":\"server\",\"server_dials\":true,\"tunnel_key\":" + q(p.ezKey) + ",\"wire_version\":3,\"stream_early_data\":true,"
                + "\"stats_interval_sec\":0,\"timeouts\":{\"retry_max_sec\":3,\"goodbye_wait_ms\":200},\"listeners\":[" + l + "]}";
    }
}
