package com.ajkvpn.kh.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.withLock

/*
 * VayDNS client tunnel: DNS (UDP / DoT / DoH) -> KCP -> Noise NK -> smux.  One tunnel per server is shared by every AJK
 * connection; each connection is one smux stream.
 */

// Throughput = window / round-trip time, so the windows must cover the bandwidth-delay product of a resolver path
// (100 Mbit/s x 100 ms = 1.25 MB, about 1100 downstream packets).  The old values (256 packets, 128 KB per stream) capped a
// download at roughly 20-40 Mbit/s however fast the link was.
private const val RBUF_HIGH = 1024 * 1024
private const val OUT_QUEUE = 4096                 // must stay above the KCP send window or bursts get dropped and retransmitted
private const val KCP_SND_WINDOW = 1024            // upstream packets (~120 payload bytes each: bound by the DNS name length)
private const val KCP_RCV_WINDOW = 2048            // downstream packets (~1.1 KB each); advertised to the server
private const val DEFAULT_MAX_QNAME = 253          // full DNS name length: ~3x the upstream bytes per query of vaydns' 101
private const val CLIENT_ID_LEN = 2
private const val NONCE_LEN = 4
private const val POLL_LIMIT = 64
private const val POLL_CREDITS = 3                // queries released per data response: ramps the queries in flight up fast
private const val INIT_POLL_MS = 500L
private const val MAX_POLL_MS = 2_000L              // idle poll back-off ceiling (was 10 s: data waiting on the server sat there)
// Queries in flight are credits: each query spends one, each answer WITH data gives some back. An answer lost on the way
// (resolver / carrier drop) never gave its credit back, so over a long connection the credits leaked away and the downlink
// was left with only KCP acks and the idle timer to carry it: VDNS got slower and slower until the VPN was reconnected.
// While data moved in the last POLL_FLOOR_MS, the credits are topped up to POLL_FLOOR at most every POLL_REFILL_MS
// (so at most ~16 extra queries a second: never a flood of empty polls).
private const val POLL_FLOOR = 4
private const val POLL_FLOOR_MS = 5_000L
private const val POLL_REFILL_MS = 250L
private const val IDLE_TIMEOUT_MS = 30_000L        // a short stall of the shared tunnel must not drop every connection
private const val KEEPALIVE_MS = 2_000L
private const val HANDSHAKE_TIMEOUT_MS = 15_000L
// Nothing at all (not even a KCP ack for our 2 s keepalive) came back for this long: the tunnel is dead (network switch,
// resolver dropped us, NAT mapping gone). Before, only a successful keepalive WRITE checked the idle time, and that write
// blocks forever once the KCP send window is full of unacknowledged packets -- exactly what a dead path causes -- so the
// shared tunnel was never declared dead and every app stayed without internet until the VPN was reconnected.
private const val DEAD_MS = 20_000L
private const val UNUSED_S = 15

/** Blocking, thread-safe wrapper around [VayKcp]: a reliable byte stream plus the outgoing datagram queue. */
internal class VayKcpConn(conv: Int, mtu: Int, sndWindow: Int, rcvWindow: Int) {
    private val lock = ReentrantLock()
    private val cond = lock.newCondition()
    private val kcp = VayKcp(conv, mtu)
    private var rb = ByteArray(0)
    private var rpos = 0
    private var rlen = 0
    private val outQ = java.util.ArrayDeque<ByteArray>()
    private val start = System.nanoTime()
    @Volatile var closed = false
        private set
    /** Last time a valid KCP packet (data or ack) arrived from the server. */
    @Volatile var lastInputNs = System.nanoTime()
        private set

    init {
        kcp.setWindow(sndWindow, rcvWindow)
        val t = Thread({ driver() }, "vay-kcp")
        t.isDaemon = true
        t.start()
    }

    private fun now(): Int = ((System.nanoTime() - start) / 1_000_000L).toInt()

    private fun driver() {
        while (!closed) {
            lock.withLock {
                kcp.update(now())
                drain()
                if (kcp.state < 0) closeLocked()
                if (!closed) cond.await(if (kcp.busy()) 10L else 250L, TimeUnit.MILLISECONDS)
            }
        }
    }

