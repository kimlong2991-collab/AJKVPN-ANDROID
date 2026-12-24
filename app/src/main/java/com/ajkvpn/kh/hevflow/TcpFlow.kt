package com.ajkvpn.kh.hevflow

import com.ajkvpn.kh.core.Pkt
import com.ajkvpn.kh.core.Tunnel
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.math.min

/**
 * One TCP connection between an app (through the TUN) and a remote host (through an AJK / VayDNS / V2ray tunnel).
 *
 * Pure Kotlin, no JNI and no native code. The design follows hev-socks5-tunnel's session
 * (`hev-socks5-session-tcp.c`), re-done on the JVM:
 *
 *  - The handshake is answered locally at once (SYN-ACK), the upstream connect happens behind it (lwIP accept).
 *  - App -> upstream is the "splice forward" half: bytes are queued, written upstream in merged batches, and the
 *    receive window is only re-opened after the bytes were really written upstream (`tcp_recved` after `writev`),
 *    so a slow tunnel back-pressures the app instead of buffering without limit.
 *  - Upstream -> app is the "splice backward" half: bytes go into a circular [RingBuf] (hev ring buffer), segments
 *    are built straight from it and the bytes stay there until the app ACKs them (`tcp_sent` frees the ring).
 *  - Nagle is off (data is sent the moment it arrives), ACK is sent at once for PSH segments (`TF_ACK_NOW`) and
 *    delayed for every second plain segment otherwise, like lwIP.
 *  - RFC 7323 window scaling, so the app can keep more than 64 KB in flight towards a slow tunnel.
 *  - Sessions are ordered by last activity; the stack evicts the least recently used one when the table is full
 *    (hev `max-session-count`), and an idle flow gives its buffer back after a second (hev idle release).
 *
 * All state is guarded by [lock]. Threads: the TUN reader calls [onSyn] / [onSegment]; the pool runs one reader
 * and one writer per flow; the stack timer calls [tick].
 */
