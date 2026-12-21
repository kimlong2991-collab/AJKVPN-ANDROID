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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/*
 * UDP transport ("udp", the rpanel UDP inbound): a full IP tunnel over plain UDP, like WireGuard. No KCP.
 *
 * The phone's IP packets (TCP, UDP, ICMP) are encrypted one by one and sent as datagrams; the server writes them to a
 * TUN device and NATs them to the internet. A lost packet is just lost: TCP inside the tunnel resends it itself,
 * games and calls never wait for a resend.
 *
 * The server listens on a whole PORT RANGE (ports= of the link). The app pings ports of the range, uses the fastest one
 * that answers, and when that port goes quiet it carries on from another port with the SAME session (keys, tunnel IP):
 * apps do not even notice.
 *
 *   datagram = salt(8) | ChaCha20(mask key, nonce 0000|salt) XOR body,  mask key = BLAKE2s("AJK-UDP obfs v1" | pubkey)
 *   hello      cid | 'H' | Noise NK msg 1 (payload: AJK login 40 | wanted tunnel IP 4)
 *              cid | 'h' | Noise NK msg 2 (payload: status | IP 4 | prefix | MTU 2 | gateway 4)
 *   data       cid | 'D' | counter 8 | ChaCha20-Poly1305(IP packet)        (nonce 0000|counter LE, AAD = first 17 bytes)
 *   keepalive  cid | 'K' | counter 8 | ChaCha20-Poly1305()   ->  cid | 'k' | ...      every 2 s
 *   reset      cid | 'R'  (the server lost the session: hello again, asking for the same IP)
 * Same as rpanel src/ajk/udpt.rs.
 */

