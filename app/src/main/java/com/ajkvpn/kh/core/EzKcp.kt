package com.ajkvpn.kh.core

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.ArrayDeque

/*
 * EZ Tunnel over KCP / FEC-UDP (client). The same datagram layout as rpanel's ez_fec.rs / ez_link.rs:
 *
 *   0x10 DATA    kind | conv u32 BE | group u32 BE | idx u8 | one KCP packet
 *   0x11 PARITY  kind | conv u32 BE | group u32 BE | count u8 | XOR over the group of (len u16 BE | packet | zero padding)
 *   0x12 HELLO   kind | conv u32 BE | 8 random bytes
 *
 * A group is up to 10 data datagrams plus one parity datagram: any ONE lost datagram of a group is rebuilt (10 + 1 FEC), and
 * KCP's own retransmission covers the rest. A group that is not full after 5 ms is closed with a parity of what it has.
 * The reliable byte stream on top is an ordinary [Stream], so [EzSession] runs on it exactly as on a WebSocket.
 */

internal class EzFecEnc(private val conv: Int) {
    private var group = 0
    private var n = 0
    private var parity = ByteArray(0)
    /** When the open group got its first packet (ms), for the 5 ms flush. */
    var openedAt = 0L
        private set

    private fun head(kind: Int, idx: Int, extra: Int): ByteArray {
        val d = ByteArray(10 + extra)
        d[0] = kind.toByte()
        d[1] = (conv ushr 24).toByte(); d[2] = (conv ushr 16).toByte(); d[3] = (conv ushr 8).toByte(); d[4] = conv.toByte()
        d[5] = (group ushr 24).toByte(); d[6] = (group ushr 16).toByte(); d[7] = (group ushr 8).toByte(); d[8] = group.toByte()
        d[9] = idx.toByte()
        return d
    }

    /** Wraps one KCP packet; [out] gets the data datagram, then the parity datagram when the group is complete. */
    fun push(seg: ByteArray, now: Long, out: MutableList<ByteArray>) {
        val d = head(KIND_DATA, n, seg.size)
        System.arraycopy(seg, 0, d, 10, seg.size)
        out.add(d)
        if (n == 0) openedAt = now
        if (parity.size < 2 + seg.size) parity = parity.copyOf(2 + seg.size)
        parity[0] = (parity[0].toInt() xor (seg.size ushr 8)).toByte()
        parity[1] = (parity[1].toInt() xor seg.size).toByte()
        for (i in seg.indices) parity[2 + i] = (parity[2 + i].toInt() xor seg[i].toInt()).toByte()
        n++
        if (n >= N) flush(out)
    }

    /** Closes the open group (when it has packets) with its parity datagram. */
    fun flush(out: MutableList<ByteArray>) {
        if (n == 0) return
        val p = head(KIND_PARITY, n, parity.size)
        System.arraycopy(parity, 0, p, 10, parity.size)
        out.add(p)
        group++
        n = 0
        parity = ByteArray(0)
    }

    fun pending() = n > 0

    companion object {
        const val N = 10
        const val KIND_DATA = 0x10
        const val KIND_PARITY = 0x11
        const val KIND_HELLO = 0x12
        const val FLUSH_MS = 5L
        /** Largest KCP packet: with the 10 byte envelope (and the parity's 2 byte length) a datagram stays below 1200 bytes. */
        const val KCP_MTU = 1180

        @JvmStatic fun conv(d: ByteArray, len: Int): Int? =
            if (len >= 5 && (d[0].toInt() == KIND_DATA || d[0].toInt() == KIND_PARITY || d[0].toInt() == KIND_HELLO))
                ((d[1].toInt() and 0xff) shl 24) or ((d[2].toInt() and 0xff) shl 16) or ((d[3].toInt() and 0xff) shl 8) or (d[4].toInt() and 0xff)
            else null

        @JvmStatic fun hello(conv: Int, nonce: ByteArray): ByteArray {
            val d = ByteArray(13)
            d[0] = KIND_HELLO.toByte()
            d[1] = (conv ushr 24).toByte(); d[2] = (conv ushr 16).toByte(); d[3] = (conv ushr 8).toByte(); d[4] = conv.toByte()
            System.arraycopy(nonce, 0, d, 5, 8)
            return d
        }
    }
}

internal class EzFecDec {
    private class Grp(val id: Int) {
        val segs = arrayOfNulls<ByteArray>(EzFecEnc.N)
        var count = 0
        var parity: ByteArray? = null
        var done = false
    }

    private val groups = ArrayDeque<Grp>()

    private fun grp(id: Int): Grp {
        for (g in groups) if (g.id == id) return g
        if (groups.size >= 64) groups.pollFirst()
        val g = Grp(id)
        groups.addLast(g)
        return g
    }

    /** One datagram -> the KCP packets to feed into KCP (the packet itself and / or a rebuilt one). */
    fun input(d: ByteArray, len: Int, out: MutableList<ByteArray>) {
        if (len < 10) return
        val id = ((d[5].toInt() and 0xff) shl 24) or ((d[6].toInt() and 0xff) shl 16) or ((d[7].toInt() and 0xff) shl 8) or (d[8].toInt() and 0xff)
        val k = d[9].toInt() and 0xff
        when (d[0].toInt()) {
            EzFecEnc.KIND_DATA -> {
                if (k >= EzFecEnc.N) return
                val seg = d.copyOfRange(10, len)
                val g = grp(id)
                if (g.segs[k] == null) g.segs[k] = seg
                out.add(seg)
                recover(g, out)
            }
            EzFecEnc.KIND_PARITY -> {
                if (k == 0 || k > EzFecEnc.N) return
                val g = grp(id)
                if (g.parity == null) { g.parity = d.copyOfRange(10, len); g.count = k }
                recover(g, out)
            }
        }
    }