    /** lock held */
    private fun drain() {
        var any = false
        for (p in kcp.takeOutput()) { if (outQ.size < OUT_QUEUE) outQ.addLast(p); any = true }
        if (rlen - rpos < RBUF_HIGH && kcp.hasReadable()) {
            val bos = ByteArrayOutputStream()
            kcp.recvAll(bos)
            val add = bos.toByteArray()
            if (rpos == rlen) { rpos = 0; rlen = 0 }
            else if (rpos > 0 && rlen + add.size > rb.size) { System.arraycopy(rb, rpos, rb, 0, rlen - rpos); rlen -= rpos; rpos = 0 }
            if (rlen + add.size > rb.size) rb = rb.copyOf(maxOf(rlen + add.size, rb.size * 2))
            System.arraycopy(add, 0, rb, rlen, add.size)
            rlen += add.size
            any = true
        }
        if (any) cond.signalAll()
    }

    private fun closeLocked() { closed = true; cond.signalAll() }

    fun close() { lock.withLock { closeLocked() } }

    /** Wakes threads waiting in [awaitOut] (the poll budget changed). */
    fun kick() { lock.withLock { cond.signalAll() } }

    fun input(pkt: ByteArray) {
        lock.withLock {
            kcp.update(now())
            if (!kcp.input(pkt)) return
            lastInputNs = System.nanoTime()
            drain()
            cond.signalAll()
        }
    }

    /** Next outgoing datagram; waits up to [timeoutMs] or until [extra] holds. Null on timeout / close / extra. */
    fun awaitOut(timeoutMs: Long, extra: () -> Boolean): ByteArray? {
        var rem = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        lock.withLock {
            while (outQ.isEmpty() && !closed && !extra()) {
                if (rem <= 0L) return null
                rem = cond.awaitNanos(rem)
            }
            return outQ.pollFirst()
        }
    }

    /** Reads up to [len] bytes (>= 1); -1 at close; SocketTimeoutException after [timeoutMs] (0 = never). */
    fun read(b: ByteArray, off: Int, len: Int, timeoutMs: Long = 0): Int {
        var rem = if (timeoutMs > 0) TimeUnit.MILLISECONDS.toNanos(timeoutMs) else Long.MAX_VALUE
        lock.withLock {
            while (true) {
                if (rpos >= rlen && kcp.hasReadable()) { rpos = 0; rlen = 0; drain() }
                if (rpos < rlen) {
                    val n = minOf(len, rlen - rpos)
                    System.arraycopy(rb, rpos, b, off, n)
                    rpos += n
                    if (rpos == rlen) { rpos = 0; rlen = 0 }
                    if (rlen < RBUF_HIGH && kcp.hasReadable()) drain()      // reopen the receive window
                    cond.signalAll()
                    return n
                }
                if (closed) return -1
                if (rem <= 0L) throw SocketTimeoutException("vdns read timeout")
                rem = if (timeoutMs > 0) cond.awaitNanos(rem) else { cond.await(); rem }
            }
        }
        return -1
    }

    fun readFully(b: ByteArray, off: Int, len: Int, timeoutMs: Long = 0) {
        var o = 0
        val deadline = if (timeoutMs > 0) System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs) else 0L
        while (o < len) {
            var t = 0L
            if (timeoutMs > 0) {
                t = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (t <= 0L) throw SocketTimeoutException("vdns read timeout")
            }
            val n = read(b, off + o, len - o, t)
            if (n < 0) throw IOException("vdns: connection closed")
            o += n
        }
    }

    /** Queues bytes for reliable delivery; blocks while the send window is full. */
    fun write(data: ByteArray, off: Int, len: Int) {
        lock.withLock {
            while (true) {
                if (closed) throw IOException("vdns: connection closed")
                if (kcp.waitSnd() < kcp.sndWindow()) {
                    kcp.send(data, off, len)
                    kcp.flushNow(now())
                    drain()
                    cond.signalAll()
                    return
                }
                cond.await(100, TimeUnit.MILLISECONDS)
            }
        }
    }
}

/** Noise transport framing on top of KCP: 16-bit length + ciphertext, at most 4096 plaintext bytes per message. */
internal class VayNoiseIn(private val kcp: VayKcpConn, private val cipher: NoiseCipher) {
    private var buf = ByteArray(0)
    private var pos = 0

