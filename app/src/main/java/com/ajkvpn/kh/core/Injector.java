package com.ajkvpn.kh.core;

import java.util.ArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Payload templates for "WebSocket + Proxy" and "XHTTP + Proxy".
 *
 * Example (proxy www.cdn.com:80):
 * <pre>
 * GET /cdn-cgi/trace HTTP/1.1[crlf]Host: www.cdn.com[crlf][crlf]GET-RAY / HTTP/1.1[crlf]Host: [hostdomainvpscdn][crlf]
 * Connection: AJK Upgrade[crlf]User-Agent:https://www.cdn.com/ [ua][crlf]Upgrade:websocket: AJK[crlf][crlf]
 * </pre>
 *
 * Placeholders (case-insensitive):
 * <pre>
 * [crlf] [cr] [lf]                 line breaks (real new lines and \r\n typed as text work too)
 * [host]                           Host header of the profile (host, else address)
 * [hostcdn] [hostdomainvpscdn]     CDN host field of the profile (empty = same as [host])
 * [path]  [port]  [protocol]       AJK path / server port / "HTTP/1.1"
 * [ua]                             a browser User-Agent value
 * [key]                            the Sec-WebSocket-Key the client uses for this connection
 * [split]                          send what is before it first, pause a moment, then send the rest
 * </pre>
 *
 * How it is used:
 * <ul>
 * <li><b>WebSocket</b>: when the LAST request of the payload carries an Upgrade header containing "websocket" it IS the
 *     handshake. Missing Sec-WebSocket-Key / Version headers are added, and a bare "/" target becomes the AJK path.
 *     Every request before it is a front request whose answer is read and thrown away.
 *     Otherwise the whole payload is front requests and the normal handshake follows on the same connection.</li>
 * <li><b>XHTTP</b>: the payload is sent in front of the normal GET / POST requests on each connection; answers are thrown away.</li>
 * <li><b>TLS</b>: TLS starts first and the payload goes inside it. Exception: a payload starting with CONNECT goes in
 *     plain text, then TLS starts on the same connection.</li>
 * </ul>
 */
final class Injector {
    static final String DEFAULT_UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";

    /** The example from the README, ready to paste. */
    static final String EXAMPLE =
            "GET /cdn-cgi/trace HTTP/1.1[crlf]Host: www.cdn.com[crlf][crlf]"
          + "GET-RAY / HTTP/1.1[crlf]Host: [hostdomainvpscdn][crlf]Connection: AJK Upgrade[crlf]"
          + "User-Agent:https://www.cdn.com/ [ua][crlf]Upgrade:websocket: AJK[crlf][crlf]";

    private static final String SPLIT_MARK = "\u0000SPLIT\u0000";
    private static final Pattern PH = Pattern.compile("\\[([A-Za-z_]+)\\]");
    private static final Pattern REQ_LINE = Pattern.compile("^[A-Za-z][A-Za-z0-9_-]*\\s+\\S+\\s+HTTP/\\d(?:\\.\\d)?$");

    static final class Plan {
        /** Pieces written one after the other (more than one only with [split]). */
        final byte[][] parts;
        /** HTTP requests found in the payload. */
        final int requests;
        /** True when the last request is the WebSocket handshake (its answer must be 101). */
        final boolean handshake;
        /** The Sec-WebSocket-Key the handshake uses (only when [handshake]). */
        final String wsKey;

        Plan(byte[][] parts, int requests, boolean handshake, String wsKey) {
            this.parts = parts; this.requests = requests; this.handshake = handshake; this.wsKey = wsKey;
        }
    }

    private Injector() { }

    static boolean active(Profile p) {
        return p.hasProxy() && p.payload != null && p.payload.trim().length() > 0;
    }

    /** True when the payload opens a tunnel itself (HTTP CONNECT), so it must go out before TLS. */
    static boolean isConnect(Profile p) {
        return p.payload.trim().regionMatches(true, 0, "CONNECT ", 0, 8);
    }

