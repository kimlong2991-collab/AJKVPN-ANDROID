package com.ajkvpn.kh.core

import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/*
 * EZ Tunnel client (EZTunnel 0.16 stream protocol, wire version 1) for the AJKVPN app. The server side is rpanel's EZ inbound.
 *
 *  - the tunnel key (24 symbols + check symbol, "xxxxx-xxxxx-xxxxx-xxxxx-xxxxx") and the keys derived from it
 *  - Noise_IK_25519_ChaChaPoly_BLAKE2s, then EZ's session keys (HKDF-SHA256, salt BLAKE3 of the handshake hash)
 *  - records: u16 big endian length | ChaCha20-Poly1305 ciphertext, key epoch markers (tag 13) and Noise REKEY
 *  - frames: Open, Opened, Data, Eof, Close, Error, Ping, Pong, Credit; many TCP connections and UDP flows per session
 *
 * The carrier is one of the AJK streams (WebSocket, HTTPUpgrade, gRPC, XHTTP): TLS, CDN fronting, proxy payloads and paths
 * work like for AJK. Every byte layout is the one rpanel's ez.rs produces (cross-checked against an independent Python
 * implementation of the protocol).
 */

internal object EzCrypto {
    private val ALPHABET = "0123456789abcdefghjkmnpqrstvwxyz"
    private const val KEY_SYMBOLS = 24

    // ------------------------------------------------------------------ BLAKE3, one chunk (at most 1024 bytes)
    private val B3_IV = intArrayOf(0x6A09E667, 0xBB67AE85.toInt(), 0x3C6EF372, 0xA54FF53A.toInt(),
        0x510E527F, 0x9B05688C.toInt(), 0x1F83D9AB, 0x5BE0CD19)
    private val B3_PERM = intArrayOf(2, 6, 3, 10, 7, 0, 4, 13, 1, 11, 12, 5, 9, 14, 15, 8)

    private fun b3g(s: IntArray, a: Int, b: Int, c: Int, d: Int, mx: Int, my: Int) {
        s[a] = s[a] + s[b] + mx; s[d] = Integer.rotateRight(s[d] xor s[a], 16)
        s[c] = s[c] + s[d]; s[b] = Integer.rotateRight(s[b] xor s[c], 12)
        s[a] = s[a] + s[b] + my; s[d] = Integer.rotateRight(s[d] xor s[a], 8)
        s[c] = s[c] + s[d]; s[b] = Integer.rotateRight(s[b] xor s[c], 7)
    }

    private fun b3compress(cv: IntArray, block: IntArray, len: Int, flags: Int): IntArray {
        val s = intArrayOf(cv[0], cv[1], cv[2], cv[3], cv[4], cv[5], cv[6], cv[7],
            B3_IV[0], B3_IV[1], B3_IV[2], B3_IV[3], 0, 0, len, flags)
        var m = block.copyOf()
        for (round in 0 until 7) {
            b3g(s, 0, 4, 8, 12, m[0], m[1]); b3g(s, 1, 5, 9, 13, m[2], m[3])
            b3g(s, 2, 6, 10, 14, m[4], m[5]); b3g(s, 3, 7, 11, 15, m[6], m[7])
            b3g(s, 0, 5, 10, 15, m[8], m[9]); b3g(s, 1, 6, 11, 12, m[10], m[11])
            b3g(s, 2, 7, 8, 13, m[12], m[13]); b3g(s, 3, 4, 9, 14, m[14], m[15])
            if (round < 6) { val p = IntArray(16); for (i in 0 until 16) p[i] = m[B3_PERM[i]]; m = p }
        }
        for (i in 0 until 8) { s[i] = s[i] xor s[i + 8]; s[i + 8] = s[i + 8] xor cv[i] }
        return s
    }

    @JvmStatic
    fun blake3(vararg parts: ByteArray): ByteArray {
        var total = 0
        for (p in parts) total += p.size
        val data = ByteArray(total)
        var o = 0
        for (p in parts) { System.arraycopy(p, 0, data, o, p.size); o += p.size }
        require(data.size <= 1024) { "blake3: more than one chunk" }
        var cv = B3_IV.copyOf()
        val blocks = if (data.isEmpty()) 1 else (data.size + 63) / 64
        for (i in 0 until blocks) {
            val start = i * 64
            val end = minOf(start + 64, data.size)
            val buf = ByteArray(64)
            if (end > start) System.arraycopy(data, start, buf, 0, end - start)
            val w = IntArray(16)
            for (j in 0 until 16) {
                w[j] = (buf[4 * j].toInt() and 0xff) or ((buf[4 * j + 1].toInt() and 0xff) shl 8) or
                    ((buf[4 * j + 2].toInt() and 0xff) shl 16) or ((buf[4 * j + 3].toInt() and 0xff) shl 24)
            }
            var flags = 0
            if (i == 0) flags = flags or 1
            if (i == blocks - 1) flags = flags or 2 or 8
            val out = b3compress(cv, w, end - start, flags)
            cv = out.copyOf(8)
        }
        val r = ByteArray(32)
        for (j in 0 until 8) for (k in 0 until 4) r[4 * j + k] = (cv[j] ushr (8 * k)).toByte()
        return r
    }