    fun readFully(out: ByteArray, off: Int, len: Int) {
        var o = 0
        while (o < len) {
            if (pos >= buf.size) {
                buf = cipher.decrypt(readMsg(kcp, 0))
                pos = 0
                continue
            }
            val n = minOf(len - o, buf.size - pos)
            System.arraycopy(buf, pos, out, off + o, n)
            pos += n
            o += n
        }
    }
}

internal class VayNoiseOut(private val kcp: VayKcpConn, private val cipher: NoiseCipher) {
    fun write(data: ByteArray, off: Int, len: Int) {
        var o = 0
        while (o < len) {
            val n = minOf(NoiseInitiator.MAX_PLAIN, len - o)
            writeMsg(kcp, cipher.encrypt(data.copyOfRange(off + o, off + o + n)))
            o += n
        }
    }
}

internal fun readMsg(kcp: VayKcpConn, timeoutMs: Long): ByteArray {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    fun left(): Long = if (timeoutMs <= 0) 0L else maxOf(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))
    val l = ByteArray(2)
    kcp.readFully(l, 0, 2, left())
    val m = ByteArray(((l[0].toInt() and 0xff) shl 8) or (l[1].toInt() and 0xff))
    kcp.readFully(m, 0, m.size, left())
    return m
}

internal fun writeMsg(kcp: VayKcpConn, m: ByteArray) {
    val v = ByteArray(2 + m.size)
    v[0] = (m.size ushr 8).toByte(); v[1] = m.size.toByte()
    System.arraycopy(m, 0, v, 2, m.size)
    kcp.write(v, 0, v.size)
}

// ------------------------------------------------------------------------------------------------------------- smux v2
/** smux protocol v2 client session over the Noise channel. */
internal class VaySmuxSession(private val kcp: VayKcpConn, private val inp: VayNoiseIn, private val outp: VayNoiseOut, private val keep: () -> Boolean) {
    private val streams = java.util.concurrent.ConcurrentHashMap<Int, VaySmuxStream>()
    private val wlock = Any()
    private val nextId = AtomicInteger(1)
    private val closedFlag = AtomicBoolean(false)
    @Volatile private var lastRecv = System.nanoTime()
    val isClosed: Boolean get() = closedFlag.get()

    init {
        daemon("vay-smux-rx") { recvLoop() }
        daemon("vay-smux-ka") { keepaliveLoop() }
        daemon("vay-smux-dog") { watchdogLoop() }
    }

    /** Independent of the writers (which can block on a full send window): closes a tunnel that hears nothing. */
    private fun watchdogLoop() {
        var unused = 0
        while (!isClosed) {
            Thread.sleep(1000)
            val quiet = (System.nanoTime() - kcp.lastInputNs) / 1_000_000L
            if (quiet > DEAD_MS) return                      // daemon() closes the session: the next open() builds a new one
            if (streams.isNotEmpty() || keep()) unused = 0
            else if (++unused > UNUSED_S) return             // left over from a ping test: it only took bandwidth from the VPN's own tunnel
        }
    }

    private fun daemon(name: String, body: () -> Unit) {
        val t = Thread({ try { body() } catch (e: Throwable) { } finally { close() } }, name)
        t.isDaemon = true
        t.start()
    }

    fun close() {
        if (!closedFlag.compareAndSet(false, true)) return
        for (s in streams.values) s.wake()
        streams.clear()
        kcp.close()
    }

    internal fun writeFrame(cmd: Int, sid: Int, data: ByteArray, off: Int, len: Int) {
        if (isClosed) throw IOException("vdns: session closed")
        val f = ByteArray(8 + len)
        f[0] = VERSION.toByte(); f[1] = cmd.toByte()
        f[2] = len.toByte(); f[3] = (len ushr 8).toByte()
        f[4] = sid.toByte(); f[5] = (sid ushr 8).toByte(); f[6] = (sid ushr 16).toByte(); f[7] = (sid ushr 24).toByte()
        System.arraycopy(data, off, f, 8, len)
        try {
            synchronized(wlock) { outp.write(f, 0, f.size) }
        } catch (e: IOException) { close(); throw e }
    }

