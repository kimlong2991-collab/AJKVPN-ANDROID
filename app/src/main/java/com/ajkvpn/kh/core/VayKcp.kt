package com.ajkvpn.kh.core

import java.util.ArrayList
import java.util.ArrayDeque

/**
 * KCP (ARQ) as VayDNS uses it: stream mode, nodelay=0, 10 ms interval, congestion window off, early retransmit.
 * Pure state machine (no threads, no I/O); wire compatible with xtaci/kcp-go. NOT thread-safe: callers synchronize.
 */
internal class VayKcp(val conv: Int, mtu0: Int) {
    private class Seg {
        var cmd = 0; var frg = 0; var wnd = 0; var ts = 0; var sn = 0; var una = 0
        var resendts = 0; var rto = 0; var fastack = 0; var xmit = 0
        var data: ByteArray = EMPTY
    }

    private var mtu = maxOf(mtu0, OVERHEAD + 1)
    private var mss = mtu - OVERHEAD
    var state = 0
    private var sndUna = 0; private var sndNxt = 0; private var rcvNxt = 0
    private var rxRttval = 0; private var rxSrtt = 0; private var rxRto = RTO_DEF; private val rxMinrto = RTO_MIN
    private var sndWnd = 32; private var rcvWnd = WND_RCV; private var rmtWnd = WND_RCV
    private var probe = 0
    private var current = 0; private val interval = INTERVAL; private var tsFlush = INTERVAL
    private var tsProbe = 0; private var probeWait = 0
    private var updated = false
    private val sndQueue = ArrayDeque<Seg>()
    private val rcvQueue = ArrayDeque<Seg>()
    private val sndBuf = ArrayList<Seg>()
    private val rcvBuf = ArrayList<Seg>()
    private val acklist = ArrayList<IntArray>()          // [sn, ts]
    private var buffer = ByteArray(mtu)
    private var bufLen = 0
    private val out = ArrayList<ByteArray>()

    fun setWindow(snd: Int, rcv: Int) {
        if (snd > 0) sndWnd = snd
        if (rcv > 0) rcvWnd = maxOf(rcv, WND_RCV)
    }

    fun waitSnd(): Int = sndBuf.size + sndQueue.size
    fun sndWindow(): Int = sndWnd
    fun hasReadable(): Boolean = !rcvQueue.isEmpty()
    fun busy(): Boolean = sndBuf.isNotEmpty() || !sndQueue.isEmpty() || acklist.isNotEmpty() || probe != 0 || rmtWnd == 0

    /** Stream-mode send: fills the last queued segment first, then cuts MSS-sized pieces. */
    fun send(data: ByteArray, off0: Int = 0, len0: Int = data.size) {
        var off = off0
        var len = len0
        if (len <= 0) return
        val last = sndQueue.peekLast()
        if (last != null && last.data.size < mss) {
            val n = minOf(mss - last.data.size, len)
            last.data = last.data + data.copyOfRange(off, off + n)
            off += n; len -= n
        }
        while (len > 0) {
            val n = minOf(mss, len)
            val s = Seg()
            s.data = data.copyOfRange(off, off + n)
            sndQueue.addLast(s)
            off += n; len -= n
        }
    }

    /** Appends all in-order bytes to [dst]. */
    fun recvAll(dst: java.io.ByteArrayOutputStream): Int {
        val fastRecover = rcvQueue.size >= rcvWnd
        var n = 0
        while (true) {
            val s = rcvQueue.pollFirst() ?: break
            n += s.data.size
            dst.write(s.data, 0, s.data.size)
        }
        moveReady()
        if (rcvQueue.size < rcvWnd && fastRecover) probe = probe or ASK_TELL
        return n
    }

    private fun moveReady() {
        while (rcvBuf.isNotEmpty()) {
            val f = rcvBuf[0]
            if (f.sn == rcvNxt && rcvQueue.size < rcvWnd) {
                rcvBuf.removeAt(0)
                rcvQueue.addLast(f)
                rcvNxt++
            } else break
        }
    }

    private fun updateAck(rtt: Int) {
        if (rxSrtt == 0) {
            rxSrtt = rtt
            rxRttval = rtt / 2
        } else {
            val delta = Math.abs(rtt - rxSrtt)
            rxRttval = (3 * rxRttval + delta) / 4
            rxSrtt = maxOf((7 * rxSrtt + rtt) / 8, 1)
        }
        val rto = rxSrtt + maxOf(interval, 4 * rxRttval)
        rxRto = minOf(maxOf(rto, rxMinrto), RTO_MAX)
    }