    // ------------------------------------------------------------------ HMAC / HKDF (SHA-256)
    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(if (key.isEmpty()) ByteArray(1) else key, "HmacSHA256"))
        return m.doFinal(data)
    }

    /** HKDF-SHA256, one 32 byte block. (An empty salt would be 32 zero bytes; EZ always has a 32 byte salt.) */
    @JvmStatic
    fun hkdf32(salt: ByteArray, ikm: ByteArray, info: ByteArray): ByteArray {
        val prk = hmacSha256(salt, ikm)
        return hmacSha256(prk, info + byteArrayOf(1))
    }

    // ------------------------------------------------------------------ tunnel key
    private fun checkSymbol(data: String): Char {
        val d = Blake2s.hash("eztunnel tunnel key check\u0000".toByteArray(Charsets.US_ASCII), data.toByteArray(Charsets.US_ASCII))
        return ALPHABET[d[0].toInt() and 31]
    }

    /** The 24 data symbols of a typed key (case, dashes and spaces ignored; o, i, l read as 0, 1, 1). Throws on a typo. */
    @JvmStatic
    fun parseKey(text: String): String {
        val sb = StringBuilder()
        for (ch in text) {
            var c = ch.lowercaseChar()
            if (c == '-' || c == ' ' || c == '\t' || c == '\r' || c == '\n') continue
            if (c == 'o') c = '0'
            if (c == 'i' || c == 'l') c = '1'
            if (ALPHABET.indexOf(c) < 0) throw IllegalArgumentException("EZ tunnel key: only digits and letters a-z (not u); found '$ch'")
            sb.append(c)
        }
        if (sb.length != KEY_SYMBOLS + 1) throw IllegalArgumentException("EZ tunnel key: ${KEY_SYMBOLS + 1} letters and digits expected (five groups of five), found ${sb.length}")
        val data = sb.substring(0, KEY_SYMBOLS)
        if (sb[KEY_SYMBOLS] != checkSymbol(data)) throw IllegalArgumentException("EZ tunnel key has a typo: copy it again from the panel")
        return data
    }

    /** The key as it is shown and stored: five groups of five. */
    @JvmStatic
    fun displayKey(data: String): String = (data + checkSymbol(data)).chunked(5).joinToString("-")

    private fun derive(data: String, purpose: String): ByteArray =
        Blake2s.hash("eztunnel tunnel key v1\u0000".toByteArray(Charsets.US_ASCII), purpose.toByteArray(Charsets.UTF_8),
            byteArrayOf(0), data.toByteArray(Charsets.US_ASCII))

    @JvmStatic fun serverPub(data: String): ByteArray = X25519.publicKey(derive(data, "noise server identity"))

    /** This client's private key: EZTunnel's "noise client identity" with the client's secret mixed in. */
    @JvmStatic fun userPriv(data: String, secret: String): ByteArray = derive(data, "noise client identity/$secret")

    // ------------------------------------------------------------------ Noise IK
    private val NAME = "Noise_IK_25519_ChaChaPoly_BLAKE2s".toByteArray(Charsets.US_ASCII)
    private val DOMAIN = "eztunnel/open-source/stream/epochs/v1".toByteArray(Charsets.US_ASCII)
    const val VERSION = 1
    const val MSG1_LEN = 96
    const val MSG2_LEN = 48

    private fun nonce(n: Long): ByteArray {
        val v = ByteArray(12)
        for (i in 0 until 8) v[4 + i] = (n ushr (8 * i)).toByte()
        return v
    }

    private fun hkdf2(ck: ByteArray, ikm: ByteArray): Array<ByteArray> {
        val t = Blake2s.hmac(ck, ikm)
        val o1 = Blake2s.hmac(t, byteArrayOf(1))
        val o2 = Blake2s.hmac(t, o1 + byteArrayOf(2))
        return arrayOf(o1, o2)
    }

    /** One direction of the transport phase. */
    class Cipher(private var key: ByteArray) {
        private var n = 0L
        private val none = ByteArray(0)
        fun seal(pt: ByteArray): ByteArray { val r = ChaPoly.seal(key, nonce(n), none, pt); n++; return r }
        fun open(ct: ByteArray): ByteArray { val r = ChaPoly.open(key, nonce(n), none, ct); n++; return r }
        /** Noise REKEY: first 32 bytes of ENCRYPT(k, 2^64-1, "", 32 zero bytes). The nonce goes on counting. */
        fun rekey() { key = ChaPoly.seal(key, nonce(-1L), none, ByteArray(32)).copyOf(32) }
    }

    class Traffic(val send: Cipher, val recv: Cipher)

    /** Client side of the handshake. */
    class Initiator(private val sPriv: ByteArray, private val rsPub: ByteArray, private val e: ByteArray = newPrivate()) {
        private var h: ByteArray
        private var ck: ByteArray
        private var k: ByteArray = ByteArray(32)

        init {
            h = Blake2s.hash(NAME)
            ck = h
            mixHash(DOMAIN + byteArrayOf(VERSION.toByte(), 0))
            mixHash(rsPub)
        }

        private fun mixHash(d: ByteArray) { h = Blake2s.hash(h, d) }
        private fun mixKey(dh: ByteArray) { val r = hkdf2(ck, dh); ck = r[0]; k = r[1] }
        private fun encHash(pt: ByteArray): ByteArray { val c = ChaPoly.seal(k, nonce(0), h, pt); mixHash(c); return c }
        private fun decHash(ct: ByteArray): ByteArray { val p = ChaPoly.open(k, nonce(0), h, ct); mixHash(ct); return p }

        /** `-> e, es, s, ss` (96 bytes). */
        fun first(): ByteArray {
            val ePub = X25519.publicKey(e)
            val sPub = X25519.publicKey(sPriv)
            mixHash(ePub)
            mixKey(X25519.scalarMult(e, rsPub))
            val encS = encHash(sPub)
            mixKey(X25519.scalarMult(sPriv, rsPub))
            val pay = encHash(ByteArray(0))
            return ePub + encS + pay
        }

        /** `<- e, ee, se` (48 bytes) -> the session ciphers. */
        fun finish(msg: ByteArray): Traffic {
            if (msg.size != MSG2_LEN) throw IOException("EZ: bad handshake reply")
            val re = msg.copyOf(32)
            mixHash(re)
            mixKey(X25519.scalarMult(e, re))
            mixKey(X25519.scalarMult(sPriv, re))
            val p = try { decHash(msg.copyOfRange(32, msg.size)) } catch (x: IOException) {
                throw IOException("EZ handshake refused: wrong tunnel key or secret")
            }
            if (p.isNotEmpty()) throw IOException("EZ: unexpected handshake payload")
            val sp = hkdf2(ck, ByteArray(0))
            val salt = blake3("eztunnel open-source session keys v1\u0000".toByteArray(Charsets.US_ASCII), h, byteArrayOf(VERSION.toByte()))
            val ikm = sp[0] + sp[1]
            val ki = hkdf32(salt, ikm, "traffic initiator v1".toByteArray(Charsets.US_ASCII))
            val kr = hkdf32(salt, ikm, "traffic responder v1".toByteArray(Charsets.US_ASCII))
            return Traffic(Cipher(ki), Cipher(kr))
        }

        companion object {
            fun newPrivate(): ByteArray { val b = ByteArray(32); SecureRandom().nextBytes(b); b[0] = (b[0].toInt() and 248).toByte(); b[31] = ((b[31].toInt() and 127) or 64).toByte(); return b }
        }
    }
}