    internal fun forget(id: Int) { streams.remove(id) }

    fun openStream(): VaySmuxStream {
        if (isClosed) throw IOException("vdns: session closed")
        // Full (all apps reconnect at once right after connecting): wait a moment for a free slot instead of failing.
        val until = System.nanoTime() + 3_000_000_000L
        while (streams.size >= MAX_STREAMS) {
            if (isClosed) throw IOException("vdns: session closed")
            if (System.nanoTime() > until) throw TooManyStreams()
            Thread.sleep(20)
        }
        val sid = nextId.addAndGet(2)
        val st = VaySmuxStream(sid, this)
        streams[sid] = st
        try { writeFrame(CMD_SYN, sid, EMPTY, 0, 0) } catch (e: IOException) { streams.remove(sid); throw e }
        return st
    }

    private fun recvLoop() {
        val hdr = ByteArray(8)
        while (!isClosed) {
            inp.readFully(hdr, 0, 8)
            lastRecv = System.nanoTime()
            if ((hdr[0].toInt() and 0xff) != VERSION) return
            val cmd = hdr[1].toInt() and 0xff
            val len = (hdr[2].toInt() and 0xff) or ((hdr[3].toInt() and 0xff) shl 8)
            val sid = (hdr[4].toInt() and 0xff) or ((hdr[5].toInt() and 0xff) shl 8) or ((hdr[6].toInt() and 0xff) shl 16) or ((hdr[7].toInt() and 0xff) shl 24)
            when (cmd) {
                CMD_NOP, CMD_SYN -> {}
                CMD_FIN -> streams[sid]?.fin()
                CMD_PSH -> {
                    val d = ByteArray(len)
                    if (len > 0) inp.readFully(d, 0, len)
                    streams[sid]?.push(d)
                }
                CMD_UPD -> {
                    val u = ByteArray(8)
                    inp.readFully(u, 0, 8)
                    val consumed = (u[0].toInt() and 0xff) or ((u[1].toInt() and 0xff) shl 8) or ((u[2].toInt() and 0xff) shl 16) or ((u[3].toInt() and 0xff) shl 24)
                    val window = (u[4].toInt() and 0xff) or ((u[5].toInt() and 0xff) shl 8) or ((u[6].toInt() and 0xff) shl 16) or ((u[7].toInt() and 0xff) shl 24)
                    streams[sid]?.update(consumed, window)
                }
                else -> return
            }
        }
    }

    private fun keepaliveLoop() {
        while (!isClosed) {
            Thread.sleep(KEEPALIVE_MS)
            writeFrame(CMD_NOP, 0, EMPTY, 0, 0)
            if ((System.nanoTime() - lastRecv) / 1_000_000L > IDLE_TIMEOUT_MS) return
        }
    }

    companion object {
        internal const val VERSION = 2
        internal const val CMD_SYN = 0
        internal const val CMD_FIN = 1
        internal const val CMD_PSH = 2
        internal const val CMD_NOP = 3
        internal const val CMD_UPD = 4
        // Per-stream receive window: the peer may have this much unacknowledged data in flight, so it bounds one stream's speed
        // to window / RTT.  1 MB lets a single stream reach ~80 Mbit/s at 100 ms; lower it if latency under load matters more.
        internal const val MAX_STREAM_BUFFER = 1024 * 1024
        // header (8) + payload fill exactly one Noise message (4096), so a frame is never split into a 4096 + 8 byte pair
        internal const val MAX_FRAME = NoiseInitiator.MAX_PLAIN - 8
        internal const val INITIAL_PEER_WINDOW = 65_536
        // Same as the server (AJK-VPN src/vaydns/smux.rs). It was 256 on both sides: TikTok / Facebook + DNS right after
        // connecting filled it, the server answered new streams with FIN at once, and the latency test showed "Timeout".
        private const val MAX_STREAMS = 2048
        internal val EMPTY = ByteArray(0)
    }
}

/** The shared tunnel is full: NOT a reason to close it (that dropped every connection of every app). */
class TooManyStreams : IOException("vdns: too many streams")