    private fun shrinkBuf() { sndUna = if (sndBuf.isEmpty()) sndNxt else sndBuf[0].sn }

    private fun parseAck(sn: Int) {
        if (sn - sndUna < 0 || sn - sndNxt >= 0) return
        for (i in sndBuf.indices) if (sndBuf[i].sn == sn) { sndBuf.removeAt(i); break }
    }

    private fun parseUna(una: Int) {
        var k = 0
        while (k < sndBuf.size && una - sndBuf[k].sn > 0) k++
        if (k > 0) sndBuf.subList(0, k).clear()          // one shift instead of one per segment (windows are 1024+ packets now)
    }

    private fun parseFastack(sn: Int, ts: Int) {
        if (sn - sndUna < 0 || sn - sndNxt >= 0) return
        for (s in sndBuf) {
            if (sn - s.sn < 0) break
            if (sn != s.sn && s.ts - ts <= 0) s.fastack++
        }
    }

    private fun parseData(seg: Seg) {
        val sn = seg.sn
        if (sn - (rcvNxt + rcvWnd) >= 0 || sn - rcvNxt < 0) return
        var insertAt = 0
        var repeat = false
        var i = rcvBuf.size - 1
        while (i >= 0) {
            val s = rcvBuf[i].sn
            if (s == sn) { repeat = true; break }
            if (sn - s > 0) { insertAt = i + 1; break }
            i--
        }
        if (!repeat) rcvBuf.add(insertAt, seg)
        moveReady()
    }

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)

    /** One received datagram; false when it is not for this conversation or malformed. */
    fun input(data: ByteArray): Boolean {
        if (data.size < OVERHEAD) return false
        var p = 0
        var flag = false
        var maxack = 0
        var latestTs = 0
        while (data.size - p >= OVERHEAD) {
            val cv = le32(data, p)
            if (cv != conv) return false
            val cmd = data[p + 4].toInt() and 0xff
            val frg = data[p + 5].toInt() and 0xff
            val wnd = (data[p + 6].toInt() and 0xff) or ((data[p + 7].toInt() and 0xff) shl 8)
            val ts = le32(data, p + 8)
            val sn = le32(data, p + 12)
            val una = le32(data, p + 16)
            val len = le32(data, p + 20)
            p += OVERHEAD
            if (len < 0 || data.size - p < len) return false
            if (cmd != CMD_PUSH && cmd != CMD_ACK && cmd != CMD_WASK && cmd != CMD_WINS) return false
            rmtWnd = wnd
            parseUna(una)
            shrinkBuf()
            when (cmd) {
                CMD_ACK -> {
                    if (current - ts >= 0) updateAck(current - ts)
                    parseAck(sn)
                    shrinkBuf()
                    if (!flag) { flag = true; maxack = sn; latestTs = ts }
                    else if (sn - maxack > 0) { maxack = sn; latestTs = ts }
                }
                CMD_PUSH -> {
                    if (sn - (rcvNxt + rcvWnd) < 0) {
                        acklist.add(intArrayOf(sn, ts))
                        if (sn - rcvNxt >= 0) {
                            val s = Seg()
                            s.cmd = cmd; s.frg = frg; s.wnd = wnd; s.ts = ts; s.sn = sn; s.una = una
                            s.data = data.copyOfRange(p, p + len)
                            parseData(s)
                        }
                    }
                }
                CMD_WASK -> probe = probe or ASK_TELL
                else -> {}
            }
            p += len
        }
        if (flag) parseFastack(maxack, latestTs)
        return true
    }

    private fun wndUnused(): Int = minOf(maxOf(rcvWnd - rcvQueue.size, 0), 0xffff)

    private fun encode(cmd: Int, frg: Int, wnd: Int, ts: Int, sn: Int, una: Int, data: ByteArray): ByteArray {
        val b = ByteArray(OVERHEAD + data.size)
        fun w32(o: Int, v: Int) { b[o] = v.toByte(); b[o + 1] = (v ushr 8).toByte(); b[o + 2] = (v ushr 16).toByte(); b[o + 3] = (v ushr 24).toByte() }
        w32(0, conv)
        b[4] = cmd.toByte(); b[5] = frg.toByte()
        b[6] = wnd.toByte(); b[7] = (wnd ushr 8).toByte()
        w32(8, ts); w32(12, sn); w32(16, una); w32(20, data.size)
        System.arraycopy(data, 0, b, OVERHEAD, data.size)
        return b
    }

    private fun pushBytes(b: ByteArray) {
        if (bufLen + b.size > mtu) flushBuffer()
        if (b.size > buffer.size) buffer = ByteArray(maxOf(b.size, mtu))
        System.arraycopy(b, 0, buffer, bufLen, b.size)
        bufLen += b.size
    }

    private fun flushBuffer() {
        if (bufLen > 0) { out.add(buffer.copyOf(bufLen)); bufLen = 0 }
    }

    private fun flush() {
        if (!updated) return
        val cur = current
        val wnd = wndUnused()
        for (a in acklist) pushBytes(encode(CMD_ACK, 0, wnd, a[1], a[0], rcvNxt, EMPTY))
        acklist.clear()

        if (rmtWnd == 0) {
            if (probeWait == 0) {
                probeWait = PROBE_INIT
                tsProbe = cur + probeWait
            } else if (cur - tsProbe >= 0) {
                if (probeWait < PROBE_INIT) probeWait = PROBE_INIT
                probeWait += probeWait / 2
                if (probeWait > PROBE_LIMIT) probeWait = PROBE_LIMIT
                tsProbe = cur + probeWait
                probe = probe or ASK_SEND
            }
        } else { tsProbe = 0; probeWait = 0 }
        if (probe and ASK_SEND != 0) pushBytes(encode(CMD_WASK, 0, wnd, 0, 0, rcvNxt, EMPTY))
        if (probe and ASK_TELL != 0) pushBytes(encode(CMD_WINS, 0, wnd, 0, 0, rcvNxt, EMPTY))
        probe = 0

        val cwnd = minOf(sndWnd, rmtWnd)
        var newSegs = 0
        while (sndNxt - (sndUna + cwnd) < 0) {
            val s = sndQueue.pollFirst() ?: break
            s.cmd = CMD_PUSH; s.wnd = wnd; s.ts = cur; s.sn = sndNxt; sndNxt++
            s.una = rcvNxt; s.resendts = cur; s.rto = rxRto; s.fastack = 0; s.xmit = 0
            sndBuf.add(s)
            newSegs++
        }

        val rtomin = rxRto ushr 3
        for (s in sndBuf) {
            var need = false
            if (s.xmit == 0) {
                need = true; s.xmit++; s.rto = rxRto; s.resendts = cur + s.rto + rtomin
            } else if (cur - s.resendts >= 0) {
                need = true; s.xmit++; s.rto += rxRto; s.resendts = cur + s.rto
            } else if (s.fastack > 0 && newSegs == 0) {
                need = true; s.xmit++; s.fastack = 0; s.rto = rxRto; s.resendts = cur + s.rto
            }
            if (need) {
                s.ts = cur; s.wnd = wnd; s.una = rcvNxt
                pushBytes(encode(s.cmd, s.frg, s.wnd, s.ts, s.sn, s.una, s.data))
                if (s.xmit >= DEAD_LINK) state = -1
            }
        }
        flushBuffer()
    }

    /** Advances the clock (ms, wrapping) and flushes when the interval elapsed. */
    fun update(now: Int) {
        current = now
        if (!updated) { updated = true; tsFlush = now }
        var slap = now - tsFlush
        if (slap >= 10000 || slap < -10000) { tsFlush = now; slap = 0 }
        if (slap >= 0) {
            tsFlush += interval
            if (now - tsFlush >= 0) tsFlush = now + interval
            flush()
        }
    }

    fun flushNow(now: Int) {
        current = now
        if (!updated) { updated = true; tsFlush = now + interval }
        flush()
    }

    fun takeOutput(): List<ByteArray> {
        if (out.isEmpty()) return emptyList()
        val r = ArrayList(out)
        out.clear()
        return r
    }

    companion object {
        const val OVERHEAD = 24
        private const val CMD_PUSH = 81
        private const val CMD_ACK = 82
        private const val CMD_WASK = 83
        private const val CMD_WINS = 84
        private const val ASK_SEND = 1
        private const val ASK_TELL = 2
        private const val WND_RCV = 128
        private const val RTO_MIN = 100
        private const val RTO_DEF = 200
        private const val RTO_MAX = 60000
        private const val PROBE_INIT = 7000
        private const val PROBE_LIMIT = 120000
        private const val DEAD_LINK = 20
        const val INTERVAL = 10
        private val EMPTY = ByteArray(0)
    }
}