/** Frames (see rpanel ez.rs). */
internal object EzFrame {
    const val OPEN = 1; const val OPENED = 2; const val DATA = 3; const val EOF = 4; const val CLOSE = 5
    const val ERROR = 6; const val PING = 7; const val PONG = 8; const val CREDIT = 9
    const val DATA_SIZE = 16 * 1024

    @JvmStatic
    fun head(tag: Int, id: Int, extra: Int): ByteArray {
        val f = ByteArray(5 + extra)
        f[0] = tag.toByte()
        f[1] = (id ushr 24).toByte(); f[2] = (id ushr 16).toByte(); f[3] = (id ushr 8).toByte(); f[4] = id.toByte()
        return f
    }

    @JvmStatic
    fun open(id: Int, udp: Boolean, host: String, port: Int): ByteArray {
        val t = (if (host.indexOf(':') >= 0) "[$host]" else host) + ":" + port
        val tb = t.toByteArray(Charsets.UTF_8)
        if (tb.isEmpty() || tb.size > 1024) throw IOException("bad target")
        val f = head(OPEN, id, 1 + tb.size)
        f[5] = if (udp) 2 else 1
        System.arraycopy(tb, 0, f, 6, tb.size)
        return f
    }

    @JvmStatic
    fun data(id: Int, b: ByteArray, off: Int, len: Int): ByteArray {
        val f = head(DATA, id, len)
        System.arraycopy(b, off, f, 5, len)
        return f
    }