/** One tunnelled connection (an smux stream). Blocking read / write / close. */
class VaySmuxStream internal constructor(private val id: Int, private val sess: VaySmuxSession) {
    private val lock = ReentrantLock()
    private val rcond = lock.newCondition()
    private val wcond = lock.newCondition()
    private val chunks = java.util.ArrayDeque<ByteArray>()
    private var cur: ByteArray? = null
    private var curPos = 0
    private var numRead = 0
    private var incr = 0
    private var fin = false
    private var numWritten = 0
    private var peerConsumed = 0
    private var peerWindow = VaySmuxSession.INITIAL_PEER_WINDOW
    private val closedFlag = AtomicBoolean(false)

    internal fun wake() { lock.withLock { fin = true; rcond.signalAll(); wcond.signalAll() } }
    internal fun push(d: ByteArray) { lock.withLock { chunks.addLast(d); rcond.signalAll() } }
    internal fun fin() { lock.withLock { fin = true; rcond.signalAll() } }
    internal fun update(consumed: Int, window: Int) { lock.withLock { peerConsumed = consumed; peerWindow = window; wcond.signalAll() } }

    /** Reads at least one byte; -1 when the peer closed or the session ended. */
    fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        var notify = 0
        var send = false
        var got = 0
        lock.withLock {
            while (true) {
                if (cur == null) { cur = chunks.pollFirst(); curPos = 0 }
                val c = cur
                if (c != null) {
                    val n = minOf(len, c.size - curPos)
                    System.arraycopy(c, curPos, b, off, n)
                    curPos += n
                    if (curPos >= c.size) cur = null
                    got = n
                    numRead += n
                    incr += n
                    if (incr >= VaySmuxSession.MAX_STREAM_BUFFER / 4 || numRead == n) { notify = numRead; send = true; incr = 0 }
                    break
                }
                if (fin || closedFlag.get() || sess.isClosed) return -1
                rcond.await()
            }
        }
        if (send) {
            val u = ByteArray(8)
            for (i in 0 until 4) { u[i] = (notify ushr (8 * i)).toByte(); u[4 + i] = (VaySmuxSession.MAX_STREAM_BUFFER ushr (8 * i)).toByte() }
            try { sess.writeFrame(VaySmuxSession.CMD_UPD, id, u, 0, 8) } catch (e: IOException) { }
        }
        return got
    }

    /** Writes everything, honouring the peer's window. */
    fun write(b: ByteArray, off0: Int, len0: Int) {
        var off = off0
        var len = len0
        while (len > 0) {
            var take = 0
            lock.withLock {
                while (true) {
                    if (closedFlag.get() || sess.isClosed) throw IOException("vdns: stream closed")
                    val inflight = numWritten - peerConsumed
                    if (inflight < 0) throw IOException("vdns: bad window")
                    val win = peerWindow.toLong() - inflight.toLong()
                    if (win > 0) { take = minOf(win, len.toLong()).toInt(); break }
                    wcond.await(1, TimeUnit.SECONDS)
                }
            }
            var o = 0
            while (o < take) {
                val n = minOf(VaySmuxSession.MAX_FRAME, take - o)
                sess.writeFrame(VaySmuxSession.CMD_PSH, id, b, off + o, n)
                lock.withLock { numWritten += n }
                o += n
            }
            off += take
            len -= take
        }
    }

    fun close() {
        if (!closedFlag.compareAndSet(false, true)) return
        sess.forget(id)
        try { sess.writeFrame(VaySmuxSession.CMD_FIN, id, VaySmuxSession.EMPTY, 0, 0) } catch (e: IOException) { }
        wake()
    }
}

// ------------------------------------------------------------------------------------------------------------- DNS links
/** Moves DNS query packets to the resolver (or server) and hands responses back. */
internal interface VayLink {
    fun send(query: ByteArray)
    fun close()
}

private fun hostPort(s: String, def: Int): Pair<String, Int> {
    val x = s.trim()
    if (x.startsWith("[")) {
        val e = x.indexOf(']')
        val h = x.substring(1, e)
        val tail = x.substring(e + 1)
        return Pair(h, if (tail.startsWith(":")) tail.substring(1).toInt() else def)
    }
    if (x.count { it == ':' } == 1) { val i = x.indexOf(':'); return Pair(x.substring(0, i), x.substring(i + 1).toInt()) }
    return Pair(x, def)
}

