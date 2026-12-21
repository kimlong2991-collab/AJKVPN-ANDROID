package com.ajkvpn.kh.core

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/*
 * UDP transport ("udp", the rpanel UDP inbound): the VDNS engine over plain UDP datagrams.
 *
 *   KCP      reliable stream (VayKcpConn)
 *   Noise    Noise_NK_25519_ChaChaPoly_BLAKE2s, server key = pubkey= of the link
 *   smux v2  one stream per connection; each stream carries a normal AJK channel (hello, secret, command)
 *
 * No DNS, no polling: every KCP packet goes out at once, so it is as fast as KCP itself.
 *
 * The server listens on a whole PORT RANGE (ports= of the link, e.g. 20000-20999). Before connecting, the app pings
 * ports of the range at once and keeps the ones that answer, fastest first. When the port in use stops answering
 * (the network blocks or throttles it), the tunnel is closed, the port is put aside for a while and the next
 * connection probes again and moves to another port.
 *
 * Every datagram is masked so it looks like random bytes:
 *   datagram = salt(8) | ChaCha20(key, nonce = 0000 | salt) XOR body,   key = BLAKE2s("AJK-UDP obfs v1" | server pubkey)
 *   app -> server body:  cid(8) | KCP packet      or  "AJKUPING" | nonce(8) | padding
 *   server -> app body:  KCP packet               or  "AJKUPONG" | nonce(8) | port ranges as text
 */

private const val U_KCP_MTU = 1280                 // salt + cid + 1280 = 1296 bytes of UDP payload: no fragments on PPPoE / mobile
private const val U_SND_WINDOW = 1024
private const val U_RCV_WINDOW = 2048
private const val U_CID_LEN = 8
private const val U_SALT = 8
private const val U_HANDSHAKE_MS = 6_000L
private const val U_DEAD_MS = 7_000L               // smux sends a keepalive every 2 s and the server acks it: 7 s of silence = blocked
private const val U_BAD_MS = 120_000L              // a port that died is skipped this long (unless nothing else answers)
private const val U_PROBE_MAX = 512                // ports pinged per probe (a random sample of bigger ranges)
private const val U_PROBE_WANT = 6                 // stop probing early once this many ports answered
private const val U_PROBE_MS = 2_500L
private const val U_PING_LEN = 64                  // the server never answers with more bytes than the ping had

private val PING = "AJKUPING".toByteArray(Charsets.US_ASCII)
private val PONG = "AJKUPONG".toByteArray(Charsets.US_ASCII)

/** Masking of the UDP transport's datagrams (see the top of this file). */
internal object UdpMask {
    private val rnd = SecureRandom()
    private val base = rnd.nextLong()
    private val ctr = AtomicLong()

    fun key(pub: ByteArray): ByteArray = Blake2s.hash("AJK-UDP obfs v1".toByteArray(Charsets.US_ASCII), pub)

    private fun nonce(d: ByteArray, off: Int): ByteArray { val n = ByteArray(12); System.arraycopy(d, off, n, 4, U_SALT); return n }

    /** salt | masked(head + body[off, off+len)) */
    fun seal(key: ByteArray, head: ByteArray?, body: ByteArray, off: Int, len: Int): ByteArray {
        val h = head?.size ?: 0
        val out = ByteArray(U_SALT + h + len)
        var s = base xor (ctr.incrementAndGet() * -0x61c8864680b583ebL)
        for (i in 0 until U_SALT) { out[i] = s.toByte(); s = s ushr 8 }
        if (head != null) System.arraycopy(head, 0, out, U_SALT, h)
        System.arraycopy(body, off, out, U_SALT + h, len)
        FastChaPoly.xor0(key, nonce(out, 0), out, U_SALT, h + len)
        return out
    }

    /** The unmasked body, or null when the datagram is too short to be ours. */
    fun open(key: ByteArray, d: ByteArray, len: Int): ByteArray? {
        if (len < U_SALT + 8) return null
        val b = d.copyOfRange(U_SALT, len)
        FastChaPoly.xor0(key, nonce(d, 0), b, 0, b.size)
        return b
    }
}

/** Port range text ("20000-20999,30000-30100") -> ranges, and the probe that finds the ports that work. */
object UdpPorts {
    class Hit(@JvmField val port: Int, @JvmField val rttMs: Long)

    private val rnd = SecureRandom()
    /** server|port -> time it may be used again */
    private val bad = ConcurrentHashMap<String, Long>()
    /** server -> ports that answered last time, fastest first */
    private val good = ConcurrentHashMap<String, List<Int>>()