    @JvmStatic
    fun credit(id: Int, n: Int): ByteArray {
        val f = head(CREDIT, id, 4)
        f[5] = (n ushr 24).toByte(); f[6] = (n ushr 16).toByte(); f[7] = (n ushr 8).toByte(); f[8] = n.toByte()
        return f
    }

    @JvmStatic
    fun heartbeat(tag: Int, nonce: Long): ByteArray {
        val f = ByteArray(9)
        f[0] = tag.toByte()
        for (i in 0 until 8) f[1 + i] = (nonce ushr (56 - 8 * i)).toByte()
        return f
    }

    @JvmStatic fun id(f: ByteArray): Int = ((f[1].toInt() and 0xff) shl 24) or ((f[2].toInt() and 0xff) shl 16) or ((f[3].toInt() and 0xff) shl 8) or (f[4].toInt() and 0xff)
}

/** One authenticated EZ session over an AJK carrier stream; many [EzStream]s share it. */
internal class EzSession private constructor(private val s: Stream, private val traffic: EzCrypto.Traffic) {
    private val streams = ConcurrentHashMap<Int, EzStream>()
    private val nextId = AtomicInteger(0)
    @Volatile var lastRx = System.currentTimeMillis()
    @Volatile var lastTx = lastRx
    @Volatile var pingAt = 0L
    @Volatile private var dead = false
    @Volatile private var why = "EZ session closed"
    val born = lastRx
    val opened = AtomicInteger()

    private val wlock = Any()
    private var wEpoch = 0L
    private var wStarted = System.currentTimeMillis()
    private var wRecords = 0L
    private var rEpoch = 0L
    private var rStarted = System.currentTimeMillis()
    private var rRecords = 0L

    private val pongLock = Object()
    private var pongVal = Long.MIN_VALUE

    fun alive() = !dead
    fun active() = streams.size
    fun reason() = why

    fun kill(reason: String) {
        if (dead) return
        why = reason
        dead = true
        s.close()
        synchronized(pongLock) { pongLock.notifyAll() }
        for (m in streams.values) m.lost()
        streams.clear()
    }

    /** Encrypts and sends one frame (a key epoch marker goes first when one is due). */
    @Throws(IOException::class)
    fun send(frame: ByteArray) {
        if (dead) throw IOException(why)
        try {
            synchronized(wlock) {
                val now = System.currentTimeMillis()
                var out = ByteArray(0)
                if ((now - wStarted) / 1000 >= REKEY_SECONDS || wRecords >= sendRekeyRecords) {
                    val marker = ByteArray(9)
                    marker[0] = 13
                    val next = wEpoch + 1
                    for (i in 0 until 8) marker[1 + i] = (next ushr (56 - 8 * i)).toByte()
                    out = record(marker)                                  // under the old key
                    traffic.send.rekey()
                    wEpoch = next; wStarted = now; wRecords = 0
                }
                out += record(frame)
                s.write(out, 0, out.size)
            }
        } catch (e: IOException) {
            kill("EZ session lost (${e.message})")
            throw e
        }
        lastTx = System.currentTimeMillis()
    }

    private fun record(plain: ByteArray): ByteArray {
        val ct = traffic.send.seal(plain)
        wRecords++
        val out = ByteArray(2 + ct.size)
        out[0] = (ct.size ushr 8).toByte(); out[1] = ct.size.toByte()
        System.arraycopy(ct, 0, out, 2, ct.size)
        return out
    }

    private fun sendQuiet(f: ByteArray) { try { send(f) } catch (ignored: IOException) { } }

    fun ping() {
        if (dead || pingAt != 0L) return
        pingAt = System.currentTimeMillis()
        sendQuiet(EzFrame.heartbeat(EzFrame.PING, pingAt))
    }