private class UdpLink(host: String, port: Int, private val onResp: (ByteArray) -> Unit) : VayLink {
    private val ports = UdpPorts(InetSocketAddress(InetAddress.getByName(host), port), "vay-udp-rx") { d, n -> onResp(d.copyOf(n)) }

    // A query that cannot be sent (no network for a moment) is a lost one: KCP sends it again, and the watchdog ends a dead tunnel.
    override fun send(query: ByteArray) { try { ports.send(query, query.size) } catch (e: IOException) { } }

    override fun close() = ports.close()
}

private class DotLink(host: String, port: Int, private val onResp: (ByteArray) -> Unit, private val onFail: () -> Unit) : VayLink {
    private val sock: SSLSocket
    private val out: java.io.OutputStream
    @Volatile private var closed = false

    init {
        val raw = java.net.Socket()
        raw.connect(InetSocketAddress(host, port), 10_000)
        sock = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, port, true) as SSLSocket
        sock.soTimeout = 10_000
        sock.startHandshake()
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, sock.session)) { sock.close(); throw IOException("DoT: certificate does not match $host") }
        sock.soTimeout = 0
        out = sock.outputStream
        val inp = java.io.DataInputStream(java.io.BufferedInputStream(sock.inputStream))
        val t = Thread({
            try {
                while (!closed) {
                    val n = inp.readUnsignedShort()
                    val b = ByteArray(n)
                    inp.readFully(b)
                    onResp(b)
                }
            } catch (e: Exception) { if (!closed) onFail() }
        }, "vay-dot-rx")
        t.isDaemon = true
        t.start()
    }

    override fun send(query: ByteArray) {
        val f = ByteArray(2 + query.size)
        f[0] = (query.size ushr 8).toByte(); f[1] = query.size.toByte()
        System.arraycopy(query, 0, f, 2, query.size)
        try { synchronized(out) { out.write(f); out.flush() } } catch (e: IOException) { if (!closed) onFail() }
    }

    override fun close() { closed = true; try { sock.close() } catch (e: IOException) { } }
}

private class DohLink(private val url: String, private val onResp: (ByteArray) -> Unit, private val onFail: () -> Unit) : VayLink {
    private val queue = LinkedBlockingQueue<ByteArray>(64)
    @Volatile private var closed = false
    private val fails = AtomicInteger(0)

    init {
        if (!url.startsWith("https://")) throw IOException("DoH resolver must be an https:// URL")
        for (i in 0 until WORKERS) {
            val t = Thread({ worker() }, "vay-doh-$i")
            t.isDaemon = true
            t.start()
        }
    }

    private fun worker() {
        while (!closed) {
            val q = try { queue.poll(1, TimeUnit.SECONDS) } catch (e: InterruptedException) { return } ?: continue
            try {
                val c = URL(url).openConnection() as HttpsURLConnection
                c.connectTimeout = 10_000
                c.readTimeout = 15_000
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/dns-message")
                c.setRequestProperty("Accept", "application/dns-message")
                c.setFixedLengthStreamingMode(q.size)
                c.outputStream.use { it.write(q) }
                if (c.responseCode == 200) {
                    val body = c.inputStream.use { it.readBytes() }
                    fails.set(0)
                    onResp(body)
                } else {
                    c.errorStream?.close()
                    if (fails.incrementAndGet() > 200) onFail()
                }
            } catch (e: Exception) {
                if (closed) return
                if (fails.incrementAndGet() > 200) { onFail(); return }
            }
        }
    }

    override fun send(query: ByteArray) {
        if (!queue.offer(query)) { queue.poll(); queue.offer(query) }       // drop the oldest query when saturated
    }

    override fun close() { closed = true; queue.clear() }

    companion object { private const val WORKERS = 16 }
}

// ------------------------------------------------------------------------------------------------------------- tunnel
internal class VayTunnel private constructor(val session: VaySmuxSession, private val kcp: VayKcpConn, private val link: VayLink) {
    val alive: Boolean get() = !session.isClosed

    fun close() { session.close(); kcp.close(); link.close() }

