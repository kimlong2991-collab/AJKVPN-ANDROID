package com.ajkvpn.kh.core

import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * WireGuard client (Noise_IKpsk2, no preshared key) for Cloudflare WARP. It carries the VPN interface's raw IPv4 packets,
 * so no TCP/IP stack is needed; its UDP datagrams travel through the user's own server ([Wire] = a UDP tunnel of the AJK
 * client). WARP puts a 3-byte client id into the header's reserved bytes: they are set after the MAC is computed and
 * cleared on arrival. Sign-up and client id as in shahradelahi/cloudflare-warp (MIT); data path from the WireGuard paper.
 */
class WireGuard(
    private val priv: ByteArray,
    private val peerPub: ByteArray,
    private val reserved: ByteArray,
    private val endpoints: List<Pair<String, Int>>,
    firstEndpoint: Int,
    private val open: (String, Int) -> Wire,
    private val sink: (ByteArray, Int) -> Unit,
) {
    interface Wire {
        fun send(l: List<ByteArray>)
        fun recv(): ByteArray?
        fun close()
    }

    private class Session(val local: Int, val remote: Int, val tx: ByteArray, val rx: ByteArray) {
        val born = now()
        val counter = AtomicLong()
        private var top = -1L
        private val seen = LongArray(WINDOW / 64)

        /** False for a datagram that was already accepted (or is too old to tell). */
        @Synchronized
        fun fresh(n: Long): Boolean {
            if (n < 0 || n <= top - WINDOW) return false
            if (n > top) {
                if (n - top >= WINDOW) seen.fill(0L)
                else for (i in top + 1..n) bit(i, false)
                top = n
            } else if (seen[((n % WINDOW) / 64).toInt()] ushr (n % 64).toInt() and 1L != 0L) return false
            bit(n, true)
            return true
        }

        private fun bit(n: Long, on: Boolean) {
            val w = ((n % WINDOW) / 64).toInt()
            val m = 1L shl (n % 64).toInt()
            seen[w] = if (on) seen[w] or m else seen[w] and m.inv()
        }
    }

    private class Pending(val local: Int, val e: ByteArray, val c: ByteArray, val h: ByteArray) { val at = now() }

    private val pub = X25519.publicKey(priv)
    private val staticDh = X25519.scalarMult(priv, peerPub)
    private val mac1Key = Blake2s.hash("mac1----".toByteArray(), peerPub)
    private val rnd = SecureRandom()

    private val lock = Any()                 // sessions and handshake
    // Datagrams wait here for the sender thread, which sends all that are ready with one write: over XHTTP every write is
    // an HTTP request, so one per packet allowed only ~150 packets a second. Full = dropped, as on any link: TCP slows
    // down instead of seconds of packets piling up in front of new ones.
    private val queue = java.util.concurrent.ArrayBlockingQueue<ByteArray>(256)
    private var cur: Session? = null
    private var prev: Session? = null
    private var pending: Pending? = null
    private var tries = 0
    private var lastStamp = 0L

    @Volatile private var wire: Wire? = null
    @Volatile private var running = true
    @Volatile private var ep = firstEndpoint

    /** Index of the address in use, to start with it next time. */
    val endpoint: Int get() = ep % endpoints.size

    @Volatile private var lastTx = now()
    @Volatile private var unanswered = 0L    // oldest packet sent since something last came back (0 = none)
    private val up = CountDownLatch(1)
    private val threads = listOf(Thread(::linkLoop, "ajk-warp-link"), Thread(::timerLoop, "ajk-warp-timer"), Thread(::sendLoop, "ajk-warp-send"))

    /** Blocks until WARP answered. False: no endpoint answered in time. */
    fun connect(timeoutMs: Long): Boolean {
        for (t in threads) { t.isDaemon = true; t.start() }
        return try { up.await(timeoutMs, TimeUnit.MILLISECONDS) && running } catch (e: InterruptedException) { false }
    }

    fun stop() {
        running = false
        up.countDown()
        for (t in threads) t.interrupt()
        wire?.close()
    }

    /** The phone switched network: a new UDP tunnel; the WireGuard session itself goes on (the peer follows). */
    fun reconnect() { wire?.close() }

    /** One IPv4 packet from the VPN interface. Dropped while there is no session, like on any lossy link. */
    fun send(p: ByteArray, len: Int) {
        val s = synchronized(lock) { cur }
        if (s == null || now() - s.born > REJECT_MS) return
        data(s, p, len)
        if (unanswered == 0L) unanswered = now()
    }

    private fun data(s: Session, p: ByteArray, len: Int) {
        val n = s.counter.getAndIncrement()
        val ct = FastChaPoly.seal(s.tx, nonce(n), NONE, p.copyOf2(len, (len + 15) / 16 * 16))
        val m = ByteArray(16 + ct.size)
        m[0] = 4
        le32(m, 4, s.remote)
        for (i in 0 until 8) m[8 + i] = (n ushr (8 * i)).toByte()
        System.arraycopy(ct, 0, m, 16, ct.size)
        transmit(m)
    }

    private fun ByteArray.copyOf2(len: Int, size: Int): ByteArray { val o = ByteArray(size); System.arraycopy(this, 0, o, 0, len); return o }

    private fun transmit(m: ByteArray) {
        System.arraycopy(reserved, 0, m, 1, 3)
        if (wire != null) queue.offer(m)
    }

    // ------------------------------------------------------------------ threads

    private fun sendLoop() {
        val l = ArrayList<ByteArray>()
        var held: ByteArray? = null
        while (running) {
            val first = held ?: try { queue.take() } catch (e: InterruptedException) { continue }
            held = null
            l.clear()
            l.add(first)
            var size = first.size
            while (l.size < 64) {
                val m = queue.poll() ?: break
                if (size + m.size > BATCH) { held = m; break }
                l.add(m)
                size += m.size
            }
            val w = wire ?: continue
            try {
                w.send(l)
                lastTx = now()
            } catch (e: Exception) {
                w.close()                    // linkLoop opens the next one
            }
        }
    }

    private fun linkLoop() {
        while (running) {
            var w: Wire? = null
            try {
                val e = endpoints[ep % endpoints.size]
                w = open(e.first, e.second)
                queue.clear()
                wire = w
                if (!running) return
                val s = synchronized(lock) { cur }
                if (s != null && now() - s.born < REKEY_MS) data(s, NONE, 0) else handshake()
                while (running) receive(w.recv() ?: break)
            } catch (ignored: Exception) {
            } finally {
                wire = null
                try { w?.close() } catch (ignored: Exception) { }
            }
            if (running) try { Thread.sleep(300) } catch (e: InterruptedException) { }
        }
    }

    private fun timerLoop() {
        while (running) {
            try { Thread.sleep(250) } catch (e: InterruptedException) { continue }
            if (wire == null) continue
            val t = now()
            val (s, p) = synchronized(lock) { Pair(cur, pending) }
            if (p != null) {
                if (t - p.at < RETRY_MS) continue
                if (tries % 2 == 0) { ep++; synchronized(lock) { pending = null }; wire?.close() }   // this address does not answer: the next
                else handshake()
            } else if (s == null || t - s.born > REKEY_MS || unanswered != 0L && t - unanswered > DEAD_MS) {
                handshake()
            } else if (t - lastTx > KEEPALIVE_MS) {
                data(s, NONE, 0)
            }
        }
    }

    // ------------------------------------------------------------------ handshake

    private fun handshake() {
        val m = synchronized(lock) {
            tries++
            val e = NoiseInitiator.newPrivateKey()
            val ePub = X25519.publicKey(e)
            var c = Blake2s.hash("Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s".toByteArray())
            var h = Blake2s.hash(Blake2s.hash(c, "WireGuard v1 zx2c4 Jason@zx2c4.com".toByteArray()), peerPub)
            val m = ByteArray(148)
            val local = rnd.nextInt()
            m[0] = 1
            le32(m, 4, local)
            System.arraycopy(ePub, 0, m, 8, 32)
            c = kdf(c, ePub, 1)[0]
            h = Blake2s.hash(h, ePub)
            var k = kdf(c, X25519.scalarMult(e, peerPub), 2)
            c = k[0]
            val st = FastChaPoly.seal(k[1], ByteArray(12), h, pub)
            System.arraycopy(st, 0, m, 40, 48)
            h = Blake2s.hash(h, st)
            k = kdf(c, staticDh, 2)
            c = k[0]
            val ts = FastChaPoly.seal(k[1], ByteArray(12), h, stamp())
            System.arraycopy(ts, 0, m, 88, 28)
            h = Blake2s.hash(h, ts)
            System.arraycopy(mac(m.copyOf(116)), 0, m, 116, 16)
            pending = Pending(local, e, c, h)
            m
        }
        transmit(m)
    }

    /** MAC1: BLAKE2s with a 16-byte result, keyed. */
    private fun mac(d: ByteArray) = Blake2s.keyed16(mac1Key, d)

    /** TAI64N, always newer than the one before (the peer refuses anything else). */
    private fun stamp(): ByteArray {
        lastStamp = maxOf(System.currentTimeMillis(), lastStamp + 1)
        val sec = 0x400000000000000aL + lastStamp / 1000
        val ns = (lastStamp % 1000).toInt() * 1_000_000
        return ByteArray(12) { if (it < 8) (sec ushr (56 - 8 * it)).toByte() else (ns ushr (24 - 8 * (it - 8))).toByte() }
    }

    private fun receive(m: ByteArray) {
        if (m.size < 32) return
        m[1] = 0; m[2] = 0; m[3] = 0
        when (m[0].toInt()) {
            2 -> if (m.size == 92) response(m)
            4 -> transport(m)
        }
    }

    private fun response(m: ByteArray) {
        val s = synchronized(lock) {
            val p = pending ?: return
            if (le32(m, 8) != p.local) return
            val er = m.copyOfRange(12, 44)
            var c = kdf(p.c, er, 1)[0]
            var h = Blake2s.hash(p.h, er)
            c = kdf(c, X25519.scalarMult(p.e, er), 1)[0]
            c = kdf(c, X25519.scalarMult(priv, er), 1)[0]
            val k = kdf(c, ByteArray(32), 3)
            h = Blake2s.hash(h, k[1])
            try { FastChaPoly.open(k[2], ByteArray(12), h, m.copyOfRange(44, 60)) } catch (e: IOException) { return }
            val keys = kdf(k[0], NONE, 2)
            prev = cur
            val n = Session(p.local, le32(m, 4), keys[0], keys[1])
            cur = n
            pending = null
            tries = 0
            n
        }
        unanswered = 0L
        data(s, NONE, 0)                     // the peer may only send after it has seen a packet of the new session
        up.countDown()
    }

    private fun transport(m: ByteArray) {
        val idx = le32(m, 4)
        val s = synchronized(lock) { listOfNotNull(cur, prev).firstOrNull { it.local == idx } } ?: return
        if (now() - s.born > REJECT_MS) return
        var n = 0L
        for (i in 7 downTo 0) n = (n shl 8) or (m[8 + i].toLong() and 0xff)
        val p = try { FastChaPoly.open(s.rx, nonce(n), NONE, m.copyOfRange(16, m.size)) } catch (e: IOException) { return }
        if (!s.fresh(n)) return
        unanswered = 0L
        if (p.size < 20 || p[0].toInt() ushr 4 and 15 != 4) return          // keep-alive, or IPv6
        val len = (p[2].toInt() and 255 shl 8) or (p[3].toInt() and 255)
        if (len in 20..p.size) sink(p, len)
    }

    companion object {
        private const val WINDOW = 2048
        private const val BATCH = 15_000       // one WebSocket frame / TLS record, also with its overhead
        private const val REKEY_MS = 120_000L
        private const val REJECT_MS = 180_000L
        private const val RETRY_MS = 1_500L
        private const val KEEPALIVE_MS = 20_000L
        private const val DEAD_MS = 15_000L
        private val NONE = ByteArray(0)

        private fun now() = System.nanoTime() / 1_000_000 + 1_000_000_000L       // never 0

        private fun le32(b: ByteArray, o: Int) = (0..3).fold(0) { a, i -> a or ((b[o + i].toInt() and 255) shl (8 * i)) }
        private fun le32(b: ByteArray, o: Int, v: Int) { for (i in 0..3) b[o + i] = (v ushr (8 * i)).toByte() }

        private fun nonce(n: Long) = ByteArray(12) { if (it < 4) 0 else (n ushr (8 * (it - 4))).toByte() }

        private fun kdf(key: ByteArray, input: ByteArray, n: Int): List<ByteArray> {
            val t0 = Blake2s.hmac(key, input)
            val out = ArrayList<ByteArray>()
            var t = NONE
            for (i in 1..n) { t = Blake2s.hmac(t0, t + i.toByte()); out.add(t) }
            return out
        }
    }
}

/** Keys of the WARP device. */
object WarpKeys {
    fun newPrivate(): ByteArray = NoiseInitiator.newPrivateKey()
    fun publicOf(priv: ByteArray): ByteArray = X25519.publicKey(priv)
}
