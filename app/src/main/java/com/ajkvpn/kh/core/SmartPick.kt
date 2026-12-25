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
        if (!p.isEz) return test(p)
        EzTunnel.TESTS.acquireUninterruptibly()          // each needs a process: a few at a time
        try { return test(p) } finally { EzTunnel.TESTS.release() }
    }

    private fun test(p: Profile): Long {
        val slow = isSlow(p)
        val c = AjkClient(p)
        return try {
            ask(c, "1.1.1.1", "/", if (slow) 10_000 else 4500)
        } catch (e: IOException) {                       // some servers cannot reach 1.1.1.1
            ask(c, "www.google.com", "/generate_204", if (slow) 8000 else 3500)
        }
    }

    fun isSlow(p: Profile) = p.isDns || p.isDns2 || p.isVayDns

    /** The time limit holds for all of it: a dead address alone can keep a connect waiting much longer. */
    private fun ask(c: AjkClient, host: String, path: String, timeoutMs: Int): Long {
        val t = Holder()
        val res = LinkedBlockingQueue<Any>()
        Thread({
            try {
                val tun = c.openTcp(host, 80)
                if (!t.set(tun)) return@Thread
                val req = "HEAD $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nConnection: keep-alive\r\n\r\n".toByteArray()
                val first = once(tun, req)               // includes the server's own connect
                val again = try { once(tun, req) } catch (e: IOException) { first }   // the clean round trip
                res.add(minOf(first, again).coerceAtLeast(1))
            } catch (e: Throwable) {
                res.add(if (e is IOException) e else IOException(e.toString()))
            }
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