    companion object {
        private val rnd = SecureRandom()

        /** [target]: "host[:port]" (UDP), "tls://host[:port]" (DoT) or "https://host/path" (DoH). */
        fun connect(
            domainStr: String, recordStr: String, pubkeyHex: String, target: String,
            keep: () -> Boolean = { true }, opening: (VayKcpConn) -> Unit = { }
        ): VayTunnel {
            val domain = VayDnsMsg.parseName(domainStr)
            val rtype = VayDnsMsg.recordType(recordStr)
            val pub = NoiseInitiator.unhex(pubkeyHex) ?: throw IOException("VDNS public key must be 64 hex characters")
            val cap = VayDnsMsg.nameCapacity(domain, DEFAULT_MAX_QNAME, 0)
            val mtu = cap - (CLIENT_ID_LEN + 1)
            if (mtu < 25) throw IOException("VDNS domain too long: KCP MTU would be $mtu")
            val cid = ByteArray(CLIENT_ID_LEN).also { rnd.nextBytes(it) }
            val kcp = VayKcpConn(rnd.nextInt(), mtu, KCP_SND_WINDOW, KCP_RCV_WINDOW)
            opening(kcp)
            val polls = AtomicInteger(0)
            val lastDataNs = java.util.concurrent.atomic.AtomicLong(0L)
            val dead = AtomicBoolean(false)
            val failure = { dead.set(true); kcp.close() }

            val onResp: (ByteArray) -> Unit = fun(b: ByteArray) {
                val payload = try { VayDnsMsg.payload(VayDnsMsg.parseResponse(b, b.size), domain, rtype) } catch (e: Exception) { null } ?: return
                var p = 0
                var any = false
                while (p + 2 <= payload.size) {
                    val l = ((payload[p].toInt() and 0xff) shl 8) or (payload[p + 1].toInt() and 0xff)
                    if (p + 2 + l > payload.size) break
                    kcp.input(payload.copyOfRange(p + 2, p + 2 + l))
                    p += 2 + l
                    any = true
                }
                if (any) {
                    lastDataNs.set(System.nanoTime())
                    repeat(POLL_CREDITS) { if (polls.get() < POLL_LIMIT) polls.incrementAndGet() }     // ramp the queries in flight up while data flows
                    kcp.kick()
                }
            }

            val link: VayLink = try {
                when {
                    target.startsWith("https://") -> DohLink(target, onResp, failure)
                    target.startsWith("tls://") || target.startsWith("dot://") || target.startsWith("tcp-tls://") -> {
                        val hp = hostPort(target.substringAfter("://"), 853)
                        DotLink(hp.first, hp.second, onResp, failure)
                    }
                    else -> { val hp = hostPort(target, 53); UdpLink(hp.first, hp.second, onResp) }
                }
            } catch (e: IOException) { kcp.close(); throw e }

            // sender: one KCP packet per query, plus polls so the server can send us data
            val sender = Thread({
                var delay = INIT_POLL_MS
                var refillNs = 0L
                try {
                    while (!kcp.closed) {
                        val nowNs = System.nanoTime()
                        if (nowNs - refillNs >= POLL_REFILL_MS * 1_000_000L && polls.get() < POLL_FLOOR &&
                            (nowNs - lastDataNs.get()) / 1_000_000L < POLL_FLOOR_MS) {
                            refillNs = nowNs
                            while (true) {                       // refill credits lost with dropped answers (CAS: Android 5 has no updateAndGet)
                                val c = polls.get()
                                if (c >= POLL_FLOOR || polls.compareAndSet(c, POLL_FLOOR)) break
                            }
                        }
                        var pkt = kcp.awaitOut(delay) { polls.get() > 0 }
                        val timer = pkt == null && polls.get() == 0
                        if (polls.get() > 0 && !timer) polls.decrementAndGet()
                        delay = if (timer) minOf(delay * 2, MAX_POLL_MS) else INIT_POLL_MS
                        if (kcp.closed) break
                        val raw: ByteArray
                        if (pkt != null && pkt.isNotEmpty()) {
                            raw = ByteArray(CLIENT_ID_LEN + 1 + pkt.size)
                            System.arraycopy(cid, 0, raw, 0, CLIENT_ID_LEN)
                            raw[CLIENT_ID_LEN] = pkt.size.toByte()
                            System.arraycopy(pkt, 0, raw, CLIENT_ID_LEN + 1, pkt.size)
                        } else {
                            raw = ByteArray(CLIENT_ID_LEN + NONCE_LEN)
                            System.arraycopy(cid, 0, raw, 0, CLIENT_ID_LEN)
                            val nonce = ByteArray(NONCE_LEN).also { rnd.nextBytes(it) }
                            System.arraycopy(nonce, 0, raw, CLIENT_ID_LEN, NONCE_LEN)
                        }
                        link.send(VayDnsMsg.buildQuery(rnd.nextInt() and 0xffff, raw, domain, DEFAULT_MAX_QNAME, 0, rtype))
                    }
                } catch (e: Exception) { }
                kcp.close()
                link.close()
            }, "vay-send")
            sender.isDaemon = true
            sender.start()

            // Noise handshake, then smux
            try {
                val ini = NoiseInitiator(pub)
                writeMsg(kcp, ini.firstMessage())
                val m2 = readMsg(kcp, HANDSHAKE_TIMEOUT_MS)
                val (send, recv) = ini.readSecond(m2)
                val sess = VaySmuxSession(kcp, VayNoiseIn(kcp, recv), VayNoiseOut(kcp, send), keep)
                return VayTunnel(sess, kcp, link)
            } catch (e: SocketTimeoutException) {
                kcp.close(); link.close()
                throw IOException("VDNS: handshake timed out (check the domain, the public key, the NS record and UDP 53)")
            } catch (e: Exception) {
                kcp.close(); link.close()
                throw if (e is IOException) e else IOException("VDNS: ${e.message}")
            }
        }
    }
}

