package com.ajkvpn.kh

import android.content.Context
import android.util.Base64
import com.ajkvpn.kh.core.AjkClient
import com.ajkvpn.kh.core.DataPlane
import com.ajkvpn.kh.core.Pkt
import com.ajkvpn.kh.core.ShareProxy
import com.ajkvpn.kh.core.UdpTunnel
import com.ajkvpn.kh.core.WarpKeys
import com.ajkvpn.kh.core.WebCheck
import com.ajkvpn.kh.core.WireGuard
import org.json.JSONObject
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Settings > Cloudflare WARP: phone -> the user's server -> WARP -> internet, so websites see a Cloudflare address.
 * The free WARP device is signed up on the first use (its key stays on the phone, encrypted). Sign-up request as in
 * shahradelahi/cloudflare-warp (MIT). Not affiliated with Cloudflare.
 */
object Warp {
    private const val API = "https://api.cloudflareclient.com/v0a1922/reg"
    private const val PREFS = "ajkvpn_warp"
    private const val KEY_ID = "device"
    private const val KEY_AT = "at"
    private const val KEY_EP = "endpoint"
    const val MTU = 1280
    private const val GOOD_KBPS = 300
    private val SITES = listOf("speed.cloudflare.com" to "/__down?bytes=300000", "cachefly.cachefly.net" to "/10mb.test")
    val DNS = listOf("1.1.1.1", "1.0.0.1")

    private val endpoints = listOf("162.159.192.1" to 2408, "162.159.195.1" to 500, "188.114.96.1" to 1701, "188.114.97.1" to 4500)

    interface Link {
        val endpoint: Int
        fun connect(timeoutMs: Long): Boolean
        fun send(p: ByteArray, len: Int)
        fun reconnect()
        fun stop()
    }

    private class Wg(private val w: WireGuard) : Link {
        override val endpoint get() = w.endpoint
        override fun connect(timeoutMs: Long) = w.connect(timeoutMs)
        override fun send(p: ByteArray, len: Int) { w.send(p, len) }
        override fun reconnect() { w.reconnect() }
        override fun stop() { w.stop() }
    }

    class Device(val priv: ByteArray, val peer: ByteArray, val clientId: ByteArray, val address: String)

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load(ctx: Context): Device? = try {
        SecureStore.decrypt(prefs(ctx).getString(KEY_ID, null))?.let { parse(JSONObject(it)) }
    } catch (e: Exception) { null }

    private fun parse(o: JSONObject): Device {
        val d = Device(b64(o.getString("priv")), b64(o.getString("peer")), b64(o.getString("cid")), o.getString("v4"))
        if (d.priv.size != 32 || d.peer.size != 32 || d.clientId.size != 3 || !Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(d.address))
            throw IOException("Cloudflare WARP sign-up: unexpected answer")
        return d
    }