    @JvmStatic
    fun parse(text: String): List<IntRange> {
        val out = ArrayList<IntRange>()
        for (part0 in text.split(',')) {
            val part = part0.trim()
            if (part.isEmpty()) continue
            val d = part.indexOf('-')
            val a: Int; val b: Int
            if (d > 0) { a = part.substring(0, d).trim().toInt(); b = part.substring(d + 1).trim().toInt() }
            else { a = part.toInt(); b = a }
            val lo = minOf(a, b); val hi = maxOf(a, b)
            if (lo < 1 || hi > 65535) throw IllegalArgumentException("UDP ports must be 1-65535")
            out.add(lo..hi)
        }
        if (out.isEmpty()) throw IllegalArgumentException("UDP needs a port range, e.g. 20000-20999")
        out.sortBy { it.first }
        val merged = ArrayList<IntRange>()
        for (r in out) {
            val l = merged.lastOrNull()
            if (l != null && r.first <= l.last + 1) merged[merged.size - 1] = l.first..maxOf(l.last, r.last) else merged.add(r)
        }
        return merged
    }

    @JvmStatic
    fun text(r: List<IntRange>): String = r.joinToString(",") { if (it.first == it.last) "${it.first}" else "${it.first}-${it.last}" }

    fun markBad(server: String, port: Int) { bad["$server|$port"] = System.currentTimeMillis() + U_BAD_MS }

    private fun isBad(server: String, port: Int): Boolean {
        val t = bad["$server|$port"] ?: return false
        if (t > System.currentTimeMillis()) return true
        bad.remove("$server|$port")
        return false
    }

    fun forget() { good.clear(); bad.clear() }

    /** Ports to ping: last good ones first, then the range (a random sample when it is big), bad ones left out. */
    private fun candidates(server: String, ranges: List<IntRange>): List<Int> {
        val total = ranges.sumOf { it.last - it.first + 1 }
        val set = LinkedHashSet<Int>()
        good[server]?.forEach { p -> if (ranges.any { p in it } && !isBad(server, p)) set.add(p) }
        if (total <= U_PROBE_MAX) {
            for (r in ranges) for (p in r) if (!isBad(server, p)) set.add(p)
        } else {
            set.add(ranges[0].first)
            var guard = 0
            while (set.size < U_PROBE_MAX && guard++ < U_PROBE_MAX * 4) {
                var k = rnd.nextInt(total)
                for (r in ranges) {
                    val n = r.last - r.first + 1
                    if (k < n) { val p = r.first + k; if (!isBad(server, p)) set.add(p); break }
                    k -= n
                }
            }
        }
        if (set.isEmpty()) for (r in ranges) for (p in r) { set.add(p); if (set.size >= U_PROBE_MAX) break }   // everything is "bad": try anyway
        return set.toList()
    }

    /**
     * Pings the ports of [ranges] on [ip] at once (masked, like real traffic) and returns the ones that answered,
     * fastest first. Two rounds: ports that did not answer the first ping get a second one.
     */
    @JvmStatic
    fun probe(ip: InetAddress, ranges: List<IntRange>, key: ByteArray): List<Hit> {
        val server = ip.hostAddress ?: ip.toString()
        val ports = candidates(server, ranges)
        val sock = DatagramSocket()
        val hits = ConcurrentHashMap<Int, Long>()
        val sent = ConcurrentHashMap<Long, Pair<Int, Long>>()      // nonce -> (port, sent at ns)
        try {
            sock.soTimeout = 50
            try { sock.receiveBufferSize = 1 shl 20 } catch (e: Exception) { }
            val deadline = System.nanoTime() + U_PROBE_MS * 1_000_000L
            val buf = ByteArray(2048)
            val pkt = DatagramPacket(buf, buf.size)
            var firstHitNs = 0L
            /** Reads pongs for up to [ms]; with [settle], returns 150 ms after the first answer (or once enough answered). */
            fun receiveFor(ms: Long, settle: Boolean = false) {
                val until = System.nanoTime() + ms * 1_000_000L
                while (System.nanoTime() < until && System.nanoTime() < deadline) {
                    if (settle && (hits.size >= U_PROBE_WANT || (firstHitNs != 0L && System.nanoTime() - firstHitNs > 150_000_000L))) return
                    try {
                        pkt.length = buf.size
                        sock.receive(pkt)
                    } catch (e: SocketTimeoutException) { continue } catch (e: IOException) { continue }
                    val b = UdpMask.open(key, buf, pkt.length) ?: continue
                    if (b.size < 16 || !b.copyOfRange(0, 8).contentEquals(PONG)) continue
                    var n = 0L
                    for (i in 15 downTo 8) n = (n shl 8) or (b[i].toLong() and 0xff)
                    val s = sent[n] ?: continue
                    if (pkt.port != s.first) continue
                    hits.putIfAbsent(s.first, (System.nanoTime() - s.second) / 1_000_000L)
                    if (firstHitNs == 0L) firstHitNs = System.nanoTime()
                }
            }
            for (round in 0 until 2) {
                val todo = ports.filter { !hits.containsKey(it) }
                var i = 0
                for (p in todo) {
                    val body = ByteArray(U_PING_LEN)
                    rnd.nextBytes(body)
                    System.arraycopy(PING, 0, body, 0, 8)
                    var n = 0L
                    for (j in 15 downTo 8) n = (n shl 8) or (body[j].toLong() and 0xff)
                    sent[n] = Pair(p, System.nanoTime())
                    val d = UdpMask.seal(key, null, body, 0, body.size)
                    try { sock.send(DatagramPacket(d, d.size, InetSocketAddress(ip, p))) } catch (e: IOException) { }
                    if (++i % 32 == 0) receiveFor(4)                  // paced: a burst of 500 pings is dropped by some routers
                    if (hits.size >= U_PROBE_WANT) break
                }
                receiveFor(if (round == 0) 900 else 1200, settle = true)   // ends ~150 ms after the first answer
                if (hits.size >= 1) break
                if (System.nanoTime() >= deadline) break
            }
        } finally {
            sock.close()
        }
        val list = hits.entries.map { Hit(it.key, it.value) }.sortedBy { it.rttMs }
        if (list.isNotEmpty()) good[server] = list.map { it.port }
        return list
    }
}