/** Entry point used by [AjkClient]: shared tunnels keyed by server, one smux stream per connection. */
object VayDns {
    /** One server. Only those who want THIS server wait while it is opened: a dead one takes 15 s to give up. */
    private class Slot(val key: String) {
        @Volatile var tunnel: VayTunnel? = null
        @Volatile var opening: VayKcpConn? = null
        @Volatile var dropped = false
    }

    private val slots = HashMap<String, Slot>()
    @Volatile private var keepKey: String? = null

    private fun target(p: Profile): String {
        val r = p.resolver.trim()
        if (r.isNotEmpty()) return r
        val a = if (p.address.contains(':') && !p.address.startsWith("[")) "[" + p.address + "]" else p.address
        return a + ":" + p.port
    }

    private fun key(p: Profile) = p.host + "|" + p.pubkey + "|" + p.dnsType + "|" + target(p)

    /** The VPN's own server: its tunnel stays open. Others (ping tests) end when nobody has used them for a while. */
    @JvmStatic
    fun keep(p: Profile) { keepKey = key(p) }

    @JvmStatic
    @Throws(IOException::class)
    fun open(p: Profile): VaySmuxStream {
        val key = key(p)
        for (attempt in 0 until 3) {
            val slot = synchronized(this) { slots.getOrPut(key) { Slot(key) } }
            val t: VayTunnel = synchronized(slot) {
                val ex = slot.tunnel
                if (slot.dropped) null
                else if (ex != null && ex.alive) ex
                else {
                    ex?.close()
                    val n = try {
                        VayTunnel.connect(p.host, p.dnsType, p.pubkey, target(p), { keepKey == key }) {
                            slot.opening = it
                            if (slot.dropped) it.close()
                        }
                    } finally {
                        slot.opening = null
                    }
                    slot.tunnel = n
                    if (slot.dropped) { n.close(); null } else n
                }
            } ?: continue                                     // the network changed meanwhile: from the start
            try { return t.session.openStream() } catch (e: TooManyStreams) {
                throw e                                       // the tunnel is fine, just busy: keep it for everyone else
            } catch (e: IOException) {
                if (t.alive) throw e                          // not the tunnel's fault: never tear down a working tunnel
                t.close()
                if (attempt == 2) throw e
            }
        }
        throw IOException("VDNS: cannot open stream")
    }

    /** Drops every tunnel (network change / disconnect), also one that is just being opened. Never waits. */
    @JvmStatic
    fun reset() {
        val all = synchronized(this) { val l = ArrayList(slots.values); slots.clear(); l }
        for (s in all) {
            s.dropped = true
            s.opening?.close()
            s.tunnel?.close()
        }
    }
}
