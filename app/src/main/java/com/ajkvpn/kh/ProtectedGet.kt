package com.ajkvpn.kh

import com.ajkvpn.kh.core.RealNet
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * One HTTPS GET on a socket that AJKVPN's own VpnService has [protect]ed: the socket always leaves through the phone's real network,
 * whatever the tunnel, the routes or the other apps' rules say. Used by the subscription download while AJKVPN is connected
 * (a normal HttpURLConnection can end up refused there). Plain https only, no proxy.
 */
internal object ProtectedGet {
    class Reply(val code: Int, val headers: Map<String, String>, val body: ByteArray, val note: String)

    /** Words that describe where a lookup ended: shown in the error so a refused download can be told apart from a bad DNS answer. */
    private fun kind(a: InetAddress) = when {
        a.isLoopbackAddress || a.isAnyLocalAddress -> "loopback"
        a.isSiteLocalAddress || a.isLinkLocalAddress -> "private"
        else -> "public"
    }

    fun get(u: URL, headers: Map<String, String>, ctx: SSLContext?, verify: Boolean, connectMs: Int, readMs: Int, maxBytes: Int, hops: Int = 3): Reply {
        val svc = AjkVpnService.instance ?: throw IOException("tunnel is not running")
        val host = u.host
        val port = if (u.port > 0) u.port else 443
        // 1. look the name up on the real network first (not through the tunnel's DNS), then the system resolver
        var ips: Array<InetAddress>? = RealNet.best()?.let { RealNet.resolve(it, host) }
        if (ips == null || ips.isEmpty()) ips = try { InetAddress.getAllByName(host) } catch (e: Exception) { throw IOException("cannot find the server (DNS lookup failed)") }
        val usable = ips!!.filter { kind(it) == "public" }.sortedBy { if (it is Inet4Address) 0 else 1 }
        if (usable.isEmpty()) throw IOException("DNS answer is " + ips.joinToString("/") { kind(it) } + ", not a public address")
        // 2. connect on a protected socket, every address in turn
        var sock: Socket? = null
        var last: IOException? = null
        for (a in usable) {
            val s = Socket()
            try {
                // a new java.net.Socket has no file descriptor until it is bound / connected, and protect() needs one: bind first
                s.bind(InetSocketAddress(0))
                if (!svc.protect(s)) throw IOException("protect failed")
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(a, port), connectMs)
                sock = s
                break
            } catch (e: IOException) { last = e; try { s.close() } catch (x: IOException) { } }
        }
        if (sock == null) throw last ?: IOException("connect failed")
        return talk(sock, u, headers, ctx, verify, readMs, maxBytes, "protected " + kind(usable[0])) { next ->
            if (hops <= 0) throw IOException("too many redirects")
            get(next, headers, ctx, verify, connectMs, readMs, maxBytes, hops - 1)
        }
    }

    /**
     * Same GET, but THROUGH the AJKVPN tunnel (the server opens the connection to the panel, so the panel sees the VPN server's IP and the
     * phone's carrier / DNS is not involved). AJKVPN is excluded from its own tunnel, so a local loopback relay carries the bytes
     * between a normal socket (for TLS) and the tunnel flow.
     */
    fun getViaTunnel(u: URL, headers: Map<String, String>, ctx: SSLContext?, verify: Boolean, connectMs: Int, readMs: Int, maxBytes: Int, hops: Int = 3): Reply {
        val up = AjkVpnService.instance?.tunnel() ?: throw IOException("tunnel is not running")
        val host = u.host
        val port = if (u.port > 0) u.port else 443
        val tun = try { up.openTcp(host, port) } catch (e: IOException) { throw IOException("tunnel open failed: " + (e.message ?: "")) }
        val lo = InetAddress.getByName("127.0.0.1")
        val srv = java.net.ServerSocket(0, 1, lo)
        val local = Socket()
        var peer: Socket? = null
        try {
            // the server's connect status (panel reachable from the VPN server?) must arrive before we start TLS
            var fail: IOException? = null
            val t0 = Thread { try { tun.awaitConnected() } catch (e: IOException) { fail = e } }
            t0.isDaemon = true; t0.start(); t0.join(connectMs.toLong())
            if (t0.isAlive) throw IOException("tunnel timed out reaching the panel")
            fail?.let { throw IOException("the VPN server could not reach the panel") }
            local.connect(InetSocketAddress(lo, srv.localPort), 3000)
            srv.soTimeout = 3000
            val pr: Socket = srv.accept()
            peer = pr
            srv.close()
            Thread({                                            // TLS -> tunnel
                try {
                    val ins = pr.getInputStream(); val buf = ByteArray(8192)
                    while (true) { val n = ins.read(buf); if (n < 0) break; tun.write(buf, 0, n) }
                    tun.shutdownOutput()
                } catch (e: Exception) { try { pr.close() } catch (x: IOException) { } }
            }, "ajk-sub-up").apply { isDaemon = true }.start()
            Thread({                                            // tunnel -> TLS
                try {
                    val out = pr.getOutputStream()
                    while (true) { val d = tun.read() ?: break; out.write(d); out.flush() }
                    try { pr.shutdownOutput() } catch (x: IOException) { }
                } catch (e: Exception) { try { pr.close() } catch (x: IOException) { } }
            }, "ajk-sub-down").apply { isDaemon = true }.start()
            return talk(local, u, headers, ctx, verify, readMs, maxBytes, "tunnel") { next ->
                if (hops <= 0) throw IOException("too many redirects")
                getViaTunnel(next, headers, ctx, verify, connectMs, readMs, maxBytes, hops - 1)
            }
        } finally {
            try { tun.close() } catch (e: Exception) { }
            try { peer?.close() } catch (e: IOException) { }
            try { local.close() } catch (e: IOException) { }
            try { srv.close() } catch (e: IOException) { }
        }
    }

    /** TLS + GET + answer on an already connected [sock]; closes it at the end. [follow] opens the next URL of a redirect. */
    private fun talk(sock: Socket, u: URL, headers: Map<String, String>, ctx: SSLContext?, verify: Boolean, readMs: Int, maxBytes: Int,
                     note: String, follow: (URL) -> Reply): Reply {
        val host = u.host
        val port = if (u.port > 0) u.port else 443
        try {
            sock.soTimeout = readMs
            val f = (ctx ?: SSLContext.getDefault()).socketFactory
            val ss = f.createSocket(sock, host, port, true) as SSLSocket
            ss.useClientMode = true
            ss.startHandshake()
            if (verify) {
                val ok = javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ss.session)
                if (!ok) throw javax.net.ssl.SSLPeerUnverifiedException("hostname not verified")
            }
            val path = (u.path.ifEmpty { "/" }) + (if (u.query != null) "?" + u.query else "")
            val req = StringBuilder("GET $path HTTP/1.1\r\nHost: $host" + (if (u.port > 0 && u.port != 443) ":" + u.port else "") + "\r\n")
            for ((k, v) in headers) req.append(k).append(": ").append(v.replace("\r", " ").replace("\n", " ")).append("\r\n")
            req.append("Accept-Encoding: identity\r\nConnection: close\r\n\r\n")
            ss.outputStream.write(req.toString().toByteArray(Charsets.UTF_8))
            ss.outputStream.flush()
            val r = read(ss.inputStream, maxBytes, note)
            if (r.code in listOf(301, 302, 303, 307, 308)) {
                val loc = r.headers["location"]
                if (loc != null) {
                    val next = try { URL(u, loc) } catch (e: Exception) { null }
                    if (next != null && next.protocol.equals("https", true)) return follow(next)
                }
            }
            return r
        } finally {
            try { sock.close() } catch (e: IOException) { }
        }
    }

    private fun readLine(ins: java.io.InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = ins.read()
            if (c < 0) return if (b.size() == 0) null else b.toString("ISO-8859-1")
            if (c == '\n'.code) return b.toString("ISO-8859-1").trimEnd('\r')
            b.write(c)
            if (b.size() > 16384) throw IOException("header line too long")
        }
    }

    private fun read(ins: java.io.InputStream, max: Int, note: String): Reply {
        val status = readLine(ins) ?: throw IOException("empty answer")
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("bad answer")
        val h = LinkedHashMap<String, String>()
        while (true) {
            val line = readLine(ins) ?: break
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) h[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        val out = ByteArrayOutputStream()
        fun add(buf: ByteArray, n: Int) { out.write(buf, 0, n); if (out.size() > max) throw IOException("Subscription is too large") }
        if (h["transfer-encoding"]?.contains("chunked", true) == true) {
            while (true) {
                val sz = (readLine(ins) ?: break).substringBefore(';').trim().toIntOrNull(16) ?: throw IOException("bad chunk")
                if (sz == 0) break
                var left = sz
                val tmp = ByteArray(8192)
                while (left > 0) {
                    val n = ins.read(tmp, 0, minOf(left, tmp.size))
                    if (n < 0) throw IOException("answer cut")
                    add(tmp, n); left -= n
                }
                readLine(ins)
            }
        } else {
            val len = h["content-length"]?.toLongOrNull()
            val tmp = ByteArray(8192)
            var got = 0L
            while (len == null || got < len) {
                val n = ins.read(tmp)
                if (n < 0) break
                add(tmp, n); got += n
            }
        }
        return Reply(code, h, out.toByteArray(), note)
    }
}