/** One live UDP tunnel: a connected UDP socket on the chosen port, KCP, Noise and smux. */
internal class UdptLink private constructor(
    val session: VaySmuxSession,
    private val kcp: VayKcpConn,
    private val sock: DatagramSocket,
    val port: Int
) {
    @Volatile private var closed = false
    val alive: Boolean get() = !closed && !session.isClosed

    fun close() { closed = true; session.close(); kcp.close(); sock.close() }

    companion object {
        private val rnd = SecureRandom()

        /** Connects to [ip]:[port]; throws when the Noise handshake does not finish in time. */
        fun connect(ip: InetAddress, port: Int, key: ByteArray, pub: ByteArray, onDead: (Int) -> Unit): UdptLink {
            val cid = ByteArray(U_CID_LEN).also { rnd.nextBytes(it) }
            val kcp = VayKcpConn(rnd.nextInt(), U_KCP_MTU, U_SND_WINDOW, U_RCV_WINDOW)
            val sock = DatagramSocket()
            val lastRx = AtomicLong(System.nanoTime())
            try {
                sock.connect(InetSocketAddress(ip, port))
                try { sock.receiveBufferSize = 4 shl 20 } catch (e: Exception) { }
                try { sock.sendBufferSize = 2 shl 20 } catch (e: Exception) { }
                try { sock.trafficClass = 0x10 } catch (e: Exception) { }   // IPTOS_LOWDELAY
            } catch (e: Exception) { kcp.close(); sock.close(); throw IOException("UDP: ${e.message}") }

            val rx = Thread({
                val buf = ByteArray(4096)
                val pkt = DatagramPacket(buf, buf.size)
                while (!kcp.closed) {
                    try {
                        pkt.length = buf.size
                        sock.receive(pkt)
                    } catch (e: java.net.PortUnreachableException) {
                        try { Thread.sleep(50) } catch (x: InterruptedException) { }
                        continue
                    } catch (e: Exception) { break }
                    val b = UdpMask.open(key, buf, pkt.length) ?: continue
                    if (b.size >= 8 && b.copyOfRange(0, 8).contentEquals(PONG)) continue
                    lastRx.set(System.nanoTime())
                    kcp.input(b)
                }
                kcp.close()
            }, "udp-rx")
            rx.isDaemon = true
            rx.start()

            val tx = Thread({
                // A failed send is not the end: Android throws ENOBUFS under load or a short ENETUNREACH while the network
                // changes, and KCP sends the packet again. Only sends that keep failing (a local firewall, a dead route)
                // close the tunnel; a path that silently drops everything is caught by the watchdog below.
                var failSince = 0L
                try {
                    while (!kcp.closed) {
                        val p = kcp.awaitOut(1000) { false } ?: continue
                        if (p.isEmpty()) continue
                        val d = UdpMask.seal(key, cid, p, 0, p.size)
                        try {
                            sock.send(DatagramPacket(d, d.size))
                            failSince = 0L
                        } catch (e: java.net.PortUnreachableException) {
                        } catch (e: IOException) {
                            if (sock.isClosed) break
                            val now = System.nanoTime()
                            if (failSince == 0L) failSince = now
                            else if (now - failSince > 1_500_000_000L) { onDead(port); break }
                            try { Thread.sleep(5) } catch (x: InterruptedException) { break }
                        }
                    }
                } catch (e: Exception) { }
                kcp.close()
            }, "udp-tx")
            tx.isDaemon = true
            tx.start()

            val t: UdptLink
            try {
                val ini = NoiseInitiator(pub)
                writeMsg(kcp, ini.firstMessage())
                val m2 = readMsg(kcp, U_HANDSHAKE_MS)
                val (send, recv) = ini.readSecond(m2)
                val sess = VaySmuxSession(kcp, VayNoiseIn(kcp, recv), VayNoiseOut(kcp, send))
                t = UdptLink(sess, kcp, sock, port)
            } catch (e: SocketTimeoutException) {
                kcp.close(); sock.close()
                throw IOException("UDP: no handshake on port $port")
            } catch (e: Exception) {
                kcp.close(); sock.close()
                throw if (e is IOException) e else IOException("UDP: ${e.message}")
            }

            // blocked port watchdog: the server always acks smux's 2 s keepalive, so silence means the path is gone
            val dog = Thread({
                while (t.alive) {
                    try { Thread.sleep(1000) } catch (e: InterruptedException) { break }
                    if ((System.nanoTime() - lastRx.get()) / 1_000_000L > U_DEAD_MS) {
                        if (t.alive) { onDead(port); t.close() }
                        break
                    }
                }
            }, "udp-dog")
            dog.isDaemon = true
            dog.start()
            return t
        }
    }
}