    private fun recover(g: Grp, out: MutableList<ByteArray>) {
        val par = g.parity ?: return
        if (g.done) return
        var have = 0
        var miss = -1
        for (i in 0 until g.count) if (g.segs[i] != null) have++ else miss = i
        if (have == g.count) { g.done = true; return }
        if (have + 1 != g.count || miss < 0) return
        val x = par.copyOf()
        if (x.size < 2) return
        for (i in 0 until g.count) {
            val s = g.segs[i] ?: continue
            x[0] = (x[0].toInt() xor (s.size ushr 8)).toByte()
            x[1] = (x[1].toInt() xor s.size).toByte()
            for (j in s.indices) if (2 + j < x.size) x[2 + j] = (x[2 + j].toInt() xor s[j].toInt()).toByte()
        }
        val l = ((x[0].toInt() and 0xff) shl 8) or (x[1].toInt() and 0xff)
        if (2 + l > x.size) return
        val seg = x.copyOfRange(2, 2 + l)
        g.segs[miss] = seg
        g.done = true
        out.add(seg)
    }
}

/** A KCP / FEC-UDP connection to an rpanel EZ inbound, as a blocking [Stream]. */
internal class EzKcpStream private constructor(private val sock: DatagramSocket, private val conv: Int) : Stream {
    private val conn = VayKcpConn(conv, EzFecEnc.KCP_MTU, 1024, 2048)
    private val enc = EzFecEnc(conv)
    @Volatile private var closed = false
    @Volatile private var lastRx = System.nanoTime()
    /** An ICMP "port unreachable" came back: nothing listens on the server's UDP port (or a firewall rejects it). */
    @Volatile var unreachable = false
        private set

    private fun start() {
        Thread({ rxLoop() }, "ez-kcp-rx").also { it.isDaemon = true }.start()
        Thread({ txLoop() }, "ez-kcp-tx").also { it.isDaemon = true }.start()
    }

    private fun rxLoop() {
        val buf = ByteArray(2048)
        val dec = EzFecDec()
        val segs = ArrayList<ByteArray>()
        val pk = DatagramPacket(buf, buf.size)
        try {
            while (!closed) {
                pk.length = buf.size
                try { sock.receive(pk) } catch (e: java.net.PortUnreachableException) { unreachable = true; continue }
                if (EzFecEnc.conv(buf, pk.length) != conv) continue
                lastRx = System.nanoTime()
                if (buf[0].toInt() == EzFecEnc.KIND_HELLO) continue
                segs.clear()
                dec.input(buf, pk.length, segs)
                for (s in segs) conn.input(s)
            }
        } catch (e: IOException) {
            // closed
        }
        close()
    }

    private fun txLoop() {
        val out = ArrayList<ByteArray>()
        try {
            while (!closed && !conn.closed) {
                val seg = conn.awaitOut(EzFecEnc.FLUSH_MS) { false }
                val now = System.currentTimeMillis()
                out.clear()
                if (seg != null) enc.push(seg, now, out)
                if (enc.pending() && now - enc.openedAt >= EzFecEnc.FLUSH_MS) enc.flush(out)
                for (d in out) sock.send(DatagramPacket(d, d.size))
                if ((System.nanoTime() - lastRx) / 1_000_000L > DEAD_MS) break          // nothing at all from the server
            }
        } catch (e: IOException) {
            // closed
        }
        close()
    }

    @Throws(IOException::class)
    override fun readFully(b: ByteArray, off: Int, len: Int) {
        try { conn.readFully(b, off, len) } catch (e: java.net.SocketTimeoutException) { throw IOException("EZ KCP read timeout") }
    }

    @Throws(IOException::class)
    override fun write(b: ByteArray, off: Int, len: Int) {
        if (closed) throw IOException("EZ KCP stream closed")
        conn.write(b, off, len)
    }

    override fun close() {
        if (closed) return
        closed = true
        conn.close()
        try { sock.close() } catch (ignored: Exception) { }
    }

    companion object {
        private const val DEAD_MS = 30_000L

        /** Opens the UDP socket and says HELLO; the first real bytes are the EZ handshake. */
        @JvmStatic
        @Throws(IOException::class)
        fun open(host: String, port: Int): EzKcpStream {
            val addr = InetAddress.getByName(host)
            val sock = DatagramSocket()
            try {
                sock.connect(InetSocketAddress(addr, port))
                val rnd = SecureRandom()
                val conv = rnd.nextInt() or 1
                val nonce = ByteArray(8)
                rnd.nextBytes(nonce)
                sock.send(DatagramPacket(EzFecEnc.hello(conv, nonce), 13))
                val s = EzKcpStream(sock, conv)
                s.start()
                return s
            } catch (e: IOException) {
                sock.close()
                throw e
            }
        }
    }
}
