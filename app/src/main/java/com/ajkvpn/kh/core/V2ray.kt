package com.ajkvpn.kh.core

import java.io.*
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

/** VMess AEAD KDF: HMAC nested over HMAC, starting from HMAC-SHA256("VMess AEAD KDF"). */
private fun kdf(key: ByteArray, vararg path: ByteArray): ByteArray {
    var h: (ByteArray) -> ByteArray = ::sha
    for (k in listOf("VMess AEAD KDF".toByteArray(), *path)) {
        val inner = h
        val kk = if (k.size > 64) inner(k) else k
        val block = kk.copyOf(64)
        h = { m ->
            inner(ByteArray(64) { (block[it].toInt() xor 0x5c).toByte() } +
                inner(ByteArray(64) { (block[it].toInt() xor 0x36).toByte() } + m))
        }
    }
    return h(key)
}

private fun gcm(mode: Int, key: ByteArray, iv: ByteArray, data: ByteArray, aad: ByteArray? = null): ByteArray {
    val c = Cipher.getInstance("AES/GCM/NoPadding")
    c.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
    if (aad != null) c.updateAAD(aad)
    return c.doFinal(data)
}

private const val ENC = Cipher.ENCRYPT_MODE
private const val DEC = Cipher.DECRYPT_MODE

/** One VLESS or VMess connection over TCP / TLS / WebSocket. No library. */
internal class V2Conn private constructor(private val p: Profile) {
    private lateinit var readExact: (ByteArray) -> Unit
    private lateinit var readSome: () -> ByteArray?
    private lateinit var send: (ByteArray) -> Unit
    private lateinit var closer: () -> Unit
    private var low: () -> Unit = {}
    private var sock: (Boolean) -> java.net.Socket? = { null }
    private var udp = false
    private val vmess = p.proto == "vmess"
    private val rnd = SecureRandom()
    private val key = ByteArray(16).also { rnd.nextBytes(it) }
    private val iv = ByteArray(16).also { rnd.nextBytes(it) }
    private val respKey = sha(key).copyOf(16)
    private val respIv = sha(iv).copyOf(16)
    private val verify = rnd.nextInt(256).toByte()
    private var sent = 0
    private var received = 0
    private var started = false

    private fun connect() {
        when (p.net) {
            "ws" -> {
                val w = WsStream.open(p)
                readExact = { w.readFully(it, 0, it.size) }
                readSome = { w.readSome() }
                send = { w.write(it, 0, it.size) }
                closer = { w.close() }
                low = { w.lowLatency() }
                sock = { up -> w.socket(up) }
            }
            "httpupgrade" -> {
                val h = HttpUpgradeStream.open(p)
                readExact = { h.readFully(it, 0, it.size) }
                readSome = { h.readSome() }
                send = { h.write(it, 0, it.size) }
                closer = { h.close() }
                low = { h.lowLatency() }
                sock = { up -> h.socket(up) }
            }
            "grpc" -> {
                val g = GrpcStream.open(p)
                readExact = { g.readFully(it, 0, it.size) }
                readSome = { g.readSome() }
                send = { g.write(it, 0, it.size) }
                closer = { g.close() }
                low = { g.lowLatency() }
                sock = { up -> g.socket(up) }
            }
            "xhttp", "splithttp" -> {
                val x = V2XhttpStream.open(p)
                readExact = { x.readFully(it, 0, it.size) }
                readSome = { x.readSome() }
                send = { x.write(it, 0, it.size) }
                closer = { x.close() }
                low = { x.lowLatency() }
                sock = { up -> x.socket(up) }
            }
            else -> {
                val s = Transport.connect(p)
                s.soTimeout = 0
                val i = DataInputStream(s.getInputStream())
                val o = s.getOutputStream()
                readExact = { i.readFully(it) }
                var size = 16384                                  // full buffers = a fast download: larger ones, fewer calls
                readSome = {
                    val b = ByteArray(size)
                    val n = i.read(b)
                    size = if (n == b.size) 65536 else if (n < 16384) 16384 else size
                    if (n <= 0) null else if (n == b.size) b else b.copyOf(n)
                }
                send = { o.write(it); o.flush() }
                closer = { s.close() }
                low = { Transport.lowLatency(s) }
                sock = { s }
            }
        }
    }