    /** One round trip on the open session, in milliseconds (the phone -> server -> phone time a speed test calls ping). */
    @Throws(IOException::class)
    fun rtt(timeoutMs: Int): Double {
        val v = System.nanoTime() and Long.MAX_VALUE
        val t0 = System.nanoTime()
        send(EzFrame.heartbeat(EzFrame.PING, v))
        val end = t0 + timeoutMs * 1000000L
        synchronized(pongLock) {
            while (pongVal != v) {
                if (dead) throw IOException(why)
                val left = end - System.nanoTime()
                if (left <= 0) throw IOException("ping timed out")
                try { pongLock.wait(maxOf(1L, left / 1000000L)) } catch (e: InterruptedException) { throw IOException("interrupted") }
            }
        }
        return (System.nanoTime() - t0) / 1e6
    }

    @Throws(IOException::class)
    fun openStream(udp: Boolean, host: String, port: Int): EzStream {
        if (dead) throw IOException(why)
        val id = nextId.incrementAndGet()
        val m = EzStream(this, id, udp)
        streams[id] = m
        opened.incrementAndGet()
        try {
            send(EzFrame.open(id, udp, host, port))
            m.widen()                                                    // let the server send more than the first 16 frames
        } catch (e: IOException) { streams.remove(id); throw e }
        return m
    }

    fun forget(id: Int) { streams.remove(id) }

    @Throws(IOException::class)
    private fun readRecord(): ByteArray {
        val h = ByteArray(2)
        s.readFully(h, 0, 2)
        val n = ((h[0].toInt() and 0xff) shl 8) or (h[1].toInt() and 0xff)
        if (n < 16) throw IOException("EZ: truncated record")
        val b = ByteArray(n)
        s.readFully(b, 0, n)
        return b
    }

    private fun readLoop() {
        try {
            while (!dead) {
                val plain = traffic.recv.open(readRecord())
                if (plain.isNotEmpty() && plain[0].toInt() == 13) {      // key epoch marker
                    if (plain.size != 9) throw IOException("EZ: bad epoch marker")
                    var e = 0L
                    for (i in 1..8) e = (e shl 8) or (plain[i].toLong() and 0xff)
                    if (e != rEpoch + 1) throw IOException("EZ: nonsequential epoch marker")
                    traffic.recv.rekey()
                    rEpoch = e; rStarted = System.currentTimeMillis(); rRecords = 0
                    continue
                }
                if ((System.currentTimeMillis() - rStarted) / 1000 >= RECEIVE_SECONDS || rRecords >= REKEY_RECORDS) throw IOException("EZ: receive key epoch expired")
                rRecords++
                lastRx = System.currentTimeMillis()
                pingAt = 0                                               // any record proves the session is alive
                handle(plain)
            }
        } catch (e: IOException) {
            kill("EZ session lost (${e.message})")
        } catch (e: Throwable) {
            kill("EZ session error")
        }
    }

    private fun handle(f: ByteArray) {
        if (f.isEmpty()) return
        var fr = f
        if (fr[0].toInt() == 11) {                                       // padded: padding length, a frame, padding
            if (fr.size < 3) return
            val pad = fr[1].toInt() and 0xff
            if (fr.size <= 2 + pad) return
            fr = fr.copyOfRange(2, fr.size - pad)
        }
        val t = fr[0].toInt() and 0xff
        if (t == EzFrame.PING) { if (fr.size == 9) sendQuiet(EzFrame.heartbeat(EzFrame.PONG, readLong(fr, 1))); return }
        if (t == EzFrame.PONG) {
            if (fr.size == 9) synchronized(pongLock) { pongVal = readLong(fr, 1); pongLock.notifyAll() }
            return
        }
        if (fr.size < 5) return
        val id = EzFrame.id(fr)
        if (id == 0) { if (t == EzFrame.CLOSE) kill("server ended the EZ session"); return }
        val m = streams[id] ?: return
        when (t) {
            EzFrame.OPENED -> m.onOpened()
            EzFrame.DATA -> m.onData(fr)
            EzFrame.EOF -> m.onEof()
            EzFrame.CLOSE -> { m.onClose(); streams.remove(id) }
            EzFrame.ERROR -> { m.onError(String(fr, 5, fr.size - 5, Charsets.UTF_8)); streams.remove(id) }
            EzFrame.CREDIT -> if (fr.size >= 9) m.onCredit(((fr[5].toInt() and 0xff) shl 24) or ((fr[6].toInt() and 0xff) shl 16) or ((fr[7].toInt() and 0xff) shl 8) or (fr[8].toInt() and 0xff))
        }
    }

    private fun readLong(b: ByteArray, off: Int): Long { var v = 0L; for (i in 0 until 8) v = (v shl 8) or (b[off + i].toLong() and 0xff); return v }

