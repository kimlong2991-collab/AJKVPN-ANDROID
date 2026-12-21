package com.ajkvpn.kh.core;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;

/**
 * One AJK server entry. Mirrors ajk/link.py:
 * ajk://SECRET@ADDRESS:PORT?type=ws|xhttp|dns|dns2&security=none|tls&path=/ajk&host=HOST&sni=SNI&insecure=1
 * &proxy=PROXYHOST:PORT&payload=TEMPLATE&hostcdn=HOST&dns_type=txt|dnskey#NAME
 * For type=dns, ADDRESS:PORT is the resolver (e.g. ipvps:53) and host is the NS-delegated zone (security=none).
 * For type=dns2 (AJKDNS2), ADDRESS:PORT is the server's own IP, dialled directly (no real resolver involved,
 * no owned domain, no NS record), and host is a short local tag (auto-generated server-side, not a domain).
 */
public final class Profile {
    public static final String TYPE_WS = "ws";
    public static final String TYPE_XHTTP = "xhttp";
    public static final String TYPE_GRPC = "grpc";
    public static final String TYPE_HTTPUPGRADE = "httpupgrade";
    public static final String TYPE_DNS = "dns";
    public static final String TYPE_DNS2 = "dns2";
    public static final String TYPE_VAYDNS = "vaydns";
    /** UDP: a full IP tunnel over plain UDP to a port range (rpanel UDP inbound, like WireGuard); the app finds the port that works. */
    public static final String TYPE_UDP = "udp";
    /** SOCKS5 proxy server (own client, no library): address:port = the proxy, secret = "user:password" (empty = no login). */
    public static final String TYPE_SOCKS5 = "socks5";
    /** V2RAY: VLESS over TCP / TLS, secret = user UUID. */
    public static final String TYPE_V2RAY = "v2ray";
    public static final String SEC_NONE = "none";
    public static final String SEC_TLS = "tls";
    public static final String DNS_TYPE_TXT = "txt";
    public static final String DNS_TYPE_DNSKEY = "dnskey";
    public static final String DNS_TYPE_NULL = "null";


    public String proto = "vless";
    public String net = "tcp";
    public String secret = "";
    public String address = "";
    public int port = 80;
    public String type = TYPE_WS;
    public String security = SEC_NONE;
    public String path = "/ajk";
    public String host = "";
    public String sni = "";
    public boolean insecure = false;
    /** CDN host used for the [hostcdn] / [hostdomainvpscdn] placeholders of the payload (empty = the Host header). */
    public String hostcdn = "";
    /** HTTP proxy "host:port" the tunnel is dialled through (empty = direct). */
    public String proxy = "";
    /** Payload template sent through the proxy (see Injector). Only used together with [proxy]. */
    public String payload = "";
    /**
     * Custom DNS resolver the DNS tunnel (type=dns ONLY; dns2 always dials the server directly) sends its UDP queries to, "host:port" (e.g. 8.8.8.8:53 or
     * ipvps:53, IPv6 as [::1]:53). Empty = use address:port (the previous behaviour).
     */
    public String resolver = "";
    /** vaydns / udp: the server's Noise public key (64 hex characters). */
    public String pubkey = "";
    /** udp only: the server's port range(s), e.g. "20000-20999" or "20000-20999,30000-30100" ([port] = the first one). */
    public String ports = "";
    /**
     * udp only: tunnel MTU, 0 = automatic (1280: fits mobile networks, also IPv6-only carriers with 464XLAT).
     * Link param mtu= (1200-1380). Wi-Fi only users may use 1380 for a little more speed.
     */
    public int mtu = 0;
    /** udp only: obfuscation prefix put on every datagram (same as the server's obfs). Tokens [crlf]/[cr]/[lf], \xHH, or text. */
    public String obfs = "";
    /** AJKDNS answer record: txt (default) or dnskey (private algorithm 253). */
    public String dnsType = DNS_TYPE_TXT;
    public String name = "AJK";
    /** Locked profile (from a locked link): the app hides address / transport / host and every share / copy / edit action. */
    public boolean lock = false;
    /** Unix seconds after which the app refuses to connect with this profile; 0 = never. */
    public long exp = 0;
    /** Text-only entry (link param notice=1): "Subscription expired · date". Listed like a server but it can never connect. */
    public boolean notice = false;
    /** Device UUID (AJK-XXXX-XXXX-XXXX-XXXX, see Settings) this link was made for; empty = any device. */
    public String bind = "";

    private static final Charset UTF8 = Charset.forName("UTF-8");