    private fun connectRaw(st: Stream) {
        val inp = object : InputStream() {
            override fun read(): Int {
                val b = ByteArray(1)
                return try { st.readFully(b, 0, 1); b[0].toInt() and 0xff } catch (e: Exception) { -1 }
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len <= 0) return 0
                return try { st.readFully(b, off, 1); 1 } catch (e: Exception) { -1 }
            }
        }
        val din = DataInputStream(BufferedInputStream(inp, 65536))
        readExact = { din.readFully(it) }
        readSome = {
            val b = ByteArray(16384)
            val n = din.read(b)
            if (n <= 0) null else b.copyOf(n)
        }
        send = { st.write(it, 0, it.size) }
        closer = { st.close() }
    }

    private fun take(n: Int) = ByteArray(n).also { readExact(it) }

    private fun address(o: ByteArrayOutputStream, host: String, port: Int) {
        o.write(port shr 8); o.write(port and 255)
        val a = Socks5.address(host)
        o.write(when (a[0].toInt()) { 1 -> 1; 3 -> 2; else -> 3 })
        o.write(a, 1, a.size - 1)
    }

    private fun request(host: String, port: Int) {
        val id = uuid(p.secret)
        val h = ByteArrayOutputStream()
        val cmd = if (udp) 2 else 1
        if (!vmess) {
            h.write(0); h.write(id); h.write(0); h.write(cmd)
            address(h, host, port)
            send(h.toByteArray())
            return
        }
        h.write(1); h.write(iv); h.write(key)
        h.write(verify.toInt()); h.write(1); h.write(3); h.write(0); h.write(cmd)   // chunked, AES-128-GCM
        address(h, host, port)
        var f = 0x811c9dc5.toInt()
        for (b in h.toByteArray()) f = (f xor (b.toInt() and 255)) * 16777619
        DataOutputStream(h).writeInt(f)
        val plain = h.toByteArray()

        val cmdKey = MessageDigest.getInstance("MD5").digest(id + "c48619fe-8f02-49e0-b9e9-edf763e17e21".toByteArray())
        val a = ByteArrayOutputStream()
        val d = DataOutputStream(a)
        d.writeLong(System.currentTimeMillis() / 1000)
        d.writeInt(rnd.nextInt())
        d.writeInt(CRC32().apply { update(a.toByteArray()) }.value.toInt())
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(ENC, SecretKeySpec(kdf(cmdKey, "AES Auth ID Encryption".toByteArray()).copyOf(16), "AES"))
        val auth = ecb.doFinal(a.toByteArray())
        val nonce = ByteArray(8).also { rnd.nextBytes(it) }
        fun k(label: String, n: Int) = kdf(cmdKey, label.toByteArray(), auth, nonce).copyOf(n)
        val len = byteArrayOf((plain.size shr 8).toByte(), plain.size.toByte())
        send(auth +
            gcm(ENC, k("VMess Header AEAD Key_Length", 16), k("VMess Header AEAD Nonce_Length", 12), len, auth) +
            nonce +
            gcm(ENC, k("VMess Header AEAD Key", 16), k("VMess Header AEAD Nonce", 12), plain, auth))
    }

    private fun chunkIv(base: ByteArray, n: Int) = base.copyOf(12).also { it[0] = (n shr 8).toByte(); it[1] = n.toByte() }

    @Synchronized
    fun write(b: ByteArray, off: Int, len: Int) {
        val end = off + len
        if (!vmess && !udp) {
            // plain VLESS stream: no framing, the whole write goes out as one TLS record / WebSocket frame
            if (len > 0) send(if (off == 0 && len == b.size) b else b.copyOfRange(off, end))
            return
        }
        // VMess chunks (<= 8192 bytes each) and UDP datagrams are gathered and sent with ONE write, so a 16 KB
        // upload batch costs one WebSocket frame / flush instead of one per chunk.
        // The chunk size is bounded by what is LEFT in [b] (it used to be min(len, 8192) for every chunk, which
        // read past the end of the buffer on the second chunk of any write above 8192 bytes: the connection died).
        val out = ByteArrayOutputStream(len + 64)
        var at = off
        do {
            val n = if (udp) len else minOf(end - at, 8192)
            var part = b.copyOfRange(at, at + n)
            if (vmess) {
                // the 2-byte counter wraps after 65536 chunks: stop rather than reuse a nonce
                if (sent > 65535) throw IOException("VMess chunk limit reached")
                part = gcm(ENC, key, chunkIv(iv, sent++), part)
            }
            out.write(part.size shr 8)
            out.write(part.size and 255)
            out.write(part)
            at += n
        } while (at < end)
        send(out.toByteArray())
    }

    /** Several UDP datagrams in ONE write: one XHTTP request / WebSocket frame instead of one each. */
    @Synchronized
    fun writeMany(l: List<ByteArray>) {
        val out = ByteArrayOutputStream(l.sumOf { it.size + 18 })
        for (d in l) {
            var part = d
            if (vmess) {
                if (sent > 65535) throw IOException("VMess chunk limit reached")
                part = gcm(ENC, key, chunkIv(iv, sent++), d)
            }
            out.write(part.size shr 8)
            out.write(part.size and 255)
            out.write(part)
        }
        send(out.toByteArray())
    }

    /** VMess end-of-stream marker is an empty chunk. */
    fun finish() { if (vmess) write(ByteArray(0), 0, 0) }

    private fun response() {
        if (!vmess) {
            val h = take(2)
            if (h[0].toInt() != 0) throw IOException("Bad VLESS response")
            take(h[1].toInt() and 255)
            return
        }
        fun k(label: String, base: ByteArray, n: Int) = kdf(base, label.toByteArray()).copyOf(n)
        val l = gcm(DEC, k("AEAD Resp Header Len Key", respKey, 16), k("AEAD Resp Header Len IV", respIv, 12), take(18))
        val n = ((l[0].toInt() and 255) shl 8) or (l[1].toInt() and 255)
        val h = gcm(DEC, k("AEAD Resp Header Key", respKey, 16), k("AEAD Resp Header IV", respIv, 12), take(n + 16))
        if (h[0] != verify) throw IOException("Bad VMess response")
    }

    /** Next chunk / datagram, null at end of stream. */
    fun read(): ByteArray? = try {
        if (!started) { response(); started = true }
        if (!vmess && !udp) readSome() else {
            val l = take(2)
            val n = ((l[0].toInt() and 255) shl 8) or (l[1].toInt() and 255)
            var d = take(n)
            if (vmess) d = gcm(DEC, respKey, chunkIv(respIv, received++), d)
            if (d.isEmpty()) null else d
        }
    } catch (e: EOFException) {
        null
    } catch (e: java.security.GeneralSecurityException) {
        throw IOException("VMess decrypt failed")
    }

    fun close() = closer()

    /** Game / call traffic: see [Stream.lowLatency]. */
    fun lowLatency() = low()

    /** See [Stream.socket]. */
    fun socket(up: Boolean): java.net.Socket? = sock(up)

    /** The VLESS / VMess request on a connection made by [dial]. Closes it on failure. */
    @Throws(IOException::class)
    fun begin(udp: Boolean, host: String, port: Int) {
        this.udp = udp
        try { request(host, port) } catch (e: Exception) { close(); throw IOException(e.message) }
    }

    companion object {
        @JvmStatic
        fun uuid(s: String): ByteArray {
            val h = s.trim().replace("-", "")
            require(h.matches(Regex("[0-9a-fA-F]{32}"))) { "V2RAY needs a UUID" }
            return ByteArray(16) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }

        @JvmStatic
        fun open(p: Profile, udp: Boolean, host: String, port: Int): V2Conn {
            val c = dial(p)
            c.begin(udp, host, port)
            return c
        }

        /** TCP + TLS + transport handshake only: the target is named later by [begin]. */
        @JvmStatic
        fun dial(p: Profile): V2Conn = V2Conn(p).also { it.connect() }

        /** vless:// URL or vmess://base64(JSON) -> internal ajk:// link. */
        @JvmStatic
        fun toAjk(link: String): String {
            val p = Profile()
            p.type = Profile.TYPE_V2RAY
            var tls = ""
            var net = "tcp"
            if (link.startsWith("vmess://", true)) {
                val raw = link.substring(8).substringBefore('#').trim().replace('-', '+').replace('_', '/').trimEnd('=')
                val j = org.json.JSONObject(String(android.util.Base64.decode(raw, android.util.Base64.DEFAULT)))
                require(j.optString("aid", "0").let { it == "0" || it == "" }) { "VMess alterId must be 0" }
                require(j.optString("type", "none").let { it == "none" || it == "" }) { "VMess header obfuscation is not supported" }
                p.proto = "vmess"
                p.address = j.getString("add"); p.port = j.getString("port").toInt(); p.secret = j.getString("id")
                net = j.optString("net", "tcp"); tls = j.optString("tls")
                p.host = j.optString("host"); p.sni = j.optString("sni"); p.path = j.optString("path", "/")
                p.name = j.optString("ps", "V2RAY")
            } else {
                val u = java.net.URI(link.substringBefore('#').trim())
                val q = (u.rawQuery ?: "").split('&').filter { '=' in it }
                    .associate { it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8") }
                // flow is always "none": an xtls-rprx-* flow in the link is ignored, plain VLESS is used
                p.proto = "vless"
                p.address = u.host.trim('[', ']'); p.port = u.port; p.secret = u.userInfo
                net = q["type"] ?: "tcp"; tls = q["security"] ?: ""
                p.host = q["host"] ?: ""; p.sni = q["sni"] ?: ""
                p.path = q["path"] ?: q["serviceName"] ?: "/"
                if (net == "grpc" && q["serviceName"] != null) p.path = q["serviceName"] ?: ""
                p.name = java.net.URLDecoder.decode(link.substringAfter('#', "V2RAY").replace("+", "%2B"), "UTF-8")
            }
            p.net = if (net == "raw" || net == "") "tcp" else net
            require(tls == "" || tls == "none" || tls == "tls") { "Only TLS or no security is supported" }
            p.security = if (tls == "tls") "tls" else "none"
            // TLS server with an SNI but no host: the host is filled from the SNI (grpc authority, ws / xhttp Host header)
            if (p.security == "tls" && p.host.isBlank() && p.sni.isNotBlank()) p.host = p.sni
            if (p.path.isEmpty()) p.path = "/"
            return p.toLink()
        }
    }
}