    companion object {
        const val REKEY_SECONDS = 300L
        const val REKEY_RECORDS = 1L shl 20
        /** Records after which this side starts a new key epoch (a field only so a test can make it small). */
        @JvmField @Volatile var sendRekeyRecords = REKEY_RECORDS
        const val RECEIVE_SECONDS = 360L

        /** Handshake over [s]; closes [s] on failure. */
        @JvmStatic
        @Throws(IOException::class)
        fun open(s: Stream, keyData: String, secret: String, timeoutMs: Int): EzSession {
            val traffic: EzCrypto.Traffic
            val done = booleanArrayOf(false, false)
            val dog = Thread({
                try { Thread.sleep(timeoutMs.toLong()) } catch (e: InterruptedException) { return@Thread }
                synchronized(done) { if (!done[0]) { done[1] = true; s.close() } }
            }, "ez-hs")
            dog.isDaemon = true
            dog.start()
            try {
                val hs = EzCrypto.Initiator(EzCrypto.userPriv(keyData, secret), EzCrypto.serverPub(keyData))
                val m1 = hs.first()
                val out = ByteArray(2 + m1.size)
                out[0] = (m1.size ushr 8).toByte(); out[1] = m1.size.toByte()
                System.arraycopy(m1, 0, out, 2, m1.size)
                s.write(out, 0, out.size)
                val h = ByteArray(2)
                s.readFully(h, 0, 2)
                val n = ((h[0].toInt() and 0xff) shl 8) or (h[1].toInt() and 0xff)
                if (n != EzCrypto.MSG2_LEN) throw IOException("EZ: bad handshake answer")
                val m2 = ByteArray(n)
                s.readFully(m2, 0, n)
                traffic = hs.finish(m2)
            } catch (e: IOException) {
                s.close()
                val slow = synchronized(done) { done[1] }
                if (slow) throw IOException(if (s is EzKcpStream && s.unreachable) "UDP port is closed or blocked on the server (firewall / nothing listening)" else "EZ handshake timed out")
                throw IOException("Server closed the EZ tunnel (wrong tunnel key or secret, client disabled / expired, or wrong path)")
            } finally {
                synchronized(done) { done[0] = true }
                dog.interrupt()
            }
            val ses = EzSession(s, traffic)
            val rx = Thread({ ses.readLoop() }, "ez-rx")
            rx.isDaemon = true
            rx.start()
            return ses
        }
    }
}

/** One TCP connection or UDP flow inside an [EzSession]. Same calls as [Mux.MStream], so [Tunnel] / [UdpTunnel] treat both alike. */
internal class EzStream(private val ses: EzSession, val sid: Int, val udp: Boolean) {
    private val q = java.util.ArrayDeque<ByteArray>()
    private var status = -1                       // -1 not yet answered, 0 opened, 1 refused
    private var err = ""
    private var fin = false
    private var rst = false
    private var lost = false
    private var closed = false
    private var finSent = false
    private var sendCredit = INITIAL               // frames we may still send
    private var consumed = 0
    private var seen = 0
    private var extra = WINDOW - INITIAL

    // ---- from the session reader (never blocks)
    @Synchronized fun onOpened() { if (status < 0) status = 0; (this as Object).notifyAll() }
    @Synchronized fun onData(f: ByteArray) {
        if (closed) return
        if (udp && q.size >= UDP_QUEUE) return    // UDP: drop like a full socket buffer would
        q.addLast(f.copyOfRange(5, f.size)); (this as Object).notifyAll()
    }
    @Synchronized fun onEof() { fin = true; (this as Object).notifyAll() }
    @Synchronized fun onClose() { rst = true; fin = true; if (status < 0) status = 1; (this as Object).notifyAll() }
    @Synchronized fun onError(m: String) { err = m; rst = true; fin = true; if (status < 0) status = 1; (this as Object).notifyAll() }
    @Synchronized fun lost() { lost = true; (this as Object).notifyAll() }
    @Synchronized fun onCredit(n: Int) { if (n > 0 && sendCredit + n <= 4096) { sendCredit += n; (this as Object).notifyAll() } }

    /** Asks the server for a wider window than the first 16 frames (called right after Open). */
    @Throws(IOException::class)
    fun widen() { grant(WINDOW - INITIAL) }

    @Throws(IOException::class)
    private fun grant(frames: Int) {
        var n = frames
        while (n > 0) { val k = minOf(16, n); ses.send(EzFrame.credit(sid, k)); n -= k }
    }

