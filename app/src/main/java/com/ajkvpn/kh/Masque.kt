package com.ajkvpn.kh

import com.ajkvpn.kh.core.AjkClient
import com.ajkvpn.kh.core.ShareProxy
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyFactory
import java.security.Principal
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * "usque" WARP mode: Cloudflare's MASQUE CONNECT-IP over HTTP/2 (TCP), following Diniboy1123/usque (MIT) --http2.
 * phone -> the user's server (TCP) -> TLS with the device certificate -> one CONNECT stream -> DATAGRAM capsules.
 * Needs Android 10+ (ALPN).
 */
class Masque(private val client: AjkClient, key: ByteArray, peerKey: ByteArray,
             private val sink: (ByteArray, Int) -> Unit) : Warp.Link {
    /** Whether a capsule carries the RFC 9484 context id (0) before the IP packet. Flipped if nothing answers. */
    @Volatile var contextId = false
    override val endpoint = 0
    private val priv: PrivateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(key))
    private val pinned = peerKey
    private lateinit var cert: X509Certificate
    private val queue = ArrayBlockingQueue<ByteArray>(512)
    private val up = CountDownLatch(1)
    @Volatile private var running = true
    @Volatile private var sock: Socket? = null
    private var proxy: ShareProxy? = null
    private val lock = Object()
    private var connWindow = 65535L
    private var streamWindow = 65535L

    fun certificate(publicKey: PublicKey) {
        val alg = der(0x30, der(0x06, byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 4, 3, 2)))
        val f = java.text.SimpleDateFormat("yyMMddHHmmss'Z'", java.util.Locale.US)
        f.timeZone = java.util.TimeZone.getTimeZone("UTC")
        val now = System.currentTimeMillis()
        fun time(t: Long) = der(0x17, f.format(java.util.Date(t)).toByteArray())
        val tbs = der(0x30, der(0x02, byteArrayOf(1)) + alg + der(0x30, ByteArray(0)) +
            der(0x30, time(now - 3600_000L) + time(now + 86400_000L)) + der(0x30, ByteArray(0)) + publicKey.encoded)
        val s = Signature.getInstance("SHA256withECDSA").apply { initSign(priv); update(tbs) }.sign()
        val all = der(0x30, tbs + alg + der(0x03, byteArrayOf(0) + s))
        cert = CertificateFactory.getInstance("X.509").generateCertificate(all.inputStream()) as X509Certificate
    }

    private fun der(tag: Int, body: ByteArray): ByteArray {
        val n = body.size
        val len = if (n < 128) byteArrayOf(n.toByte()) else if (n < 256) byteArrayOf(0x81.toByte(), n.toByte())
            else byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        return byteArrayOf(tag.toByte()) + len + body
    }

    override fun connect(timeoutMs: Long): Boolean {
        Thread({ run() }, "ajk-masque").apply { isDaemon = true }.start()
        return up.await(timeoutMs, TimeUnit.MILLISECONDS) && running
    }

    private fun run() {
        while (running) {
            try { session() } catch (e: Exception) { android.util.Log.w("AjkVpn", "usque: ${e.message}") }
            sock?.close()
            if (running) try { Thread.sleep(1000) } catch (e: InterruptedException) { return }
        }
    }

    private fun tls(): SSLSocket {
        val p = proxy ?: ShareProxy(client, "127.0.0.1", 0) { _, remote -> remote.isLoopbackAddress }.also { proxy = it }
        val raw = Socket()
        sock = raw
        raw.connect(InetSocketAddress("127.0.0.1", p.port()), 5000)
        raw.soTimeout = 15000
        raw.getOutputStream().write("CONNECT $HOST:443 HTTP/1.1\r\nHost: $HOST:443\r\n\r\n".toByteArray())
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val c = raw.getInputStream().read()
            if (c < 0 || head.length > 4096) throw IOException("server closed the connection")
            head.append(c.toChar())
        }
        if (!head.contains(" 200")) throw IOException("server could not reach Cloudflare")
        val keys = object : X509ExtendedKeyManager() {
            override fun chooseClientAlias(t: Array<out String>?, i: Array<out Principal>?, s: Socket?) = "d"
            override fun chooseEngineClientAlias(t: Array<out String>?, i: Array<out Principal>?, e: SSLEngine?) = "d"
            override fun getClientAliases(t: String?, i: Array<out Principal>?) = arrayOf("d")
            override fun getServerAliases(t: String?, i: Array<out Principal>?): Array<String>? = null
            override fun chooseServerAlias(t: String?, i: Array<out Principal>?, s: Socket?): String? = null
            override fun getCertificateChain(a: String?) = arrayOf(cert)
            override fun getPrivateKey(a: String?) = priv
        }
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) = throw CertificateException()
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {
                if (c?.firstOrNull()?.publicKey?.encoded?.contentEquals(pinned) != true) throw CertificateException("wrong Cloudflare key")
            }
            override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(arrayOf(keys), arrayOf(trust), null) }
        val s = ctx.socketFactory.createSocket(raw, SNI, 443, true) as SSLSocket
        if (android.os.Build.VERSION.SDK_INT >= 29) s.sslParameters = s.sslParameters.apply { applicationProtocols = arrayOf("h2") }
        s.startHandshake()
        return s
    }

    private fun session() {
        val s = tls()
        val input = DataInputStream(BufferedInputStream(s.inputStream, 65536))
        val out = s.outputStream
        synchronized(lock) { connWindow = 65535L; streamWindow = 65535L }
        var initial = 65535L
        queue.clear()
        out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray())
        frame(out, 4, 0, 0, byteArrayOf(0, 4) + int(WINDOW))          // SETTINGS: initial stream window
        frame(out, 8, 0, 0, int(WINDOW - 65535))
        val h = ByteArrayOutputStream()
        fun str(v: String) { h.write(v.length); h.write(v.toByteArray()) }
        h.write(2); str("CONNECT")
        h.write(1); str("cloudflareaccess.com:443")
        h.write(0); str("cf-connect-proto"); str("cf-connect-ip")
        h.write(0); str("pq-enabled"); str("false")
        frame(out, 1, 4, 1, h.toByteArray())                          // HEADERS, end of headers
        var writer: Thread? = null
        var buf = ByteArray(0)
        var used = 0                                                  // bytes received, not yet credited back
        try {
            while (running) {
                val len = (input.readUnsignedByte() shl 16) or input.readUnsignedShort()
                val type = input.readUnsignedByte()
                val flags = input.readUnsignedByte()
                val id = input.readInt() and 0x7fffffff
                if (len > 1 shl 20) throw IOException("bad frame")
                val d = ByteArray(len).also { input.readFully(it) }
                when (type) {
                    1 -> if (id == 1) {
                        if (d.isEmpty() || d[0] != 0x88.toByte()) throw IOException("Cloudflare refused the tunnel")
                        s.soTimeout = 0
                        writer = Thread({ writeLoop(out) }, "ajk-masque-tx").apply { isDaemon = true; start() }
                        up.countDown()
                    }
                    0 -> if (id == 1) {
                        used += len
                        if (used > WINDOW / 4) { frame(out, 8, 0, 0, int(used)); frame(out, 8, 0, 1, int(used)); used = 0 }
                        buf += d
                        buf = capsules(buf)
                        if (flags and 1 != 0) return
                    }
                    4 -> if (flags and 1 == 0) {
                        var i = 0
                        while (i + 6 <= len) {
                            if (d[i + 1].toInt() == 4 && d[i].toInt() == 0) {
                                val v = read32(d, i + 2)
                                synchronized(lock) { streamWindow += v - initial }
                                initial = v
                            }
                            i += 6
                        }
                        frame(out, 4, 1, 0, ByteArray(0))
                    }
                    6 -> if (flags and 1 == 0) frame(out, 6, 1, 0, d)
                    8 -> if (len == 4) synchronized(lock) { if (id == 0) connWindow += read32(d, 0) else if (id == 1) streamWindow += read32(d, 0) }
                    3, 7 -> return                                    // RST_STREAM, GOAWAY
                }
            }
        } finally {
            writer?.interrupt()
        }
    }

    /** Handles every whole capsule in [b], returns what is left. */
    private fun capsules(b: ByteArray): ByteArray {
        var i = 0
        fun varint(): Long {
            if (i >= b.size) return -1
            val n = 1 shl ((b[i].toInt() and 0xff) shr 6)
            if (i + n > b.size) return -1
            var v = (b[i++].toInt() and 0x3f).toLong()
            repeat(n - 1) { v = (v shl 8) or (b[i++].toInt() and 0xff).toLong() }
            return v
        }
        while (true) {
            val start = i
            val type = varint()
            val len = varint()
            if (type < 0 || len < 0 || len > b.size - i) return b.copyOfRange(start, b.size)
            if (len > 65535) throw IOException("bad capsule")
            var from = i
            i += len.toInt()
            if (type == 0L && from < i) {
                if (b[from].toInt() == 0) { from++; contextId = true }
                if (from < i) b.copyOfRange(from, i).let { sink(it, it.size) }
            }
        }
    }

    private fun writeLoop(out: OutputStream) {
        try {
            while (running) {
                val p = queue.take()
                val n = p.size + if (contextId) 1 else 0
                val c = ByteArrayOutputStream(n + 3)
                c.write(0)                                            // DATAGRAM capsule
                if (n < 64) c.write(n) else { c.write(0x40 or (n shr 8)); c.write(n and 0xff) }
                if (contextId) c.write(0)
                c.write(p)
                val d = c.toByteArray()
                val room = synchronized(lock) {
                    if (connWindow < d.size || streamWindow < d.size) false
                    else { connWindow -= d.size; streamWindow -= d.size; true }
                }
                if (room) frame(out, 0, 0, 1, d)                      // no window: dropped, like a lossy link
            }
        } catch (e: InterruptedException) {
        } catch (e: IOException) {
            sock?.close()
        }
    }

    private fun frame(out: OutputStream, type: Int, flags: Int, id: Int, d: ByteArray) {
        val f = byteArrayOf((d.size shr 16).toByte(), (d.size shr 8).toByte(), d.size.toByte(), type.toByte(), flags.toByte()) + int(id) + d
        synchronized(out) { out.write(f); out.flush() }
    }

    private fun int(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun read32(d: ByteArray, i: Int) = (0..3).fold(0L) { a, k -> (a shl 8) or (d[i + k].toInt() and 0xff).toLong() }

    override fun send(p: ByteArray, len: Int) { if (len <= 1500) queue.offer(p.copyOf(len)) }
    override fun reconnect() { sock?.close() }
    override fun stop() {
        running = false
        up.countDown()
        sock?.close()
        proxy?.stop()
    }

    private companion object {
        const val HOST = "162.159.198.2"
        const val SNI = "consumer-masque.cloudflareclient.com"
        const val WINDOW = 8 shl 20
    }
}