/** Entry point used by [AjkClient]: one shared tunnel per server, one smux stream per connection. */
object UdpT {
    private val tunnels = HashMap<String, UdptLink>()
    /** server key -> port in use (shown in the log / status) */
    @Volatile @JvmStatic var lastPort: Int = 0
        private set

    private fun ipOf(p: Profile): InetAddress {
        val ips = Transport.lookup(p.address.trim())
        return ips.firstOrNull { it is Inet4Address } ?: ips.firstOrNull() ?: throw IOException("UDP: cannot resolve ${p.address}")
    }

    /** Probes the range and opens a tunnel on the fastest port that completes the handshake. */
    private fun build(p: Profile): UdptLink {
        val pub = NoiseInitiator.unhex(p.pubkey) ?: throw IOException("UDP transport needs the server public key (pubkey= in the link)")
        val key = UdpMask.key(pub)
        val ranges = UdpPorts.parse(if (p.ports.isEmpty()) p.port.toString() else p.ports)
        val ip = ipOf(p)
        val server = ip.hostAddress ?: p.address
        var last: IOException? = null
        for (round in 0 until 2) {
            val hits = UdpPorts.probe(ip, ranges, key)
            if (hits.isEmpty()) {
                last = IOException("UDP: no port of ${UdpPorts.text(ranges)} answers (UDP blocked, or the inbound is off)")
                continue
            }
            for (h in hits.take(3)) {
                try {
                    val t = UdptLink.connect(ip, h.port, key, pub) { dead -> UdpPorts.markBad(server, dead) }
                    lastPort = h.port
                    return t
                } catch (e: IOException) {
                    UdpPorts.markBad(server, h.port)
                    last = e
                }
            }
        }
        throw last ?: IOException("UDP: cannot connect")
    }

    @JvmStatic
    @Throws(IOException::class)
    fun open(p: Profile): VaySmuxStream {
        val key = p.address + "|" + p.ports + "|" + p.pubkey
        for (attempt in 0 until 2) {
            val t: UdptLink = synchronized(this) {
                val ex = tunnels[key]
                if (ex != null && ex.alive) ex
                else {
                    ex?.close()
                    val n = build(p)
                    tunnels[key] = n
                    n
                }
            }
            try { return t.session.openStream() } catch (e: TooManyStreams) {
                throw e
            } catch (e: IOException) {
                if (t.alive) throw e
                synchronized(this) { if (tunnels[key] === t) tunnels.remove(key) }
                t.close()
                if (attempt == 1) throw e
            }
        }
        throw IOException("UDP: cannot open stream")
    }

    /** Network changed / disconnect: drop every tunnel and what we learned about ports on the old network. */
    @JvmStatic
    fun reset() {
        val all = synchronized(this) { val l = ArrayList(tunnels.values); tunnels.clear(); l }
        for (t in all) t.close()
        UdpPorts.forget()
    }
}