    public Profile copy() {
        Profile p = new Profile();
        p.secret = secret; p.address = address; p.port = port; p.type = type; p.security = security;
        p.path = path; p.host = host; p.sni = sni; p.insecure = insecure; p.name = name; p.hostcdn = hostcdn; p.proxy = proxy; p.payload = payload; p.dnsType = dnsType; p.resolver = resolver; p.pubkey = pubkey; p.ports = ports; p.mtu = mtu; p.obfs = obfs; p.lock = lock; p.exp = exp; p.notice = notice; p.bind = bind; p.proto = proto; p.net = net;
        return p;
    }

    public boolean isExpired() { return exp > 0 && System.currentTimeMillis() / 1000L >= exp; }

    private static final String B32 = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    /** Public client ID, e.g. AJK-7QHX-2M9K-WD4P-RT8N. Same value the panel shows (SHA-256 of the secret). */
    public String uid() {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(secret.getBytes(UTF8));
            StringBuilder sb = new StringBuilder("AJK");
            for (int g = 0; g < 16; g++) {
                if (g % 4 == 0) sb.append('-');
                int bit = 75 - 5 * g, v = 0;                                // bits [bit .. bit+4] of the 80-bit big-endian number
                for (int b = 0; b < 5; b++) {
                    int pos = bit + b, byteIdx = 9 - pos / 8;
                    v |= ((d[byteIdx] >> (pos % 8)) & 1) << b;
                }
                sb.append(B32.charAt(v));
            }
            return sb.toString();
        } catch (Exception e) {
            return "AJK-0000-0000-0000-0000";
        }
    }

    public boolean isSocks5() { return TYPE_SOCKS5.equals(type); }

    /** SOCKS5 user name: the part of the secret before the first ':' (the whole secret when there is no ':'). */
    public String socksUser() {
        int c = secret.indexOf(':');
        return c < 0 ? secret : secret.substring(0, c);
    }

    /** SOCKS5 password: the part of the secret after the first ':'. */
    public String socksPass() {
        int c = secret.indexOf(':');
        return c < 0 ? "" : secret.substring(c + 1);
    }

    public boolean isV2ray() { return TYPE_V2RAY.equals(type); }

    public boolean isTls() { return SEC_TLS.equals(security); }

    /** AJKDNS: DNS TXT/DNSKEY transport (resolver in address:port, delegated zone in host). */
    public boolean isDns() { return TYPE_DNS.equals(type); }

    /** AJKDNS2: same engine as AJKDNS, but no owned domain / NS record (server IP in address:port, local tag in host). */
    public boolean isDns2() { return TYPE_DNS2.equals(type); }

    /** VayDNS: KCP + Noise + smux over DNS (host = tunnel domain, pubkey = server key, resolver = optional UDP / tls:// / https:// resolver). */
    public boolean isVayDns() { return TYPE_VAYDNS.equals(type); }

    /** UDP: full IP tunnel over plain UDP, no KCP (address = server, ports = port range, pubkey = server key). See UdpL3Link. */
    public boolean isUdp() { return TYPE_UDP.equals(type); }

    /** VayDNS record names: txt (default), null, cname, ns, mx, srv, a, aaaa, caa. */
    public static String normVayType(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(java.util.Locale.US);
        if (v.isEmpty()) return DNS_TYPE_TXT;
        for (String t : new String[]{"txt", "null", "cname", "ns", "mx", "srv", "a", "aaaa", "caa"}) if (t.equals(v)) return t;
        throw new IllegalArgumentException("VDNS record must be txt, null, cname, ns, mx, srv, a, aaaa or caa");
    }

    /** Either DNS transport (shares the "security=none", default port 53, no path/proxy rules). */
    public boolean isDnsLike() { return isDns() || isDns2(); }

    /** Accept txt/dnskey (and common aliases) -> canonical name. */
    public static String normDnsType(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(java.util.Locale.US);
        if (v.equals("txt") || v.equals("text") || v.equals("16") || v.isEmpty()) return DNS_TYPE_TXT;
        if (v.equals("dnskey") || v.equals("key") || v.equals("48")) return DNS_TYPE_DNSKEY;
        if (v.equals("null") || v.equals("raw") || v.equals("10")) return DNS_TYPE_NULL;
        throw new IllegalArgumentException("DNS record must be txt, dnskey or null");
    }

    /**
     * Split "host", "host:port", "[v6]" or "[v6]:port" into {host, port}; port is defPort when absent. A bare IPv6
     * literal without brackets (several colons) is taken as host only. Returns null when it cannot be parsed.
     */
    public static String[] splitHostPort(String value, int defPort) {
        String x = value == null ? "" : value.trim();
        if (x.isEmpty()) return null;
        String host, port = "";
        if (x.startsWith("[")) {
            int e = x.indexOf(']');
            if (e < 0) return null;
            host = x.substring(1, e);
            String rest = x.substring(e + 1);
            if (rest.startsWith(":")) port = rest.substring(1);
            else if (!rest.isEmpty()) return null;
        } else if (x.indexOf(':') >= 0 && x.indexOf(':') == x.lastIndexOf(':')) {
            int c = x.indexOf(':');
            host = x.substring(0, c);
            port = x.substring(c + 1);
        } else {
            host = x;
        }
        host = host.trim();
        if (host.isEmpty() || host.indexOf(' ') >= 0) return null;
        int pn = defPort;
        if (!port.trim().isEmpty()) {
            try { pn = Integer.parseInt(port.trim()); } catch (NumberFormatException e) { return null; }
        }
        if (pn < 1 || pn > 65535) return null;
        return new String[]{host, String.valueOf(pn)};
    }

    /** Host the DNS tunnel sends UDP to: the custom resolver when set, otherwise [address]. */
    public String dnsHost() {
        String[] r = (!isDns() || resolver.trim().isEmpty()) ? null : splitHostPort(resolver, 53);
        return r != null ? r[0] : address.trim();
    }

    /** UDP port the DNS tunnel sends to: the custom resolver's port when set, otherwise [port]. */
    public int dnsPort() {
        String[] r = (!isDns() || resolver.trim().isEmpty()) ? null : splitHostPort(resolver, 53);
        return r != null ? Integer.parseInt(r[1]) : port;
    }

    public boolean hasProxy() { return proxy.trim().length() > 0; }

    /** HTTP proxy + payload: AJK WebSocket without TLS only (AJK WS + None). Not with TLS, not V2Ray. */
    public boolean proxyAllowed() { return TYPE_WS.equals(type) && SEC_NONE.equals(security); }

    private static String hostLit(String address) {
        String a = address.trim();
        return a.indexOf(':') >= 0 && !a.startsWith("[") ? "[" + a + "]" : a;
    }

    /** Proxy filled in when Proxy is switched on: the server's own address / domain; port 80 (none) or the server port (tls). */
    public static String autoProxy(String address, boolean tls, int port) { return hostLit(address) + ":" + (tls ? port : 80); }

    /** Payload filled in when Proxy is switched on: the server's address / domain takes the place of the CDN name. */
    public static String autoPayload(String address) {
        String h = hostLit(address);
        return "GET /cdn-cgi/trace HTTP/1.1[crlf]Host: " + h + "[crlf][crlf]"
             + "GET-RAY / HTTP/1.1[crlf]Host: [hostdomainvpscdn][crlf]Connection: AJK Upgrade[crlf]"
             + "User-Agent:https://" + h + "/ [ua][crlf]Upgrade:websocket: AJK[crlf][crlf]";
    }

    /** proxy=1 / true / on / yes in a link: "turn the proxy on with the automatic proxy + payload". */
    private static boolean isProxyFlag(String v) {
        String x = v == null ? "" : v.trim();
        return "1".equals(x) || "true".equalsIgnoreCase(x) || "on".equalsIgnoreCase(x) || "yes".equalsIgnoreCase(x);
    }

    /** Host part of [proxy] (IPv6 in brackets is supported). */
    public String proxyHost() {
        String x = proxy.trim();
        if (x.startsWith("[")) { int e = x.indexOf(']'); return e > 0 ? x.substring(1, e) : x.substring(1); }
        int c = x.lastIndexOf(':');
        return c >= 0 ? x.substring(0, c) : x;
    }

    /** Port part of [proxy]; 80 when none is given. */
    public int proxyPort() {
        String x = proxy.trim();
        int c = x.lastIndexOf(':');
        if (c < 0 || x.endsWith("]")) return 80;
        try { return Integer.parseInt(x.substring(c + 1).trim()); } catch (NumberFormatException e) { return -1; }
    }

    /** Host header / :authority. No host in the link but TLS with an SNI: the SNI is used as the host (vless grpc / ws / xhttp ...). */
    public String hostHeader() {
        if (host.length() > 0) return host;
        if (isTls() && sni.length() > 0) return sni;
        return address;
    }

    public String serverName() {
        if (sni.length() > 0) return sni;
        if (host.length() > 0) return host;
        return address;
    }

    /** Throws IllegalArgumentException with a human readable message when something is wrong. */
    public void validate() {
        if (!isSocks5() && secret.trim().isEmpty()) throw new IllegalArgumentException("Secret is empty");
        if (isVayDns()) {
            String[] hp = splitHostPort(address, port);
            if (hp != null) { address = hp[0]; port = Integer.parseInt(hp[1]); }
            String rv = resolver == null ? "" : resolver.trim();
            String lo = rv.toLowerCase(java.util.Locale.US);
            if (rv.isEmpty()) resolver = "";
            else if (lo.startsWith("https://")) resolver = rv;               // DoH
            else {
                String pre = "";
                if (lo.startsWith("tls://") || lo.startsWith("dot://")) { pre = "tls://"; rv = rv.substring(6); }   // DoT
                String[] r = splitHostPort(rv, pre.isEmpty() ? 53 : 853);
                if (r == null) throw new IllegalArgumentException("Resolver must be host:port, tls://host:853 or https://host/dns-query");
                resolver = pre + (r[0].indexOf(':') >= 0 ? "[" + r[0] + "]" : r[0]) + ":" + r[1];
            }
        } else if (isUdp()) {
            String[] hp = splitHostPort(address, port);
            if (hp != null) address = hp[0];
            resolver = "";
            String pr = ports == null ? "" : ports.trim();
            if (pr.isEmpty() && port >= 1 && port <= 65535) pr = String.valueOf(port);
            java.util.List<kotlin.ranges.IntRange> r;
            try { r = UdpPorts.parse(pr); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("UDP port range must look like 20000-20999"); }
            ports = UdpPorts.text(r);
            port = r.get(0).getFirst();
        } else if (isDnsLike()) {                                      // "8.8.8.8:53" / "ipvps:53" typed into the address field
            String[] hp = splitHostPort(address, port);
            if (hp != null) { address = hp[0]; port = Integer.parseInt(hp[1]); }
            String rv = (resolver == null || !isDns()) ? "" : resolver.trim();     // dns2: no custom DNS
            if (rv.isEmpty()) resolver = "";
            else {
                String[] r = splitHostPort(rv, 53);
                if (r == null) throw new IllegalArgumentException("Resolver must be host:port (e.g. 8.8.8.8:53 or ipvps:53)");
                resolver = (r[0].indexOf(':') >= 0 ? "[" + r[0] + "]" : r[0]) + ":" + r[1];
            }
        } else {
            resolver = "";
        }
        if (address.trim().isEmpty()) throw new IllegalArgumentException("Address is empty");
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Port must be 1-65535");
        if (!TYPE_WS.equals(type) && !TYPE_XHTTP.equals(type) && !TYPE_GRPC.equals(type) && !TYPE_HTTPUPGRADE.equals(type)
                && !TYPE_DNS.equals(type) && !TYPE_DNS2.equals(type) && !TYPE_VAYDNS.equals(type) && !TYPE_SOCKS5.equals(type) && !TYPE_V2RAY.equals(type)
                && !TYPE_UDP.equals(type))
            throw new IllegalArgumentException("Type must be ws, xhttp, grpc, httpupgrade, dns, dns2, vdns, udp or socks5");
        if (isV2ray()) {
            V2Conn.uuid(secret);
            if (!"vless".equals(proto) && !"vmess".equals(proto)) throw new IllegalArgumentException("V2RAY protocol must be vless or vmess");
            if (!"tcp".equals(net) && !"ws".equals(net) && !"grpc".equals(net) && !"httpupgrade".equals(net) && !"xhttp".equals(net) && !"splithttp".equals(net))
                throw new IllegalArgumentException("V2RAY transport must be tcp, ws, grpc, httpupgrade or xhttp");
        }
        if (isSocks5()) {
            if (!SEC_NONE.equals(security)) throw new IllegalArgumentException("SOCKS5 transport requires security None");
            if (socksUser().getBytes(UTF8).length > 255 || socksPass().getBytes(UTF8).length > 255)
                throw new IllegalArgumentException("SOCKS5 username / password is too long (max 255 bytes each)");
            if (proxy.trim().length() > 0) throw new IllegalArgumentException("Proxy works only with AJK WS + None (not SOCKS5)");
        }
        if (!SEC_NONE.equals(security) && !SEC_TLS.equals(security)) throw new IllegalArgumentException("Security must be none or tls");
        dnsType = isVayDns() ? normVayType(dnsType) : normDnsType(dnsType);
        if (TYPE_DNS.equals(type)) {
            if (!SEC_NONE.equals(security)) throw new IllegalArgumentException("DNS transport requires security None");
            if (host.trim().isEmpty()) throw new IllegalArgumentException("DNS transport needs Host = delegated zone (e.g. t.example.com)");
        }
        if (TYPE_DNS2.equals(type)) {
            if (!SEC_NONE.equals(security)) throw new IllegalArgumentException("AJKDNS2 transport requires security None");
            String t = host.trim().toLowerCase(java.util.Locale.US);
            if (!t.matches("[a-z0-9]{3,16}"))
                throw new IllegalArgumentException("AJKDNS2 transport needs Host = tag (3-16 lowercase letters/digits, from your link)");
            host = t;
        }
        if (TYPE_VAYDNS.equals(type)) {
            if (!SEC_NONE.equals(security)) throw new IllegalArgumentException("VDNS transport requires security None");
            String d = host.trim().toLowerCase(java.util.Locale.US);
            while (d.endsWith(".")) d = d.substring(0, d.length() - 1);
            if (d.isEmpty() || !d.matches("[a-z0-9_-]+(\\.[a-z0-9_-]+)+"))
                throw new IllegalArgumentException("VDNS transport needs Host = tunnel domain (e.g. t.example.com)");
            host = d;
            pubkey = pubkey == null ? "" : pubkey.trim().toLowerCase(java.util.Locale.US);
            if (!pubkey.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("VDNS transport needs the server public key (64 hex characters, pubkey= in the link)");
        } else if (TYPE_UDP.equals(type)) {
            if (!SEC_NONE.equals(security)) throw new IllegalArgumentException("UDP transport requires security None");
            pubkey = pubkey == null ? "" : pubkey.trim().toLowerCase(java.util.Locale.US);
            if (!pubkey.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("UDP transport needs the server public key (64 hex characters, pubkey= in the link)");
        } else {
            pubkey = "";
        }
        if (!TYPE_UDP.equals(type)) { ports = ""; mtu = 0; obfs = ""; }
        if (obfs == null) obfs = "";
        if (mtu != 0 && (mtu < 1200 || mtu > 1380)) throw new IllegalArgumentException("UDP mtu must be 1200-1380 (or leave it out)");
        if (!path.startsWith("/")) path = "/" + path;
        if (name.trim().isEmpty()) name = "AJK";
        proxy = proxy.trim();
        if (proxy.length() > 0 && !proxyAllowed()) {
            // a server saved before (AJK WS + TLS with proxy, V2Ray ...) still loads: its proxy is just switched off
            proxy = ""; payload = "";
        }
        if (proxy.length() > 0) {
            if (proxyHost().isEmpty()) throw new IllegalArgumentException("Proxy host is empty (use host:port)");
            int pp = proxyPort();
            if (pp < 1 || pp > 65535) throw new IllegalArgumentException("Proxy port must be 1-65535");
        }
    }

    /** True when proxy + payload are exactly the automatic ones for this address (nothing hand-edited). */
    public boolean isAutoProxy() {
        return hasProxy() && proxy.trim().equals(autoProxy(address, isTls(), port)) && payload.trim().equals(autoPayload(address));
    }

    /** Full link (used for storage): proxy and payload are written out. */
    public String toLink() { return toLink(false); }

    /**
     * Link for sharing. With [compact] and automatic proxy + payload the payload is NOT written; the link only carries
     * {@code proxy=1} and the receiving app fills proxy and payload itself on import. Hand-edited proxy / payload are
     * always written in full (otherwise the other side could not connect).
     */
    public String toLink(boolean compact) {
        boolean auto = compact && isAutoProxy();
        StringBuilder sb = new StringBuilder("ajk://");
        sb.append(enc(secret, "", false)).append('@');
        if (address.indexOf(':') >= 0) sb.append('[').append(address).append(']'); else sb.append(address);
        sb.append(':').append(port).append("?type=").append(type).append("&security=").append(security);
        if (!isSocks5()) sb.append("&path=").append(enc(path, "", true));
        if (isDnsLike() || isVayDns()) sb.append("&dns_type=").append(enc(dnsType, "", true));
        if ((isVayDns() || isUdp()) && pubkey.length() > 0) sb.append("&pubkey=").append(enc(pubkey, "", true));
        if (isUdp() && ports.length() > 0) sb.append("&ports=").append(enc(ports, ",", true));
        if (isUdp() && mtu > 0) sb.append("&mtu=").append(mtu);
        if (isUdp() && obfs.length() > 0) sb.append("&obfs=").append(enc(obfs, "", true));
        if ((isDns() || isVayDns()) && resolver.length() > 0) sb.append("&resolver=").append(enc(resolver, "", true));
        if (host.length() > 0 && !isSocks5()) sb.append("&host=").append(enc(host, "", true));
        if (sni.length() > 0) sb.append("&sni=").append(enc(sni, "", true));
        if (hostcdn.length() > 0) sb.append("&hostcdn=").append(enc(hostcdn, "", true));
        if (auto) sb.append("&proxy=1");
        else {
            if (proxy.length() > 0) sb.append("&proxy=").append(enc(proxy, "", true));
            if (payload.length() > 0) sb.append("&payload=").append(enc(payload, "", true));
        }
        if (isV2ray()) sb.append("&proto=").append(proto).append("&net=").append(net);
        if (insecure) sb.append("&insecure=1");
        if (lock) sb.append("&lock=1");
        if (exp > 0) sb.append("&exp=").append(exp);
        if (notice) sb.append("&notice=1");
        if (bind.length() > 0) sb.append("&uuid=").append(enc(bind, "", true));
        sb.append('#').append(enc(name, "/", false));
        return sb.toString();
    }

    // ------------------------------------------------------------------ locked (encrypted) links
    private static final String LOCK_PREFIX = "L1.";
    private static final String LEGACY_LOCK_SEED = "AJK-LOCKED-LINK-KEY-v1";
    private static final String LEGACY_LOCK_AAD = "AJK-L1";

    // Developer-customisable lock encryption. App.onCreate() calls configureLock() with the values baked in at build time
    // (ajkLockKey / ajkLockAad / ajkLockLegacy in keystore.properties or gradle.properties). Defaults = the old built-in key,
    // so an app built without any setting keeps producing and reading exactly the same locked links as before.
    private static volatile String lockSeed = LEGACY_LOCK_SEED;
    private static volatile String lockAadText = LEGACY_LOCK_AAD;
    private static volatile boolean lockAcceptLegacy = true;

    /**
     * Set your own lock-link encryption.
     * @param seed         secret phrase the AES-256 key is derived from (SHA-256); empty = keep the built-in key
     * @param aad          extra authenticated text bound to every locked link; empty = keep the built-in one
     * @param acceptLegacy true = locked links made with the old built-in key can still be imported (smooth migration);
     *                     false = only links made with YOUR key are accepted
     */
    public static void configureLock(String seed, String aad, boolean acceptLegacy) {
        lockSeed = seed == null || seed.trim().isEmpty() ? LEGACY_LOCK_SEED : seed.trim();
        lockAadText = aad == null || aad.trim().isEmpty() ? LEGACY_LOCK_AAD : aad.trim();
        lockAcceptLegacy = acceptLegacy;
    }

    private static javax.crypto.spec.SecretKeySpec lockKey(String seed) throws Exception {
        byte[] k = java.security.MessageDigest.getInstance("SHA-256").digest(seed.getBytes(UTF8));
        return new javax.crypto.spec.SecretKeySpec(k, "AES");
    }

    /** What to hand to other people: the plain link, or for a locked profile ajk://L1.<AES-256-GCM blob> (no host / secret visible). */
    public String toShareLink() {
        if (!lock) return toLink(true);
        try {
            byte[] nonce = new byte[12];
            new java.security.SecureRandom().nextBytes(nonce);
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            c.init(javax.crypto.Cipher.ENCRYPT_MODE, lockKey(lockSeed), new javax.crypto.spec.GCMParameterSpec(128, nonce));
            c.updateAAD(lockAadText.getBytes(UTF8));
            byte[] ct = c.doFinal(toLink(true).getBytes(UTF8));
            byte[] all = new byte[nonce.length + ct.length];
            System.arraycopy(nonce, 0, all, 0, nonce.length);
            System.arraycopy(ct, 0, all, nonce.length, ct.length);
            return "ajk://" + LOCK_PREFIX + b64u(all);
        } catch (Exception e) {
            throw new IllegalStateException("cannot lock link: " + e.getMessage());
        }
    }

    private static String tryDecrypt(byte[] all, String seed, String aad) throws Exception {
        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        c.init(javax.crypto.Cipher.DECRYPT_MODE, lockKey(seed), new javax.crypto.spec.GCMParameterSpec(128, all, 0, 12));
        c.updateAAD(aad.getBytes(UTF8));
        return new String(c.doFinal(all, 12, all.length - 12), UTF8);
    }

    private static String decryptLocked(String blob) {
        byte[] all = unb64u(blob);
        if (all.length < 12 + 16) throw new IllegalArgumentException("Locked link is damaged");
        try {
            return tryDecrypt(all, lockSeed, lockAadText);
        } catch (Exception first) {
            boolean custom = !LEGACY_LOCK_SEED.equals(lockSeed) || !LEGACY_LOCK_AAD.equals(lockAadText);
            if (custom && lockAcceptLegacy) {
                try { return tryDecrypt(all, LEGACY_LOCK_SEED, LEGACY_LOCK_AAD); } catch (Exception ignored) { /* fall through */ }
            }
            throw new IllegalArgumentException(custom ? "Locked link is not for this app (wrong key) or damaged" : "Locked link is damaged or not valid");
        }
    }

    /** base64url helpers shared with [DeviceKey]. */
    static String b64uEncode(byte[] d) { return b64u(d); }
    static byte[] b64uDecode(String s) { return unb64u(s); }

    private static final String B64U = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

    private static String b64u(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < d.length; i += 3) {
            int n = (d[i] & 0xff) << 16 | (i + 1 < d.length ? (d[i + 1] & 0xff) << 8 : 0) | (i + 2 < d.length ? d[i + 2] & 0xff : 0);
            sb.append(B64U.charAt(n >> 18 & 63)).append(B64U.charAt(n >> 12 & 63));
            if (i + 1 < d.length) sb.append(B64U.charAt(n >> 6 & 63));
            if (i + 2 < d.length) sb.append(B64U.charAt(n & 63));
        }
        return sb.toString();
    }

    private static byte[] unb64u(String s) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int buf = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            int v = B64U.indexOf(s.charAt(i));
            if (v < 0) throw new IllegalArgumentException("Locked link is damaged");
            buf = buf << 6 | v;
            bits += 6;
            if (bits >= 8) { bits -= 8; o.write(buf >> bits & 0xff); }
        }
        return o.toByteArray();
    }

    @Override public String toString() { return name + " (" + address + ":" + port + ")"; }

    // ------------------------------------------------------------------ parsing
    public static Profile parse(String link) {
        String s = link == null ? "" : link.trim();
        if (s.regionMatches(true, 0, "vless://", 0, 8) || s.regionMatches(true, 0, "vmess://", 0, 8)) {
            try { s = V2Conn.toAjk(s); }
            catch (IllegalArgumentException e) { throw e; }
            catch (Exception e) { throw new IllegalArgumentException("Bad V2RAY link"); }
        }
        if (s.length() < 7 || !s.regionMatches(true, 0, "ajk://", 0, 6)) throw new IllegalArgumentException("Not an ajk:// link");
        s = s.substring(6);
        if (s.startsWith(DeviceKey.PREFIX)) {                  // L2: encrypted to THIS device's key by the seller's own script
            String blob = s.substring(DeviceKey.PREFIX.length());
            int cut = blob.indexOf('#');
            if (cut >= 0) blob = blob.substring(0, cut);
            String plain;
            try {
                plain = DeviceKey.decrypt(unb64u(blob.trim()));
            } catch (Exception e) {
                throw new IllegalArgumentException("Locked link is for another device or damaged");
            }
            if (plain.startsWith("ajk://" + LOCK_PREFIX) || plain.startsWith("ajk://" + DeviceKey.PREFIX)) throw new IllegalArgumentException("Locked link is not valid");
            return parse(plain);
        }
        if (s.startsWith(LOCK_PREFIX)) {                       // encrypted locked link
            String blob = s.substring(LOCK_PREFIX.length());
            int cut = blob.indexOf('#');
            if (cut >= 0) blob = blob.substring(0, cut);
            String plain = decryptLocked(blob.trim());
            if (plain.startsWith("ajk://" + LOCK_PREFIX)) throw new IllegalArgumentException("Locked link is not valid");
            return parse(plain);
        }
        String frag = "";
        int h = s.indexOf('#');
        if (h >= 0) { frag = s.substring(h + 1); s = s.substring(0, h); }
        String query = "";
        int q = s.indexOf('?');
        if (q >= 0) { query = s.substring(q + 1); s = s.substring(0, q); }
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int at = s.lastIndexOf('@');
        if (at < 0 || (at == 0 && !query.toLowerCase().contains("type=socks5"))) throw new IllegalArgumentException("Link has no secret (SECRET@host:port)");
        String user = s.substring(0, at);
        String hostPort = s.substring(at + 1);

        // chat apps sometimes turn "ajk://..@host" into "..@[host:80?..." ("[text](url)" markdown); drop the stray "["
        if (hostPort.startsWith("[") && hostPort.indexOf(']') < 0) hostPort = hostPort.substring(1);

        String hostName;
        String portStr = "";
        if (hostPort.startsWith("[")) {
            int e = hostPort.indexOf(']');
            if (e < 0) throw new IllegalArgumentException("Bad IPv6 address");
            hostName = hostPort.substring(1, e);
            String rest = hostPort.substring(e + 1);
            if (rest.startsWith(":")) portStr = rest.substring(1);
        } else {
            int c = hostPort.lastIndexOf(':');
            if (c >= 0) { hostName = hostPort.substring(0, c); portStr = hostPort.substring(c + 1); }
            else hostName = hostPort;
        }
        if (hostName.isEmpty()) throw new IllegalArgumentException("Link has no host");

        Profile p = new Profile();
        p.secret = dec(user, false);
        p.address = hostName.toLowerCase();
        String sec = "none";
        String[] pairs = query.isEmpty() ? new String[0] : query.split("&");
        java.util.HashMap<String, String> map = new java.util.HashMap<String, String>();
        for (String kv : pairs) {
            int eq = kv.indexOf('=');
            if (eq < 0) continue;
            String k = dec(kv.substring(0, eq), true);
            if (!map.containsKey(k)) map.put(k, dec(kv.substring(eq + 1), true));
        }
        String dnsType = null;
        for (String key : new String[]{"dns_type", "dnsrecord", "record", "qtype"}) {
            if (map.containsKey(key)) { dnsType = map.get(key); break; }
        }
        p.dnsType = dnsType == null ? DNS_TYPE_TXT : dnsType;
        if (map.containsKey("security")) sec = map.get("security");
        p.security = sec;
        p.type = map.containsKey("type") ? map.get("type") : TYPE_WS;
        if ("vdns".equalsIgnoreCase(p.type)) p.type = TYPE_VAYDNS;     // "vdns" is the app name of this transport
        p.ports = map.containsKey("ports") ? map.get("ports").trim() : "";
        try { p.mtu = map.containsKey("mtu") ? Integer.parseInt(map.get("mtu").trim()) : 0; } catch (NumberFormatException ex) { p.mtu = 0; }
        p.obfs = map.containsKey("obfs") ? map.get("obfs") : "";
        if (portStr.isEmpty()) p.port = (p.isDnsLike() || p.isVayDns()) ? 53 : p.isSocks5() ? 1080 : p.isUdp() ? 20000 : "tls".equals(sec) ? 443 : 80;
        else {
            try { p.port = Integer.parseInt(portStr.trim()); }
            catch (NumberFormatException ex) { throw new IllegalArgumentException("Bad port: " + portStr); }
        }
        p.path = map.containsKey("path") ? map.get("path") : "/ajk";
        p.host = map.containsKey("host") ? map.get("host") : "";
        p.sni = map.containsKey("sni") ? map.get("sni") : "";
        p.hostcdn = map.containsKey("hostcdn") ? map.get("hostcdn") : "";
        p.resolver = map.containsKey("resolver") ? map.get("resolver").trim() : "";
        p.pubkey = map.containsKey("pubkey") ? map.get("pubkey").trim() : "";
        p.proxy = map.containsKey("proxy") ? map.get("proxy").trim() : "";
        p.payload = map.containsKey("payload") ? map.get("payload") : "";
        if (isProxyFlag(p.proxy)) {                            // proxy=1: proxy + payload are filled in from the address
            p.proxy = autoProxy(p.address, p.isTls(), p.port);
            if (p.payload.trim().isEmpty()) p.payload = autoPayload(p.address);
        }
        String ins = map.containsKey("insecure") ? map.get("insecure") : "0";
        p.insecure = "1".equals(ins) || "true".equalsIgnoreCase(ins);
        String lk = map.containsKey("lock") ? map.get("lock") : "0";
        p.lock = "1".equals(lk) || "true".equalsIgnoreCase(lk);
        try { p.exp = map.containsKey("exp") ? Long.parseLong(map.get("exp").trim()) : 0; } catch (NumberFormatException ex) { p.exp = 0; }
        String nt = map.containsKey("notice") ? map.get("notice") : "0";
        p.notice = "1".equals(nt) || "true".equalsIgnoreCase(nt);
        p.bind = map.containsKey("uuid") ? map.get("uuid").trim().toUpperCase(java.util.Locale.US) : "";
        if (map.containsKey("proto")) p.proto = map.get("proto");
        if (map.containsKey("net")) p.net = map.get("net");
        String nm = dec(frag, false);
        p.name = nm.isEmpty() ? "AJK" : nm;
        p.validate();
        return p;
    }

    // ------------------------------------------------------------------ percent coding (python quote/unquote compatible)
    private static String dec(String s, boolean plusIsSpace) {
        if (s.indexOf('%') < 0 && (!plusIsSpace || s.indexOf('+') < 0)) return s;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '%' && i + 2 < s.length() + 0 && isHex(s.charAt(i + 1)) && isHex(s.charAt(i + 2))) {
                out.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                i += 2;
            } else if (ch == '+' && plusIsSpace) {
                out.write(' ');
            } else {
                byte[] b = String.valueOf(ch).getBytes(UTF8);
                // surrogate pairs: handle as a pair
                if (Character.isHighSurrogate(ch) && i + 1 < s.length()) {
                    b = s.substring(i, i + 2).getBytes(UTF8);
                    i++;
                }
                out.write(b, 0, b.length);
            }
        }
        return new String(out.toByteArray(), UTF8);
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static String enc(String s, String safe, boolean plus) {
        byte[] b = s.getBytes(UTF8);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            int c = x & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-' || c == '~'
                    || safe.indexOf((char) c) >= 0) sb.append((char) c);
            else if (plus && c == ' ') sb.append('+');
            else sb.append('%').append("0123456789ABCDEF".charAt(c >> 4)).append("0123456789ABCDEF".charAt(c & 15));
        }
        return sb.toString();
    }
}