private const val U_SALT = 8
private const val U_BAD_MS = 120_000L              // a port that stopped working is skipped this long (unless nothing else answers)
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

    /** Obfuscation prefix string -> bytes (same rules as rpanel decode_obfs): [crlf]/[cr]/[lf], \xHH, \r\n\t\0, else literal. */
    fun obfs(spec: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < spec.length && out.size() < 128) {
            if (spec[i] == '[') {
                val rest = spec.substring(i)
                val tok = listOf("[crlf]", "[cr]", "[lf]").firstOrNull { rest.length >= it.length && rest.substring(0, it.length).equals(it, true) }
                if (tok != null) { out.write(when (tok.lowercase()) { "[crlf]" -> byteArrayOf(13, 10); "[cr]" -> byteArrayOf(13); else -> byteArrayOf(10) }); i += tok.length; continue }
            }
            if (spec[i] == '\\' && i + 1 < spec.length) {
                val c = spec[i + 1]
                if ((c == 'x' || c == 'X') && i + 3 < spec.length) {
                    val v = spec.substring(i + 2, i + 4).toIntOrNull(16)
                    if (v != null) { out.write(v); i += 4; continue }
                }
                when (c) { 'r' -> { out.write(13); i += 2; continue }; 'n' -> { out.write(10); i += 2; continue }
                    't' -> { out.write(9); i += 2; continue }; '0' -> { out.write(0); i += 2; continue }; '\\' -> { out.write(92); i += 2; continue } }
            }
            out.write(spec[i].code and 0xff); i++
        }
        return out.toByteArray()
    }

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
    fun probe(ip: InetAddress, ranges: List<IntRange>, key: ByteArray, prefix: ByteArray = ByteArray(0)): List<Hit> {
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
                    val raw = if (prefix.isEmpty()) buf.copyOf(pkt.length)
                              else if (pkt.length >= prefix.size && buf.copyOfRange(0, prefix.size).contentEquals(prefix)) buf.copyOfRange(prefix.size, pkt.length)
                              else continue
                    val b = UdpMask.open(key, raw, raw.size) ?: continue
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
                    val d0 = UdpMask.seal(key, null, body, 0, body.size)
                    val d = if (prefix.isEmpty()) d0 else prefix + d0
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


private const val L3_CID = 8
private const val L3_HDR = 17
private const val L3_KEEP_MS = 2_000L
private const val L3_DEAD_MS = 6_000L              // no packet at all (keepalives are answered) for this long: change port
private const val L3_FATAL_MS = 45_000L            // nothing from any port for this long: give up (the service shows it)
private const val L3_HELLO_MS = 1_200L
/**
 * Tunnel MTU asked for by default. 1280 -> 1349 bytes on the wire: fits mobile networks (often 1400-1440, and 20 bytes
 * less on IPv6-only carriers with 464XLAT). With 1380 (1449 on the wire) Wi-Fi worked but mobile data showed
 * "connected, no internet": small packets passed, full-size ones were dropped by the carrier.
 */
private const val L3_DEFAULT_MTU = 1280
private val L3_PROLOGUE = "AJK-UDP L3 v1".toByteArray(Charsets.US_ASCII)

/** Sliding replay window (2048 packets) over the server's packet counters. */
internal class L3Window {
    private val size = 2048L
    private val bits = LongArray(32)
    private var top = 0L
    private var any = false

    @Synchronized fun reset() { bits.fill(0); top = 0; any = false }

    @Synchronized fun accept(n: Long): Boolean {
        fun slot(x: Long) = ((x % size) / 64).toInt()
        fun bit(x: Long) = 1L shl (x % 64).toInt()
        if (!any || n > top) {
            if (!any || n - top >= size) bits.fill(0)
            else { var k = top + 1; while (k <= n) { bits[slot(k)] = bits[slot(k)] and bit(k).inv(); k++ } }
            top = n; any = true
            bits[slot(n)] = bits[slot(n)] or bit(n)
            return true
        }
        if (top - n >= size) return false
        if (bits[slot(n)] and bit(n) != 0L) return false
        bits[slot(n)] = bits[slot(n)] or bit(n)
        return true
    }
}

/**
 * One UDP IP-tunnel session. [connect] probes the port range and logs in; then [start] runs it: [send] for packets
 * from the VPN interface, [onPacket] for packets to it. Port changes and server restarts are handled inside.
 */
class UdpL3Link private constructor(
    private val server: InetAddress,
    private val ranges: List<IntRange>,
    private val maskKey: ByteArray,
    private val pub: ByteArray,
    private val secret: String,
    private val wantMtu: Int,
    private val prefix: ByteArray
) {
    private val rnd = SecureRandom()
    private val cid = ByteArray(L3_CID).also { rnd.nextBytes(it) }
    private val serverName = server.hostAddress ?: server.toString()

    /** Tunnel address given by the server (IPv4, big endian int), MTU and gateway. */
    @Volatile var ip = 0; private set
    @Volatile var mtu = L3_DEFAULT_MTU; private set
    @Volatile var gateway = 0; private set
    /** UDP port in use (changes when the network blocks one). */
    @Volatile var port = 0; private set

    @Volatile private var txKey = ByteArray(32)
    @Volatile private var rxKey = ByteArray(32)
    private val txCtr = AtomicLong()
    private val win = L3Window()
    @Volatile private var sock: DatagramSocket = DatagramSocket()
    @Volatile private var lastRxNs = System.nanoTime()
    @Volatile private var lastGoodNs = System.nanoTime()
    @Volatile var closed = false; private set
    private val up = AtomicLong()
    private val down = AtomicLong()

    // hello in flight (initial login or after the server lost the session)
    private val helloLock = Any()
    private var pending: NoiseInitiator? = null
    private var pendingMsg: ByteArray? = null
    private var pendingSentNs = 0L
    private var helloDone: CountDownLatch? = null
    @Volatile private var helloStatus = -1

    /** Packets to the VPN interface. */
    @Volatile var onPacket: ((ByteArray, Int, Int) -> Unit)? = null
    /** The tunnel cannot go on (login refused, server gone, address changed): a message for the user. */
    @Volatile var onFatal: ((String) -> Unit)? = null

    fun bytesUp(): Long = up.get()
    fun bytesDown(): Long = down.get()
    fun ipText(): String = "${(ip ushr 24) and 255}.${(ip ushr 16) and 255}.${(ip ushr 8) and 255}.${ip and 255}"

    private fun openSock(p: Int): DatagramSocket {
        val s = DatagramSocket()
        try { s.receiveBufferSize = 4 shl 20 } catch (e: Exception) { }
        try { s.sendBufferSize = 4 shl 20 } catch (e: Exception) { }
        try { s.trafficClass = 0x10 } catch (e: Exception) { }   // IPTOS_LOWDELAY
        s.connect(InetSocketAddress(server, p))
        return s
    }

    private fun useSock(p: Int) {
        val old = sock
        sock = openSock(p)
        port = p
        try { old.close() } catch (e: Exception) { }
    }

    private fun raw(body: ByteArray) {
        val d0 = UdpMask.seal(maskKey, null, body, 0, body.size)
        val d = if (prefix.isEmpty()) d0 else prefix + d0
        try { sock.send(DatagramPacket(d, d.size)) } catch (e: IOException) { }
    }

    private fun nonce(ctr: Long): ByteArray {
        val n = ByteArray(12)
        for (i in 0 until 8) n[4 + i] = (ctr ushr (8 * i)).toByte()
        return n
    }

    private fun sealed(typ: Char, pkt: ByteArray, off: Int, len: Int): ByteArray {
        val ctr = txCtr.getAndIncrement()
        val aad = ByteArray(L3_HDR)
        System.arraycopy(cid, 0, aad, 0, L3_CID)
        aad[L3_CID] = typ.code.toByte()
        for (i in 0 until 8) aad[L3_CID + 1 + i] = (ctr ushr (8 * (7 - i))).toByte()
        val pt = if (off == 0 && len == pkt.size) pkt else pkt.copyOfRange(off, off + len)
        val ct = FastChaPoly.seal(txKey, nonce(ctr), aad, pt)
        val body = ByteArray(L3_HDR + ct.size)
        System.arraycopy(aad, 0, body, 0, L3_HDR)
        System.arraycopy(ct, 0, body, L3_HDR, ct.size)
        return body
    }

    /** One IP packet from the VPN interface into the tunnel. */
    fun send(pkt: ByteArray, off: Int, len: Int) {
        if (closed || ip == 0 || len < 20) return
        raw(sealed('D', pkt, off, len))
        up.addAndGet(len.toLong())
    }

    private fun keepalive() { if (ip != 0) raw(sealed('K', ByteArray(0), 0, 0)) }

    // ---------------------------------------------------------------------------------------------------- hello
    private fun startHello(wantIp: Int) {
        synchronized(helloLock) {
            val ini = NoiseInitiator(pub, NoiseInitiator.newPrivateKey(), L3_PROLOGUE)
            val p1 = ByteArray(46)
            System.arraycopy(AjkChannel.loginHello(secret), 0, p1, 0, 40)
            for (i in 0 until 4) p1[40 + i] = (wantIp ushr (8 * (3 - i))).toByte()
            p1[44] = (wantMtu ushr 8).toByte(); p1[45] = wantMtu.toByte()
            val m1 = ini.firstMessage(p1)
            val body = ByteArray(L3_CID + 1 + m1.size)
            System.arraycopy(cid, 0, body, 0, L3_CID)
            body[L3_CID] = 'H'.code.toByte()
            System.arraycopy(m1, 0, body, L3_CID + 1, m1.size)
            pending = ini
            pendingMsg = body
            pendingSentNs = System.nanoTime()
            helloStatus = -1
            helloDone = CountDownLatch(1)
            raw(body)
        }
    }

    private fun onHelloReply(m2: ByteArray) {
        synchronized(helloLock) {
            val ini = pending ?: return
            val r = try { ini.readSecondWithPayload(m2) } catch (e: Exception) { return }
            val p = r.third
            pending = null
            pendingMsg = null
            helloStatus = if (p.isEmpty()) 1 else p[0].toInt() and 255
            if (helloStatus == 0 && p.size >= 12) {
                val newIp = ((p[1].toInt() and 255) shl 24) or ((p[2].toInt() and 255) shl 16) or ((p[3].toInt() and 255) shl 8) or (p[4].toInt() and 255)
                val oldIp = ip
                txKey = r.first
                rxKey = r.second
                txCtr.set(0)
                win.reset()
                // never bigger than asked: a server from before per-phone MTUs answers 1380 (too big for mobile data)
                mtu = minOf(wantMtu, ((p[6].toInt() and 255) shl 8) or (p[7].toInt() and 255)).coerceAtLeast(576)
                gateway = ((p[8].toInt() and 255) shl 24) or ((p[9].toInt() and 255) shl 16) or ((p[10].toInt() and 255) shl 8) or (p[11].toInt() and 255)
                ip = newIp
                if (oldIp != 0 && oldIp != newIp) fatal("UDP: the server gave a new tunnel address, reconnecting")
            }
            helloDone?.countDown()
        }
    }

    // ---------------------------------------------------------------------------------------------------- receive
    private fun rxLoop() {
        val buf = ByteArray(65536)
        val pkt = DatagramPacket(buf, buf.size)
        while (!closed) {
            val s = sock
            try {
                pkt.length = buf.size
                s.receive(pkt)
            } catch (e: Exception) {
                if (closed) break
                if (s === sock) try { Thread.sleep(20) } catch (x: InterruptedException) { break }
                continue
            }
            val raw = if (prefix.isEmpty()) buf.copyOf(pkt.length)
                      else if (pkt.length >= prefix.size && buf.copyOfRange(0, prefix.size).contentEquals(prefix)) buf.copyOfRange(prefix.size, pkt.length)
                      else continue
            val b = UdpMask.open(maskKey, raw, raw.size) ?: continue
            if (b.size < L3_CID + 1) continue
            var same = true
            for (i in 0 until L3_CID) if (b[i] != cid[i]) { same = false; break }
            if (!same) continue                                     // a pong, or junk
            when (b[L3_CID].toInt().toChar()) {
                'h' -> onHelloReply(b.copyOfRange(L3_CID + 1, b.size))
                'R' -> {
                    lastRxNs = System.nanoTime()
                    synchronized(helloLock) { if (pending == null && ip != 0) startHello(ip) }   // the server restarted
                }
                'D', 'k' -> {
                    if (b.size < L3_HDR + 16) continue
                    var ctr = 0L
                    for (i in 0 until 8) ctr = (ctr shl 8) or (b[L3_CID + 1 + i].toLong() and 0xff)
                    val pt = try {
                        FastChaPoly.open(rxKey, nonce(ctr), b.copyOfRange(0, L3_HDR), b.copyOfRange(L3_HDR, b.size))
                    } catch (e: IOException) { continue }
                    if (!win.accept(ctr)) continue
                    val now = System.nanoTime()
                    lastRxNs = now
                    lastGoodNs = now
                    if (b[L3_CID] == 'D'.code.toByte() && pt.isNotEmpty()) {
                        down.addAndGet(pt.size.toLong())
                        onPacket?.invoke(pt, 0, pt.size)
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------- timers
    private fun timerLoop() {
        var lastKeep = 0L
        var switching = false
        while (!closed) {
            try { Thread.sleep(250) } catch (e: InterruptedException) { break }
            val now = System.nanoTime()
            synchronized(helloLock) {                              // resend a hello whose answer got lost
                val m = pendingMsg
                if (m != null && now - pendingSentNs > L3_HELLO_MS * 1_000_000L) { pendingSentNs = now; raw(m) }
            }
            if (now - lastKeep >= L3_KEEP_MS * 1_000_000L) { lastKeep = now; keepalive() }
            if ((now - lastGoodNs) / 1_000_000L > L3_FATAL_MS) { fatal("UDP: no answer from the server (UDP blocked?)"); break }
            if (!switching && (now - lastRxNs) / 1_000_000L > L3_DEAD_MS) {
                switching = true
                try { switchPort() } catch (e: Exception) { }
                lastRxNs = System.nanoTime()                       // give the new port its own few seconds
                switching = false
            }
        }
    }

    /** The port in use went quiet: probe the range again and carry on from the best other port (same session). */
    private fun switchPort() {
        UdpPorts.markBad(serverName, port)
        val hits = UdpPorts.probe(server, ranges, maskKey, prefix)
        val next = hits.firstOrNull { it.port != port } ?: hits.firstOrNull() ?: return
        useSock(next.port)
        keepalive()
    }

    /** The phone switched network: a fresh socket on the same port (the server follows the new address). */
    fun networkChanged() {
        if (closed) return
        try { useSock(port) } catch (e: Exception) { }
        keepalive()
    }

    private fun fatal(msg: String) {
        if (closed) return
        val f = onFatal
        close()
        f?.invoke(msg)
    }

    fun close() {
        closed = true
        try { sock.close() } catch (e: Exception) { }
    }

    private fun startThreads() {
        Thread({ rxLoop() }, "udp-l3-rx").apply { isDaemon = true; start() }
        Thread({ timerLoop() }, "udp-l3-timer").apply { isDaemon = true; start() }
    }

    companion object {
        private fun ipOf(p: Profile): InetAddress {
            val ips = Transport.lookup(p.address.trim())
            return ips.firstOrNull { it is Inet4Address } ?: ips.firstOrNull() ?: throw IOException("UDP: cannot resolve ${p.address}")
        }

        private fun ranges(p: Profile) = UdpPorts.parse(if (p.ports.isEmpty()) p.port.toString() else p.ports)

        private fun keyOf(p: Profile): ByteArray =
            NoiseInitiator.unhex(p.pubkey) ?: throw IOException("UDP transport needs the server public key (pubkey= in the link)")

        /** Probes the range, logs in on the fastest port that answers, and starts the session. */
        @JvmStatic
        @Throws(IOException::class)
        fun connect(p: Profile): UdpL3Link {
            val pub = keyOf(p)
            val mask = UdpMask.key(pub)
            val r = ranges(p)
            val ip = ipOf(p)
            val prefix = UdpMask.obfs(p.obfs)
            val link = UdpL3Link(ip, r, mask, pub, p.secret, if (p.mtu > 0) p.mtu else L3_DEFAULT_MTU, prefix)
            val hits = UdpPorts.probe(ip, r, mask, prefix)
            if (hits.isEmpty()) throw IOException("UDP: no port of ${UdpPorts.text(r)} answers (UDP blocked, or the inbound is off)")
            link.useSock(hits[0].port)
            link.startThreads()
            for (h in hits.take(3)) {
                if (link.port != h.port) link.useSock(h.port)
                link.startHello(0)
                val done = synchronized(link.helloLock) { link.helloDone }
                done?.await(4, TimeUnit.SECONDS)
                when (link.helloStatus) {
                    0 -> { link.lastRxNs = System.nanoTime(); link.lastGoodNs = link.lastRxNs; return link }
                    1 -> { link.close(); throw IOException("UDP: login refused (wrong secret?)") }
                    2 -> { link.close(); throw IOException("UDP: this account is disabled, expired or over its limit") }
                    3 -> { link.close(); throw IOException("UDP: the server has no free tunnel address") }
                    4 -> { link.close(); throw IOException("UDP: the phone's clock is wrong (set automatic time)") }
                    else -> UdpPorts.markBad(link.serverName, h.port)   // no answer on this port: next one
                }
            }
            link.close()
            throw IOException("UDP: the server does not answer the login (wrong public key?)")
        }

        /** Server list latency: the fastest port's ping round trip (no login needed). */
        @JvmStatic
        @Throws(IOException::class)
        fun ping(p: Profile): Long {
            val hits = UdpPorts.probe(ipOf(p), ranges(p), UdpMask.key(keyOf(p)), UdpMask.obfs(p.obfs))
            if (hits.isEmpty()) throw IOException("UDP: no port answers")
            return maxOf(1L, hits[0].rttMs)
        }
    }
}

/** The VPN service's engine for UDP servers: VPN interface packets <-> [UdpL3Link]. */
class UdpL3Plane(private val link: UdpL3Link, fd: java.io.FileDescriptor) : DataPlane {
    private val input = java.io.FileInputStream(fd)
    private val output = java.io.FileOutputStream(fd)

    init {
        link.onPacket = { b, off, len ->
            try { synchronized(output) { output.write(b, off, len) } } catch (e: IOException) { }
        }
    }

    /** Reads the VPN interface until [alive] is false or it closes. Runs on the caller's thread. */
    fun run(alive: () -> Boolean) {
        val buf = ByteArray(65536)
        try {
            while (alive() && !link.closed) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) link.send(buf, 0, n)
            }
        } catch (e: IOException) { }
    }

    override fun bytesUp(): Long = link.bytesUp()
    override fun bytesDown(): Long = link.bytesDown()
    override fun networkChanged(hard: Boolean) { link.networkChanged() }
    override fun stop() { link.close() }
}