    /** Expands the placeholders. Unknown [words] are left as they are. */
    static String render(Profile p, String template, String wsKey) {
        String t = template.replace("\r\n", "\n").replace("\r", "\n")
                .replace("\\r\\n", "\n").replace("\\n", "\n");
        t = t.replace("\n", "\r\n");
        Matcher m = PH.matcher(t);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String k = m.group(1).toLowerCase(java.util.Locale.US);
            String v;
            if (k.equals("crlf")) v = "\r\n";
            else if (k.equals("cr")) v = "\r";
            else if (k.equals("lf")) v = "\n";
            else if (k.equals("split")) v = SPLIT_MARK;
            else if (k.equals("host")) v = p.hostHeader();
            else if (k.equals("hostcdn") || k.equals("hostdomainvpscdn")) v = p.hostcdn.length() > 0 ? p.hostcdn : p.hostHeader();
            else if (k.equals("path")) v = p.path;
            else if (k.equals("port")) v = String.valueOf(p.port);
            else if (k.equals("protocol")) v = "HTTP/1.1";
            else if (k.equals("ua")) v = DEFAULT_UA;
            else if (k.equals("key")) v = wsKey == null ? "" : wsKey;
            else v = m.group(0);
            m.appendReplacement(sb, Matcher.quoteReplacement(v));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * @param wsKey           key of the WebSocket handshake this connection would make; null for XHTTP
     * @param allowHandshake  false = never treat the last request as the handshake (CONNECT before TLS: the handshake goes inside TLS)
     */
    static Plan build(Profile p, String wsKey, boolean allowHandshake) {
        String text = render(p, p.payload, wsKey);

        // split the [split] pieces off first (they only decide how the bytes are written)
        String[] pieces = text.split(Pattern.quote(SPLIT_MARK), -1);
        StringBuilder all = new StringBuilder();
        ArrayList<Integer> cuts = new ArrayList<Integer>();
        for (int i = 0; i < pieces.length; i++) {
            all.append(pieces[i]);
            if (i < pieces.length - 1) cuts.add(all.length());
        }
        String full = all.toString();
        if (!full.endsWith("\r\n\r\n")) full += full.endsWith("\r\n") ? "\r\n" : "\r\n\r\n";

        // requests = heads (text up to a blank line) that start with a request line
        ArrayList<String> heads = new ArrayList<String>();
        int pos = 0;
        while (pos < full.length()) {
            int e = full.indexOf("\r\n\r\n", pos);
            if (e < 0) { heads.add(full.substring(pos)); break; }
            heads.add(full.substring(pos, e));
            pos = e + 4;
        }
        int requests = 0;
        for (String h : heads) {
            int nl = h.indexOf("\r\n");
            String first = nl >= 0 ? h.substring(0, nl) : h;
            if (REQ_LINE.matcher(first).matches()) requests++;
        }

        boolean handshake = false;
        String key = wsKey;
        if (allowHandshake && wsKey != null && !heads.isEmpty()) {
            String last = heads.get(heads.size() - 1);
            if (isUpgrade(last)) {
                handshake = true;
                String[] lines = last.split("\r\n", -1);
                StringBuilder lb = new StringBuilder();
                boolean hasKey = false, hasVer = false;
                for (int i = 0; i < lines.length; i++) {
                    String ln = lines[i];
                    if (i == 0) {
                        String[] w = ln.split("\\s+", 3);
                        if (w.length == 3 && w[1].equals("/") ) ln = w[0] + " " + p.path + " " + w[2];
                    } else {
                        String name = headerName(ln);
                        if (name.equals("sec-websocket-key")) { hasKey = true; key = ln.substring(ln.indexOf(':') + 1).trim(); }
                        if (name.equals("sec-websocket-version")) hasVer = true;
                    }
                    if (i > 0) lb.append("\r\n");
                    lb.append(ln);
                }
                if (!hasKey) lb.append("\r\nSec-WebSocket-Key: ").append(wsKey);
                if (!hasVer) lb.append("\r\nSec-WebSocket-Version: 13");
                int start = full.length() - 4 - last.length();
                full = full.substring(0, start) + lb + "\r\n\r\n";
                // the handshake head changed length: [split] cuts after it do not exist (it is the last request)
                for (int i = cuts.size() - 1; i >= 0; i--) if (cuts.get(i) > start) cuts.remove(i);
            }
        }

        // build the parts
        ArrayList<byte[]> out = new ArrayList<byte[]>();
        int from = 0;
        for (int c : cuts) {
            if (c > from && c <= full.length()) { out.add(latin1(full.substring(from, c))); from = c; }
        }
        if (from < full.length()) out.add(latin1(full.substring(from)));
        return new Plan(out.toArray(new byte[0][]), requests, handshake, key);
    }

    private static boolean isUpgrade(String head) {
        String[] lines = head.split("\r\n");
        for (int i = 1; i < lines.length; i++) {
            if (headerName(lines[i]).equals("upgrade")
                    && lines[i].substring(lines[i].indexOf(':') + 1).toLowerCase(java.util.Locale.US).contains("websocket")) return true;
        }
        return false;
    }

    private static String headerName(String line) {
        int c = line.indexOf(':');
        return c <= 0 ? "" : line.substring(0, c).trim().toLowerCase(java.util.Locale.US);
    }

    private static byte[] latin1(String s) {
        try { return s.getBytes("ISO-8859-1"); } catch (java.io.UnsupportedEncodingException e) { throw new IllegalStateException(e); }
    }
}