class TcpFlow(
    private val host: FlowHost,
    private val key: Any,                                // opaque session key owned by the stack
    private val cIp: Int,                                // client (app) side
    private val cPort: Int,
    private val sIp: Int,                                // server (remote) side
    private val sPort: Int
) {
    private companion object {
        val RND = SecureRandom()
        const val OUR_MSS = 1380                         // TUN MTU is 1420
        const val SND_INIT = 16 * 1024                   // ring buffer starts small and grows on demand
        // Download buffer = bytes in flight to the app: 128 KB capped one download at 128 KB per round trip through
        // the TUN. A busy download may now hold 1 MB while all flows together stay under RingBuf.BUDGET (16 MB).
        const val SND_BUF_MIN = 128 * 1024               // every flow may always buffer this much
        const val SND_BUF = 1024 * 1024                  // max buffered downstream bytes per flow (shared budget)
        const val RCV_WND = 512 * 1024                   // receive window when the app offers window scaling (uploads)
        const val RCV_SHIFT = 4                          // 512 KB / 2^4 fits the 16 bit field
        const val NO_SCALE_WND = 65535
        const val UP_BATCH = 16300                       // + AEAD and WS overhead still fits one 16 KB TLS record
        const val IDLE_MS = 15 * 60 * 1000L              // established flow with no packet at all
        const val HANDSHAKE_MS = 20000L                  // app never completed the handshake
        const val CONNECT_MS = 20000L                    // upstream never connected (hev connect-timeout)
        const val DELACK_MS = 100L                       // delayed ACK flushed by the next stack tick
        const val BUFFER_RELEASE_MS = 1000L              // hev SESSION_IDLE_RELEASE_TIME
        const val INIT_RTO = 1000
        const val MAX_RTO = 8000
        const val MAX_RETRIES = 8
        val EOF = ByteArray(0)
        val POISON = ByteArray(0)
    }

    private val lock = ReentrantLock()
    private val space = lock.newCondition()              // ring buffer has room again / flow closed
    private val scratch = ByteArray(1600)

    private var synAckSent = false
    private var established = false
    private var closed = false
    private var finSent = false
    private var finAcked = false
    private var peerFin = false
    private var downEof = false

    private var iss = 0
    private var sndUna = 0
    private var rcvNxt = 0
    private var mss = OUR_MSS
    private var peerWnd = 0                              // already scaled, bytes
    private var peerShift = 0
    private var ourShift = 0
    private var rcvCap = NO_SCALE_WND                    // largest window we advertise
    private var wsOk = false

    private val down = RingBuf(SND_INIT, SND_BUF, SND_BUF_MIN)
    private var sentOff = 0                              // downstream bytes sent but not yet acked

    private var dupAcks = 0
    private var retries = 0
    private var rto = INIT_RTO
    private val created = System.currentTimeMillis()
    @Volatile private var lastActivity = created
    private var lastProgress = created

    private val upQ = LinkedBlockingQueue<ByteArray>()
    private var upPending = 0                            // bytes accepted from the app, not yet written upstream
    private var lastAdvWnd = NO_SCALE_WND
    private var ackPending = 0                           // data segments received but not yet acknowledged
    private var ackSince = 0L
    private var tunnel: Tunnel? = null

    /** Last time a packet went either way; the stack evicts the smallest value first when it is full. */
    fun idleSince(): Long = lastActivity

    // ------------------------------------------------------------------ handshake
    /** [peerWscale] is the app's window scale option, or -1 when it did not offer one. */
    fun onSyn(seq: Int, peerMss: Int, peerWscale: Int) {
        lock.withLock {
            rcvNxt = seq + 1
            iss = RND.nextInt()
            sndUna = iss + 1
            mss = min(OUR_MSS, if (peerMss > 0) peerMss else 536)
            if (peerWscale >= 0) {
                wsOk = true
                peerShift = min(peerWscale, 14)
                ourShift = RCV_SHIFT
                rcvCap = RCV_WND
            }
            sendSynAck()
        }
        val remote = Pkt.ip(sIp)
        host.execute(Runnable { connectAndRead(remote) })
    }

    private fun sendSynAck() {
        synAckSent = true
        send(Pkt.SYN or Pkt.ACK, iss, -1, 0, true)
    }

    // ------------------------------------------------------------------ upstream side (runs in pool threads)
    private fun connectAndRead(remote: String) {
        val t: Tunnel = try {
            host.openTcp(remote, sPort)
        } catch (e: Throwable) {
            fail()
            return
        }
        if (!attach(t)) {
            t.close()
            return
        }
        host.execute(Runnable { writerLoop(t) })
        try {
            while (true) {
                val d: ByteArray = t.read() ?: break
                host.addDown(d.size.toLong())
                if (!onDown(d)) return
            }
            onDownEof()
        } catch (e: Throwable) {
            fail()
        }
    }

    private fun attach(t: Tunnel): Boolean = lock.withLock {
        if (closed) false else { tunnel = t; true }
    }

    /**
     * Forward splice: sends the app's data upstream. Segments already waiting in the queue are merged into one
     * write (one AEAD frame, one WebSocket frame) instead of one per 1460 byte packet. Nothing is ever held back
     * to wait for more data.
     */
    private fun writerLoop(t: Tunnel) {
        val batch = ByteArray(UP_BATCH)
        var next: ByteArray? = null
        try {
            while (true) {
                val d: ByteArray = next ?: upQ.take()
                next = null
                if (d === POISON) return
                if (d === EOF) { t.shutdownOutput(); return }
                var buf = d
                var n = d.size
                val peek = upQ.peek()
                if (peek != null && peek !== EOF && peek !== POISON && n + peek.size <= UP_BATCH) {
                    buf = batch
                    System.arraycopy(d, 0, batch, 0, n)
                    while (true) {
                        val more = upQ.poll() ?: break
                        if (more === EOF || more === POISON || n + more.size > UP_BATCH) { next = more; break }
                        System.arraycopy(more, 0, batch, n, more.size)
                        n += more.size
                    }
                }
                t.write(buf, 0, n)                       // every Stream copies the bytes before returning
                host.addUp(n.toLong())
                onUpDrained(n)
            }
        } catch (e: Throwable) {
            fail()
        }
    }

    /** Downstream bytes from the tunnel. Blocks (back-pressure) while the ring is full. Returns false if closed. */
    private fun onDown(d: ByteArray): Boolean {
        return lock.withLock {
            var off = 0
            while (off < d.size) {
                while (!closed && down.free == 0) {
                    try {
                        space.await(20, TimeUnit.MILLISECONDS)   // the shared budget is freed by other flows too
                    } catch (e: InterruptedException) {
                        return@withLock false
                    }
                }
                if (closed) return@withLock false
                off += down.write(d, off, d.size - off)
                pump()
            }
            true
        }
    }

    private fun onDownEof() {
        lock.withLock {
            downEof = true
            pump()
        }
    }

    /** `tcp_recved`: the bytes are upstream now, so the window towards the app may grow. */
    private fun onUpDrained(n: Int) {
        lock.withLock {
            upPending -= n
            if (closed) return
            val w = advWnd()
            if (w - lastAdvWnd >= RCV_WND / 8 || (lastAdvWnd < 2 * mss && w >= 2 * mss)) sendAck()
        }
    }

    // ------------------------------------------------------------------ segments from the app
    fun onSegment(flags: Int, seq: Int, ack: Int, wnd: Int, p: ByteArray, off: Int, len: Int) {
        lock.withLock {
            if (closed) return
            val now = System.currentTimeMillis()
            lastActivity = now
            if ((flags and Pkt.RST) != 0) { close(); return }
            if ((flags and Pkt.SYN) != 0) { if (!established) sendSynAck(); return }
            if ((flags and Pkt.ACK) == 0) return
            if (!established) {
                if (ack != iss + 1) return
                established = true
                lastProgress = now
            }
            processAck(flags, ack, wnd, len, now)

            var ackNow = false
            if (len > 0) {
                if (!peerFin) {
                    val diff = seq - rcvNxt
                    if (diff == 0) {
                        if (accept(p, off, len)) {
                            // lwIP rule: ACK at once for PSH (TF_ACK_NOW) or every second segment, else delay
                            ackPending++
                            if ((flags and Pkt.PSH) != 0 || ackPending >= 2 || advWnd() < 4 * mss) ackNow = true   // tight window: never delay
                            else if (ackSince == 0L) ackSince = now
                        } else {
                            ackNow = true                // window full: tell the app where we are
                        }
                    } else {
                        // duplicate, partly old or out of order: acknowledge what we have (dup ACK)
                        if (diff < 0 && diff + len > 0) accept(p, off - diff, len + diff)
                        ackNow = true
                    }
                } else {
                    ackNow = true
                }
            }
            if ((flags and Pkt.FIN) != 0) {
                if (!peerFin && seq + len == rcvNxt) {
                    peerFin = true
                    rcvNxt++
                    upQ.offer(EOF)
                }
                ackNow = true
            }
            if (ackNow && !closed) sendAck()
            if (finAcked && peerFin) close()
        }
    }

    /** Queues in-order data for the writer. Takes only what fits the window; false if nothing was taken. */
    private fun accept(p: ByteArray, off: Int, len: Int): Boolean {
        val n = min(len, advWnd())
        if (n <= 0) return false
        val c = ByteArray(n)
        System.arraycopy(p, off, c, 0, n)
        rcvNxt += n
        upPending += n
        upQ.offer(c)
        return true
    }

    private fun processAck(flags: Int, ack: Int, wnd: Int, len: Int, now: Long) {
        val newWnd = wnd shl peerShift
        val wndChanged = newWnd != peerWnd
        peerWnd = newWnd
        val outstanding = sentOff + (if (finSent) 1 else 0)
        val adv = ack - sndUna
        if (adv > 0 && adv <= outstanding) {
            val dataAcked = min(adv, sentOff)
            down.release(dataAcked)                      // `tcp_sent`: the ring is freed as the app acknowledges
            sentOff -= dataAcked
            sndUna += adv
            if (finSent && adv > dataAcked) finAcked = true
            dupAcks = 0
            retries = 0
            rto = INIT_RTO
            lastProgress = now
            space.signalAll()
        } else if (adv == 0 && outstanding > 0 && len == 0 && !wndChanged &&
            (flags and (Pkt.SYN or Pkt.FIN)) == 0) {
            // only a bare duplicate ACK counts (RFC 5681); data segments carrying an old ACK must not
            if (++dupAcks == 3) retransmit()
        }
        pump()
    }

    // ------------------------------------------------------------------ sending to the app
    private fun pump() {
        if (!established || closed) return
        while (true) {
            val inflight = sentOff + (if (finSent) 1 else 0)
            val wndLeft = peerWnd - inflight
            val avail = down.size - sentOff
            if (avail > 0 && wndLeft > 0 && !finSent) {
                val n = min(avail, min(mss, wndLeft))
                val push = if (n == avail) Pkt.PSH else 0
                send(Pkt.ACK or push, sndUna + sentOff, sentOff, n, false)
                sentOff += n
                continue
            }
            if (avail == 0 && downEof && !finSent) {
                send(Pkt.FIN or Pkt.ACK, sndUna + sentOff, -1, 0, false)
                finSent = true
            }
            break
        }
    }

    private fun retransmit() {
        if (sentOff > 0) {
            send(Pkt.ACK or Pkt.PSH, sndUna, 0, min(mss, sentOff), false)
        } else if (finSent && !finAcked) {
            send(Pkt.FIN or Pkt.ACK, sndUna, -1, 0, false)
        }
    }

    private fun advWnd(): Int = max(0, rcvCap - upPending)

    private fun sendAck() {
        send(Pkt.ACK, sndUna + sentOff + (if (finSent) 1 else 0), -1, 0, false)
    }

    private fun sendRst() {
        send(Pkt.RST or Pkt.ACK, sndUna + sentOff, -1, 0, false)
    }

    /**
     * Builds one segment in [scratch] and writes it to the TUN. [ringOff] is where in the downstream ring the
     * payload starts (relative to the oldest unacked byte), -1 for no payload. [synOpts] adds MSS (+ window scale).
     */
    private fun send(flags: Int, seq: Int, ringOff: Int, dLen: Int, synOpts: Boolean) {
        val b = scratch
        val optLen = if (!synOpts) 0 else if (wsOk) 8 else 4
        val tcpHdr = 20 + optLen
        val total = 20 + tcpHdr + dLen
        Pkt.ipHeader(b, total, host.nextPacketId(), Pkt.TCP, sIp, cIp)
        Pkt.p16(b, 20, sPort)
        Pkt.p16(b, 22, cPort)
        Pkt.p32(b, 24, seq)
        Pkt.p32(b, 28, if ((flags and Pkt.ACK) != 0) rcvNxt else 0)
        b[32] = ((tcpHdr / 4) shl 4).toByte()
        b[33] = flags.toByte()
        val w = advWnd()
        // the window in a SYN is never scaled (RFC 7323)
        val field = if (synOpts) min(w, NO_SCALE_WND) else min(w ushr ourShift, 65535)
        lastAdvWnd = if (synOpts) field else field shl ourShift
        Pkt.p16(b, 34, field)
        Pkt.p16(b, 36, 0)
        Pkt.p16(b, 38, 0)
        if (synOpts) {
            b[40] = 2; b[41] = 4
            Pkt.p16(b, 42, OUR_MSS)
            if (wsOk) {
                b[44] = 1                                // NOP
                b[45] = 3; b[46] = 3                     // window scale, length 3
                b[47] = ourShift.toByte()
            }
        }
        if (dLen > 0) down.peek(b, 20 + tcpHdr, ringOff, dLen)
        Pkt.p16(b, 36, Pkt.transportChecksum(b, Pkt.TCP, sIp, cIp, tcpHdr + dLen))
        if ((flags and Pkt.ACK) != 0) { ackPending = 0; ackSince = 0L }
        host.writePacket(b, total)
        lastActivity = System.currentTimeMillis()
    }

    // ------------------------------------------------------------------ timers / teardown
    fun tick(now: Long) {
        lock.withLock {
            if (closed) return
            if (!established) {
                if (now - created > HANDSHAKE_MS) close()
                return
            }
            if (tunnel == null && now - created > CONNECT_MS) { fail(); return }
            if (now - lastActivity > IDLE_MS) { sendRst(); close(); return }
            if (ackPending > 0 && ackSince != 0L && now - ackSince >= DELACK_MS) sendAck()
            val inflight = sentOff + (if (finSent) 1 else 0)
            if (inflight > 0 && !finAcked) {
                if (now - lastProgress > rto) {
                    retransmit()
                    lastProgress = now
                    rto = min(rto * 2, MAX_RTO)
                    if (++retries > MAX_RETRIES) { sendRst(); close() }
                }
            } else if (peerWnd == 0 && down.size - sentOff > 0 && now - lastProgress > 1500) {
                // zero-window probe: one byte beyond the window
                send(Pkt.ACK, sndUna + sentOff, sentOff, 1, false)
                lastProgress = now
            }
            if (down.size == 0 && now - lastActivity > BUFFER_RELEASE_MS) down.trim()
        }
    }

    /** Tunnel failed or refused: reset the app's connection. */
    fun fail() {
        lock.withLock {
            if (closed) return
            if (synAckSent) sendRst()
            close()
        }
    }

    fun close() {
        var victim: Tunnel? = null
        lock.withLock {
            if (closed) return
            closed = true
            space.signalAll()
            host.flowClosed(key, this)
            upQ.offer(POISON)
            down.clear()
            victim = tunnel
            tunnel = null
        }
        val t = victim ?: return
        try {
            host.execute(Runnable { t.close() })
        } catch (rejected: RuntimeException) {
            t.close()
        }
    }

    /** Used when the whole stack stops: no RST, no async work. */
    fun shutdownSilently() {
        var victim: Tunnel? = null
        lock.withLock {
            if (closed) return
            closed = true
            space.signalAll()
            upQ.offer(POISON)
            victim = tunnel
            tunnel = null
        }
        victim?.close()
    }
}
