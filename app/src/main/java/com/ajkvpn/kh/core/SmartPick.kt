package com.ajkvpn.kh.core

import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Smart connect: which server works, and which of them is the fastest right now.
 *
 * Every server gets the same real test: a web request to Cloudflare / Google through it, and the time of the answer on the open
 * connection (phone -> server -> internet -> back). A server that only accepts connections but carries nothing (ended V2RAY
 * account, a CDN whose server is off) does not pass, although a normal ping shows a number for it.
 */
object SmartPick {
    class Item(val id: String, /** DNS tunnels: only when nothing else works */ val slow: Boolean, val test: () -> Long)
    class Result(val id: String, val ms: Long)

    private const val PARALLEL = 12
    /** After the first working server the others get this long to beat it. */
    const val GRACE_MS = 1500L
    const val LIMIT_MS = 45_000L

    /** Blocking. Tests [items] in their order, several at a time. Null = none works, or [alive] turned false. */
    fun best(items: List<Item>, alive: () -> Boolean): Result? {
        if (items.isEmpty()) return null
        val pool = Executors.newFixedThreadPool(minOf(PARALLEL, items.size)) { r -> Thread(r, "ajk-smart").apply { isDaemon = true } }
        val done = LinkedBlockingQueue<Pair<Item, Long>>()
        try {
            for (it in items) pool.execute {
                val ms = try { it.test() } catch (e: Throwable) { -1L }
                done.add(Pair(it, ms))
            }
            val start = System.nanoTime()
            fun now() = (System.nanoTime() - start) / 1_000_000
            var left = items.size
            var fast: Result? = null
            var slow: Result? = null
            var until = LIMIT_MS
            while (left > 0 && now() < until && alive()) {
                val (item, ms) = done.poll(100, TimeUnit.MILLISECONDS) ?: continue
                left--
                if (ms < 0) continue
                if (item.slow) {
                    if (slow == null || ms < slow.ms) slow = Result(item.id, ms)
                } else {
                    if (fast == null) until = minOf(until, now() + GRACE_MS)
                    if (fast == null || ms < fast.ms) fast = Result(item.id, ms)
                }
            }
            return if (alive()) fast ?: slow else null
        } catch (e: InterruptedException) {
            return null
        } finally {
            pool.shutdownNow()
        }
    }

    /** The test of one server: milliseconds of an answer from the internet through it; throws when it does not work. */
    @Throws(IOException::class)
    fun measure(p: Profile): Long {
        val slow = isSlow(p)
        val c = AjkClient(p)
        return try {
            ask(c, "1.1.1.1", "/", if (slow) 10_000 else 4500)
        } catch (e: IOException) {                       // some servers cannot reach 1.1.1.1
            ask(c, "www.google.com", "/generate_204", if (slow) 8000 else 3500)
        } finally {
            c.shutdown()                                 // UDP servers: the session of the test must not stay open
        }
    }

    /**
     * Does [c] carry the internet right now? True as soon as one of three well-known places answers through it. The old check
     * ("the server took the request") always passed on V2RAY servers, which accept it without a word also when the account has ended.
     */
    @JvmStatic
    fun check(c: AjkClient): Boolean {
        val slow = isSlow(c.profile())
        val limit = if (slow) 12_000 else 6000
        val got = LinkedBlockingQueue<Boolean>()
        val asks = listOf<() -> Unit>(
            { ask(c, "1.1.1.1", "/", limit) },
            { ask(c, "www.google.com", "/generate_204", limit) },
            { dnsAsk(c, limit) })
        val end = System.nanoTime() + (limit + 500) * 1_000_000L
        var failed = 0
        for ((i, a) in asks.withIndex()) {
            Thread({ got.add(try { a(); true } catch (e: Throwable) { false }) }, "ajk-check").apply { isDaemon = true }.start()
            // the first one normally answers in one round trip; the others only start when it does not
            val r = try { got.poll(if (i < 2) (if (slow) 3000L else 1200L) else limit.toLong(), TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { return false }
            if (r == true) return true
            if (r == false) failed++
        }
        while (failed < asks.size) {
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) return false
            if (try { got.poll(left, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { return false } ?: return false) return true
            failed++
        }
        return false
    }

    /** A lookup over TCP at 8.8.8.8: for servers that block web requests. */
    private fun dnsAsk(c: AjkClient, timeoutMs: Int) {
        val q = byteArrayOf(0, 17, 1, 2, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 2, 0, 1)      // the root's name servers
        timed(timeoutMs) { t ->
            val tun = c.openTcp("8.8.8.8", 53)
            if (t.set(tun)) {
                tun.write(q, 0, q.size)
                if ((tun.read() ?: throw IOException("closed")).isEmpty()) throw IOException("empty")
            }
            1L
        }
    }

    fun isSlow(p: Profile) = p.isDns || p.isDns2 || p.isVayDns

    private fun ask(c: AjkClient, host: String, path: String, timeoutMs: Int): Long = timed(timeoutMs) { t ->
        val tun = c.openTcp(host, 80)
        if (!t.set(tun)) throw IOException("too late")
        val req = "HEAD $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nConnection: keep-alive\r\n\r\n".toByteArray()
        val first = once(tun, req)                       // includes the server's own connect
        val again = try { once(tun, req) } catch (e: IOException) { first }   // the clean round trip
        minOf(first, again).coerceAtLeast(1)
    }

    /** The time limit holds for all of it: a dead address alone can keep a connect waiting much longer. */
    private fun timed(timeoutMs: Int, work: (Holder) -> Long): Long {
        val t = Holder()
        val res = LinkedBlockingQueue<Any>()
        Thread({
            res.add(try { work(t) } catch (e: Throwable) { if (e is IOException) e else IOException(e.toString()) })
        }, "ajk-smart-ask").apply { isDaemon = true }.start()
        try {
            val r = res.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS) ?: throw IOException("Server did not answer in time")
            if (r is IOException) throw r
            return r as Long
        } catch (e: InterruptedException) {
            throw IOException("interrupted")
        } finally {
            t.close()
        }
    }

    private fun once(t: Tunnel, req: ByteArray): Long {
        val t0 = System.nanoTime()
        t.write(req, 0, req.size)
        val head = StringBuilder()
        while (head.indexOf("\r\n\r\n") < 0) {
            val d = t.read() ?: throw IOException("Server closed the connection")
            head.append(String(d, Charsets.ISO_8859_1))
            if (!"HTTP/".startsWith(head.take(5)) || head.length > 65536) throw IOException("no web answer through this server")
        }
        return (System.nanoTime() - t0) / 1_000_000
    }

    /** The tunnel under test; closed by whoever comes first, the end of the test or its time limit. */
    private class Holder {
        private var t: Tunnel? = null
        private var closed = false
        @Synchronized fun set(x: Tunnel): Boolean { if (closed) { x.close(); return false }; t = x; return true }
        fun close() { val x = synchronized(this) { closed = true; t.also { t = null } }; x?.close() }
    }
}