    private fun b64(s: String) = Base64.decode(s, Base64.DEFAULT)
    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)

    /** The saved device, or a new one. Through the server first: on a zero-data plan nothing else is reachable. */
    private fun device(ctx: Context, client: AjkClient): Device {
        load(ctx)?.let { return it }
        val priv = WarpKeys.newPrivate()
        val o = try {
            val p = ShareProxy(client, "127.0.0.1", 0) { _, remote -> remote.isLoopbackAddress }
            try { register(priv, Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", p.port()))) } finally { p.stop() }
        } catch (e: Exception) {
            try { register(priv, Proxy.NO_PROXY) } catch (e2: Exception) { throw IOException("Cloudflare WARP sign-up failed: ${e.message}") }
        }
        val d = parse(o)
        prefs(ctx).edit().putString(KEY_ID, SecureStore.encrypt(o.toString())).putLong(KEY_AT, System.currentTimeMillis()).apply()
        return d
    }

    private fun register(priv: ByteArray, proxy: Proxy): JSONObject {
        val body = JSONObject()
            .put("install_id", "").put("fcm_token", "").put("tos", timestamp()).put("key", b64(WarpKeys.publicOf(priv)))
            .put("type", "Android").put("model", "PC").put("locale", "en_US").put("warp_enabled", true)
            .toString().toByteArray(Charsets.UTF_8)
        val c = URL(API).openConnection(proxy) as HttpsURLConnection
        try {
            c.sslSocketFactory = Tls12(c.sslSocketFactory)      // Cloudflare's sign-up refuses other TLS versions
            c.requestMethod = "POST"
            c.connectTimeout = 10_000
            c.readTimeout = 10_000
            c.doOutput = true
            c.setFixedLengthStreamingMode(body.size)
            c.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            c.setRequestProperty("User-Agent", "okhttp/3.12.1")
            c.setRequestProperty("CF-Client-Version", "a-6.30-3596")
            c.outputStream.use { it.write(body) }
            if (c.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${c.responseCode}")
            val r = JSONObject(c.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)).let { it.optJSONObject("result") ?: it }
            val conf = r.getJSONObject("config")
            return JSONObject()
                .put("priv", b64(priv))
                .put("peer", conf.getJSONArray("peers").getJSONObject(0).getString("public_key"))
                .put("cid", conf.getString("client_id"))
                .put("v4", conf.getJSONObject("interface").getJSONObject("addresses").getString("v4").substringBefore('/'))
        } finally {
            c.disconnect()
        }
    }

    private fun timestamp(): String {
        val f = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
        f.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return f.format(java.util.Date())
    }

    private class Tls12(private val f: SSLSocketFactory) : SSLSocketFactory() {
        private fun only(s: Socket): Socket { (s as? SSLSocket)?.enabledProtocols = arrayOf("TLSv1.2"); return s }
        override fun getDefaultCipherSuites(): Array<String> = f.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = f.supportedCipherSuites
        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket = only(f.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String?, port: Int): Socket = only(f.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, l: InetAddress?, lp: Int): Socket = only(f.createSocket(host, port, l, lp))
        override fun createSocket(host: InetAddress?, port: Int): Socket = only(f.createSocket(host, port))
        override fun createSocket(host: InetAddress?, port: Int, l: InetAddress?, lp: Int): Socket = only(f.createSocket(host, port, l, lp))
    }

    /** Signs up when needed and waits for WARP's answer (blocking). */
    fun connect(ctx: Context, client: AjkClient): Plane {
        if (Store.warpUsque) return usque(ctx, client)
        val d = device(ctx, client)
        val first = prefs(ctx).getInt(KEY_EP, 0)
        val p = Plane(d.address) { sink -> Wg(WireGuard(d.priv, d.peer, d.clientId, endpoints, first, { h, port -> Udp(client.openUdp(h, port)) }, sink)) }
        // "Connected" only when a website name really came back through WARP, not after the handshake alone
        if (p.wg.connect(22_000) && p.online(15_000)) {
            prefs(ctx).edit().putInt(KEY_EP, p.wg.endpoint).apply()
            return p
        }
        p.stop()
        // a device that Cloudflare deleted never gets an answer: sign up again next time (not for a fresh one)
        if (System.currentTimeMillis() - prefs(ctx).getLong(KEY_AT, 0L) > 24 * 3600_000L) prefs(ctx).edit().clear().apply()
        throw IOException("Cloudflare WARP did not answer through this server. Turn it off in Settings or try another server")
    }

    private const val KEY_USQUE = "usque"

    private fun usque(ctx: Context, client: AjkClient): Plane {
        if (android.os.Build.VERSION.SDK_INT < 29) throw IOException("usque needs Android 10 or newer. Choose WARP in Settings")
        val saved = try { SecureStore.decrypt(prefs(ctx).getString(KEY_USQUE, null))?.let { JSONObject(it) } } catch (e: Exception) { null }
        val o = saved ?: try {
            val p = ShareProxy(client, "127.0.0.1", 0) { _, remote -> remote.isLoopbackAddress }
            try { enroll(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", p.port()))) } finally { p.stop() }
        } catch (e: Exception) {
            try { enroll(Proxy.NO_PROXY) } catch (e2: Exception) { throw IOException("usque sign-up failed: ${e.message}") }
        }.also { prefs(ctx).edit().putString(KEY_USQUE, SecureStore.encrypt(it.toString())).apply() }
        var link: Masque? = null
        val p = Plane(o.getString("v4")) { sink ->
            Masque(client, b64(o.getString("priv")), b64(o.getString("peer")), sink).also {
                it.certificate(java.security.KeyFactory.getInstance("EC").generatePublic(java.security.spec.X509EncodedKeySpec(b64(o.getString("pub")))))
                link = it
            }
        }
        // the second try uses the other packet framing
        if (p.wg.connect(20_000) && (p.online(8_000) || run { link!!.contextId = !link!!.contextId; p.online(8_000) })) return p
        p.stop()
        throw IOException("usque did not answer through this server. Choose WARP or Off in Settings")
    }

    /** usque "register": make an account, then enroll an ECDSA P-256 key for MASQUE. */
    private fun enroll(proxy: Proxy): JSONObject {
        val base = "https://api.cloudflareclient.com/v0a4471/reg"
        fun call(url: String, method: String, token: String?, body: JSONObject): JSONObject {
            val c = URL(url).openConnection(proxy) as HttpsURLConnection
            try {
                c.requestMethod = method
                c.connectTimeout = 10_000
                c.readTimeout = 10_000
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                c.setRequestProperty("User-Agent", "WARP for Android")
                c.setRequestProperty("CF-Client-Version", "a-6.35-4471")
                if (token != null) c.setRequestProperty("Authorization", "Bearer $token")
                c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                if (c.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${c.responseCode}")
                return JSONObject(c.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)).let { it.optJSONObject("result") ?: it }
            } finally {
                c.disconnect()
            }
        }
        val serial = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val a = call(base, "POST", null, JSONObject()
            .put("key", b64(WarpKeys.publicOf(WarpKeys.newPrivate()))).put("install_id", "").put("fcm_token", "")
            .put("tos", timestamp()).put("model", "PC").put("serial_number", serial).put("os_version", "")
            .put("key_type", "curve25519").put("tunnel_type", "wireguard").put("locale", "en_US"))
        val pair = java.security.KeyPairGenerator.getInstance("EC")
            .apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val conf = call("$base/${a.getString("id")}", "PATCH", a.getString("token"), JSONObject()
            .put("key", b64(pair.public.encoded)).put("key_type", "secp256r1").put("tunnel_type", "masque")).getJSONObject("config")
        val pem = conf.getJSONArray("peers").getJSONObject(0).getString("public_key")
        return JSONObject()
            .put("priv", b64(pair.private.encoded)).put("pub", b64(pair.public.encoded))
            .put("peer", pem.lines().filter { !it.startsWith("-----") }.joinToString(""))
            .put("v4", conf.getJSONObject("interface").getJSONObject("addresses").getString("v4").substringBefore('/'))
    }

    /** Packet engine while WARP is on: the VPN interface's packets go into WireGuard as they are. */
    class Plane(val address: String, make: ((ByteArray, Int) -> Unit) -> Link) : DataPlane {
        private val upBytes = AtomicLong()
        private val downBytes = AtomicLong()
        @Volatile private var out: FileOutputStream? = null

        private val web = WebCheck(ip(address), ip(DNS[0])) { b, n -> wg.send(b, n) }
        private var site: Int? = null

        val wg: Link = make { b, n ->
            val o = out
            if (web.take(b, n)) downBytes.addAndGet(n.toLong())
            else if (o != null) try {
                o.write(b, 0, n)
                downBytes.addAndGet(n.toLong())
            } catch (e: IOException) {
                // interface closed while shutting down
            }
        }

        fun attach(o: FileOutputStream) { out = o }

        /** True as soon as a website name came back through WARP. */
        fun online(timeoutMs: Long): Boolean {
            site = web.resolve(SITES[0].first, timeoutMs) ?: return false
            return true
        }

        /**
         * Loads a small file through WARP (at most 300 KB) until the download, apps included, runs at [GOOD_KBPS].
         * [progress] gets percent and kbps. False = nothing at all arrived. A slow network still ends with true.
         */
        fun internet(alive: () -> Boolean, progress: (Int, Int) -> Unit): Boolean {
            val done = java.util.concurrent.atomic.AtomicBoolean()
            val t0 = System.nanoTime() / 1_000_000
            val loader = Thread({
                try {
                    for ((i, s) in SITES.withIndex()) {
                        if (done.get()) break
                        val a = (if (i == 0) site else web.resolve(s.first, 3_000)) ?: continue
                        if (a != 0) web.download(a, s.first, s.second, 300_000, 8_000) { done.get() }
                    }
                } catch (e: Exception) {
                    // stopping
                }
            }, "ajk-warp-check").apply { isDaemon = true; start() }
            val seen = java.util.ArrayDeque<LongArray>()          // time, bytes: the last 800 ms
            val from = downBytes.get()
            var best = 0
            try {
                while (alive()) {
                    val t = System.nanoTime() / 1_000_000
                    val n = downBytes.get()
                    seen.add(longArrayOf(t, n))
                    while (t - seen.first[0] > 800) seen.removeFirst()
                    val kbps = ((n - seen.first[1]) * 8 / 800).toInt()
                    best = maxOf(best, kbps * 100 / GOOD_KBPS)
                    progress(minOf(best, 100), kbps)
                    if (kbps >= GOOD_KBPS) return true
                    if (n > from && (t - t0 > 12_000 || !loader.isAlive)) return true      // works, only slower
                    if (n == from && t - t0 > 20_000) return false
                    Thread.sleep(100)
                }
                return false
            } finally {
                done.set(true)
            }
        }

        private fun ip(s: String) = s.split('.').fold(0) { a, x -> (a shl 8) or x.toInt() }

        fun input(b: ByteArray, n: Int) {
            if (n < 20 || (b[0].toInt() and 0xf0) != 0x40) return                  // IPv6 is not carried
            // QUIC is refused like without WARP. The app is told so (ICMP port unreachable): it uses TCP at once instead of
            // waiting for QUIC to time out.
            val h = (b[0].toInt() and 15) * 4
            if (b[9].toInt() == 17 && n >= h + 4 && b[h + 2].toInt() == 1 && b[h + 3].toInt() == 0xbb.toByte().toInt()) { refuse(b, n, h); return }
            wg.send(b, n)
            upBytes.addAndGet(n.toLong())
        }

        private fun refuse(b: ByteArray, n: Int, h: Int) {
            val o = out ?: return
            val quoted = minOf(n, h + 8)
            val r = ByteArray(28 + quoted)
            Pkt.ipHeader(r, r.size, 0, 1, Pkt.i32(b, 16), Pkt.i32(b, 12))
            r[20] = 3
            r[21] = 3
            System.arraycopy(b, 0, r, 28, quoted)
            Pkt.p16(r, 22, Pkt.fold(Pkt.sum(0, r, 20, r.size - 20)))
            try { o.write(r) } catch (e: IOException) { /* interface closed */ }
        }

        override fun bytesUp() = upBytes.get()
        override fun bytesDown() = downBytes.get()
        override fun networkChanged(hard: Boolean) = wg.reconnect()
        override fun stop() { out = null; wg.stop() }
    }

    private class Udp(private val t: UdpTunnel) : WireGuard.Wire {
        override fun send(l: List<ByteArray>) = t.sendMany(l)
        override fun recv(): ByteArray? = t.recv()
        override fun close() = t.close()
    }
}