    private fun gone(): IOException = IOException(if (lost) ses.reason() else "stream closed")

    @Synchronized @Throws(IOException::class)
    fun awaitStatus() {
        while (status < 0) {
            if (lost || closed) throw gone()
            try { (this as Object).wait() } catch (e: InterruptedException) { throw IOException("interrupted") }
        }
        if (status != 0) throw IOException(if (err.isNotEmpty()) err else if (udp) "remote udp failed" else "remote connect failed")
    }

    /** Next chunk / datagram, null at the end of the stream. */
    @Throws(IOException::class)
    fun read(): ByteArray? {
        awaitStatus()
        var d: ByteArray?
        var back = 0
        var more = 0
        synchronized(this) {
            while (true) {
                d = q.pollFirst()
                if (d != null) break
                if (lost) throw gone()
                if (closed) throw IOException("stream closed")
                if (fin) return null
                try { (this as Object).wait() } catch (e: InterruptedException) { throw IOException("interrupted") }
            }
            consumed++
            if (consumed >= 8 || (q.isEmpty() && consumed >= (if (udp) 4 else 2))) { back = consumed; consumed = 0 }
            if (udp) {                           // a busy flow (QUIC, a game) gets a wider window, up to UDP_WINDOW
                seen++
                if (seen % 16 == 0 && extra + INITIAL < UDP_WINDOW) { more = 16; extra += 16 }
            }
        }
        try {
            if (back > 0) grant(back)
            if (more > 0) grant(more)
        } catch (ignored: IOException) { }
        return d
    }

    /** TCP: all bytes, honouring the credit. UDP: one datagram (dropped when the server has no credit left). */
    @Throws(IOException::class)
    fun write(b: ByteArray, off: Int, len: Int) {
        if (udp) {
            if (len <= 0 || len > EzFrame.DATA_SIZE) return
            synchronized(this) {
                if (lost || closed || rst) throw gone()
                if (sendCredit <= 0) return
                sendCredit--
            }
            ses.send(EzFrame.data(sid, b, off, len))
            return
        }
        var o = off
        var left = len
        while (left > 0) {
            val n: Int
            synchronized(this) {
                while (true) {
                    if (lost) throw gone()
                    if (closed || rst || finSent) throw IOException("stream closed")
                    if (status > 0) throw IOException(if (err.isNotEmpty()) err else "remote connect failed")
                    if (sendCredit > 0) break
                    try { (this as Object).wait(1000) } catch (e: InterruptedException) { throw IOException("interrupted") }
                }
                n = minOf(left, EzFrame.DATA_SIZE)
                sendCredit--
            }
            ses.send(EzFrame.data(sid, b, o, n))
            o += n
            left -= n
        }
    }

    /** Half close: this side sends nothing more. */
    @Throws(IOException::class)
    fun finish() {
        synchronized(this) { if (finSent || closed) return; finSent = true }
        ses.send(EzFrame.head(EzFrame.EOF, sid, 0))
    }

    fun close() {
        val send: Boolean
        synchronized(this) {
            if (closed) return
            closed = true
            send = !lost && !rst
            q.clear()
            (this as Object).notifyAll()
        }
        ses.forget(sid)
        if (send) { try { ses.send(EzFrame.head(EzFrame.CLOSE, sid, 0)) } catch (ignored: IOException) { } }
    }

    companion object {
        const val INITIAL = 16                     // EZTunnel's first window per stream (part of the protocol)
        const val WINDOW = 64                      // what the app asks the server for (frames of up to 16 KiB)
        const val UDP_WINDOW = 1024
        const val UDP_QUEUE = 512
    }
}

/** A few sessions shared by all connections (the EZ counterpart of [Mux.Pool]). */
internal fun interface EzDialer {
    @Throws(IOException::class)
    fun dial(): EzSession
}

internal class EzPool(private val dialer: EzDialer, max: Int, private val deadMs: Long) {
    private val list = ArrayList<EzSession>()
    @Volatile private var max = maxOf(1, minOf(16, max))
    private var dialing = 0
    @Volatile private var closed = false
    @Volatile private var failUntil = 0L
    private val timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ez-keeper").also { it.isDaemon = true } }

    init {
        timer.scheduleWithFixedDelay({ try { keep() } catch (ignored: Throwable) { } }, 1, 1, java.util.concurrent.TimeUnit.SECONDS)
    }

    fun setMax(m: Int) { max = maxOf(1, minOf(16, m)) }

