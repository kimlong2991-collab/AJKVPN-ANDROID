package com.ajkvpn.kh.core

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A DNS question and one small HTTP download as plain IPv4 packets, for a tunnel this app's own sockets do not use (WARP):
 * shows that websites really load. Receives only; the packets meant for it are picked out with [take].
 */
internal class WebCheck(private val local: Int, private val dns: Int, private val out: (ByteArray, Int) -> Unit) {
    private val rnd = java.util.Random()
    private val answers = LinkedBlockingQueue<ByteArray>()
    private val segments = LinkedBlockingQueue<ByteArray>(512)
    private val dnsPort = 10_000 + rnd.nextInt(10_000)          // below the ports Android gives to apps (32768+)
    @Volatile private var port = 0
    @Volatile private var peer = 0

    /** True when the packet was an answer to this check: not for the apps. */
    fun take(b: ByteArray, n: Int): Boolean {
        if (n < 28 || (b[0].toInt() and 0xf0) != 0x40) return false
        val h = (b[0].toInt() and 15) * 4
        if (n < h + 8) return false
        val to = Pkt.u16(b, h + 2)
        when (Pkt.u8(b, 9)) {
            Pkt.UDP -> if (to == dnsPort && Pkt.i32(b, 12) == dns) { answers.offer(b.copyOfRange(h + 8, n)); return true }
            Pkt.TCP -> if (to == port && Pkt.i32(b, 12) == peer && n >= h + 20) { segments.offer(b.copyOfRange(h, n)); return true }
        }
        return false
    }

    /** The IPv4 address of [host], asked again every 700 ms; null = no answer in time, 0 = an answer without an address. */
    fun resolve(host: String, timeoutMs: Long): Int? {
        val id = rnd.nextInt(65536)
        val q = java.io.ByteArrayOutputStream()
        q.write(byteArrayOf((id shr 8).toByte(), id.toByte(), 1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        for (l in host.split('.')) { q.write(l.length); q.write(l.toByteArray()) }
        q.write(byteArrayOf(0, 0, 1, 0, 1))
        val b = ByteArray(28 + q.size())
        Pkt.ipHeader(b, b.size, 1, Pkt.UDP, local, dns)
        Pkt.p16(b, 20, dnsPort)
        Pkt.p16(b, 22, 53)
        Pkt.p16(b, 24, 8 + q.size())
        System.arraycopy(q.toByteArray(), 0, b, 28, q.size())
        Pkt.p16(b, 26, Pkt.transportChecksum(b, Pkt.UDP, local, dns, 8 + q.size()))
        val end = now() + timeoutMs
        while (now() < end) {
            out(b, b.size)
            val a = answers.poll(700, TimeUnit.MILLISECONDS) ?: continue
            if (a.size >= 12 && Pkt.u16(a, 0) == id) return address(a, q.size())
        }
        return null
    }

    private fun address(a: ByteArray, from: Int): Int {
        var p = from
        try {
            repeat(Pkt.u16(a, 6)) {
                while (Pkt.u8(a, p) in 1..63) p += Pkt.u8(a, p) + 1
                p += if (Pkt.u8(a, p) == 0) 1 else 2
                val len = Pkt.u16(a, p + 8)
                if (Pkt.u16(a, p) == 1 && len == 4) return Pkt.i32(a, p + 10)
                p += 10 + len
            }
        } catch (e: IndexOutOfBoundsException) {
            // cut off
        }
        return 0
    }

    /** GET http://[host][path] from [ip]; returns the bytes received. Ends at [limit], at the end of the answer or on [stop]. */
    fun download(ip: Int, host: String, path: String, limit: Int, timeoutMs: Long, stop: () -> Boolean): Int {
        segments.clear()
        peer = ip
        port = 20_000 + rnd.nextInt(10_000)
        val get = "GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nAccept: */*\r\nConnection: close\r\n\r\n".toByteArray()
        val first = rnd.nextInt()
        var next = first + 1                 // ours
        var want = 0                         // theirs
        var open = false
        var asked = false                    // the request was acknowledged
        var got = 0
        val early = HashMap<Int, Int>()      // segments after a gap: sequence number -> length
        val end = now() + timeoutMs
        var retry = 0L
        try {
            while (now() < end && !stop()) {
                if (!asked && now() >= retry) {
                    if (open) segment(first + 1, want, Pkt.ACK or Pkt.PSH, get) else segment(first, 0, Pkt.SYN, NONE)
                    retry = now() + 1000
                }
                val s = segments.poll(100, TimeUnit.MILLISECONDS) ?: continue
                val flags = Pkt.u8(s, 13)
                if (flags and Pkt.RST != 0) return got
                val ack = Pkt.i32(s, 8)
                if (!open) {
                    if (flags and (Pkt.SYN or Pkt.ACK) != (Pkt.SYN or Pkt.ACK) || ack != first + 1) continue
                    want = Pkt.i32(s, 4) + 1
                    open = true
                    retry = 0L
                    continue
                }
                if (!asked && ack == first + 1 + get.size) { asked = true; next = ack }
                val seq = Pkt.i32(s, 4)
                val len = s.size - (Pkt.u8(s, 12) shr 4) * 4
                val last = flags and Pkt.FIN != 0
                if (len <= 0 && !last) {
                    if (flags and Pkt.SYN != 0) segment(next, want, Pkt.ACK, NONE)
                    continue
                }
                if (seq == want) {
                    want += len
                    got += len
                    while (true) { val l = early.remove(want) ?: break; want += l; got += l }
                } else if (seq - want > 0 && len > 0) early[seq] = len
                if (last && seq + len == want) { want++; segment(next, want, Pkt.ACK, NONE); return got }
                if (got >= limit) return got
                segment(next, want, Pkt.ACK, NONE)
            }
            return got
        } finally {
            segment(next, want, Pkt.RST or Pkt.ACK, NONE)
            port = 0
        }
    }

    private fun segment(seq: Int, ack: Int, flags: Int, data: ByteArray) {
        val h = if (flags and Pkt.SYN != 0) 24 else 20
        val b = ByteArray(20 + h + data.size)
        Pkt.ipHeader(b, b.size, 0, Pkt.TCP, local, peer)
        Pkt.p16(b, 20, port)
        Pkt.p16(b, 22, 80)
        Pkt.p32(b, 24, seq)
        Pkt.p32(b, 28, ack)
        b[32] = (h shl 2).toByte()
        b[33] = flags.toByte()
        Pkt.p16(b, 34, 65535)
        if (h == 24) { b[40] = 2; b[41] = 4; Pkt.p16(b, 42, 1240) }       // MSS for MTU 1280
        System.arraycopy(data, 0, b, 20 + h, data.size)
        Pkt.p16(b, 36, Pkt.transportChecksum(b, Pkt.TCP, local, peer, h + data.size))
        out(b, b.size)
    }

    private fun now() = System.nanoTime() / 1_000_000

    private companion object { val NONE = ByteArray(0) }
}
