package com.ajkvpn.kh.hevflow

/**
 * Circular byte buffer, the Kotlin counterpart of hev-socks5-tunnel's `hev-ring-buffer`.
 *
 * It holds the downstream bytes of one TCP flow: written by the tunnel reader, read (peeked) while building TCP
 * segments, and released only when the app has ACKed them, so a retransmit can read the same bytes again.
 * Memory grows lazily up to [max] and an idle, empty buffer shrinks back with [trim] (hev releases the stack of
 * an idle session the same way). Not thread safe: the owner guards it.
 */
internal class RingBuf(private val initial: Int, private val max: Int, private val min: Int = max) {
    companion object {
        /** Bytes stored in every ring together (shared budget: a busy flow grows past [min] only while this is low). */
        val total = java.util.concurrent.atomic.AtomicLong()
        const val BUDGET = 16L * 1024 * 1024
    }
    private var buf = ByteArray(minOf(initial, max))
    private var head = 0

    /** Bytes stored (sent but unacked + not yet sent). */
    var size = 0
        private set

    /** Room left: up to [max] while all rings together hold less than [BUDGET], else up to [min]. */
    val free: Int get() = maxOf(0, (if (total.get() < BUDGET) max else min) - size)

    /** Appends up to [len] bytes, returns how many fit. */
    fun write(src: ByteArray, off: Int, len: Int): Int {
        val n = minOf(len, free)
        if (n <= 0) return 0
        ensure(size + n)
        val cap = buf.size
        val tail = (head + size) % cap
        val first = minOf(n, cap - tail)
        System.arraycopy(src, off, buf, tail, first)
        if (first < n) System.arraycopy(src, off + first, buf, 0, n - first)
        size += n
        total.addAndGet(n.toLong())
        return n
    }

    /** Copies [len] bytes that start [rel] bytes after the oldest stored byte into [dst]. Does not consume them. */
    fun peek(dst: ByteArray, dstOff: Int, rel: Int, len: Int) {
        if (len <= 0) return
        val cap = buf.size
        val start = (head + rel) % cap
        val first = minOf(len, cap - start)
        System.arraycopy(buf, start, dst, dstOff, first)
        if (first < len) System.arraycopy(buf, 0, dst, dstOff + first, len - first)
    }

    /** Drops the [n] oldest bytes (they were acknowledged). */
    fun release(n: Int) {
        if (n <= 0) return
        val k = minOf(n, size)
        head = (head + k) % buf.size
        size -= k
        total.addAndGet(-k.toLong())
        if (size == 0) head = 0
    }

    /** Gives memory back when nothing is stored. */
    fun trim() {
        if (size == 0 && buf.size > initial) {
            buf = ByteArray(minOf(initial, max))
            head = 0
        }
    }

    fun clear() {
        total.addAndGet(-size.toLong())
        size = 0
        head = 0
        trim()
    }

    private fun ensure(need: Int) {
        if (need <= buf.size) return
        val cap = minOf(max, maxOf(buf.size * 2, need))
        val nb = ByteArray(cap)
        if (size > 0) peek(nb, 0, 0, size)          // linearise while copying
        buf = nb
        head = 0
    }
}