    private fun keep() {
        val now = System.currentTimeMillis()
        val snap = synchronized(list) { ArrayList(list) }
        for (s in snap) {
            if (!s.alive()) continue
            val quiet = now - s.lastRx
            if (s.pingAt != 0L && now - s.pingAt > deadMs) { s.kill("EZ session timed out (no answer to ping)"); continue }
            if (quiet > deadMs + PING_IDLE_MS) { s.kill("EZ session timed out"); continue }
            if (quiet >= PING_IDLE_MS) s.ping()
        }
        synchronized(list) {
            list.removeAll { !it.alive() }
            var idle = 0
            val it = list.iterator()
            while (it.hasNext()) {
                val s = it.next()
                if (s.active() == 0 && now - s.lastTx > 120000 && now - s.lastRx > 4000) { if (++idle > 1) { it.remove(); s.kill("idle") } }
            }
        }
    }

    /** Opens one session ahead of the first connection. */
    fun warm() {
        synchronized(list) { if (closed || list.isNotEmpty() || dialing > 0) return; dialing++ }
        val t = Thread({
            var s: EzSession? = null
            try { s = dialer.dial() } catch (e: Throwable) { failUntil = System.currentTimeMillis() + 3000 }
            synchronized(list) {
                dialing--
                if (s != null) { if (closed) s.kill("closed") else list.add(s) }
                (list as Object).notifyAll()
            }
        }, "ez-dial")
        t.isDaemon = true
        t.start()
    }

    private fun live(): Int = list.count { it.alive() }

    /** A stream on the least loaded live session; dials (blocking) when there is none. */
    @Throws(IOException::class)
    fun open(udp: Boolean, host: String, port: Int): EzStream {
        for (attempt in 0 until 3) {
            if (closed) throw IOException("closed")
            var best: EzSession? = null
            var grow = false
            synchronized(list) {
                for (s in list) { if (!s.alive() || s.active() >= HARD_STREAMS) continue; if (best == null || s.active() < best!!.active()) best = s }
                if ((best == null || best!!.active() >= SOFT_STREAMS) && live() + dialing < max && System.currentTimeMillis() >= failUntil) { dialing++; grow = true }
            }
            if (best == null) {
                if (grow) {
                    val fresh: EzSession
                    try { fresh = dialer.dial() } catch (e: IOException) {
                        failUntil = System.currentTimeMillis() + 1500
                        synchronized(list) { dialing--; (list as Object).notifyAll() }
                        throw e
                    }
                    synchronized(list) { dialing--; if (closed) fresh.kill("closed") else list.add(fresh); (list as Object).notifyAll() }
                    best = fresh
                } else {
                    synchronized(list) {                                 // someone else is dialing: wait for it briefly
                        val end = System.currentTimeMillis() + 15000
                        while (!closed && dialing > 0 && live() == 0) {
                            val left = end - System.currentTimeMillis()
                            if (left <= 0) break
                            try { (list as Object).wait(left) } catch (e: InterruptedException) { throw IOException("interrupted") }
                        }
                    }
                    if (sessions() == 0 && System.currentTimeMillis() < failUntil) throw IOException("EZ: server not reachable")
                    continue
                }
            } else if (grow) {
                Thread({
                    var s: EzSession? = null
                    try { s = dialer.dial() } catch (e: Throwable) { failUntil = System.currentTimeMillis() + 3000 }
                    synchronized(list) { dialing--; if (s != null) { if (closed) s.kill("closed") else list.add(s) }; (list as Object).notifyAll() }
                }, "ez-dial").also { it.isDaemon = true }.start()
            }
            try { return best!!.openStream(udp, host, port) } catch (e: IOException) { /* that session just died: try the next one */ }
        }
        throw IOException("EZ: no usable session")
    }

    /** Network changed / disconnect: every session is bound to the old path. */
    fun killAll(why: String) {
        val all = synchronized(list) { val a = ArrayList(list); list.clear(); a }
        for (s in all) s.kill(why)
        failUntil = 0
    }

    fun close() { closed = true; timer.shutdownNow(); killAll("closed") }

    fun sessions(): Int = synchronized(list) { live() }

    /** One session for a measurement (latency): the least loaded live one, dialled when there is none. */
    @Throws(IOException::class)
    fun anySession(): EzSession {
        synchronized(list) { for (s in list) if (s.alive()) return s }
        val fresh = dialer.dial()
        synchronized(list) { if (closed) fresh.kill("closed") else list.add(fresh) }
        return fresh
    }

    companion object {
        const val SOFT_STREAMS = 6
        const val HARD_STREAMS = 128
        const val PING_IDLE_MS = 3000L
    }
}
