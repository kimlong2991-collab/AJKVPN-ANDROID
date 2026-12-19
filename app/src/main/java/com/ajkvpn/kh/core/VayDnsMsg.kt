package com.ajkvpn.kh.core

import java.io.IOException
import java.util.Locale

/** DNS wire format for the VayDNS client: queries with EDNS(0), response parsing, and payload extraction for every record type. */
internal object VayDnsMsg {
    const val RR_A = 1
    const val RR_NS = 2
    const val RR_CNAME = 5
    const val RR_NULL = 10
    const val RR_MX = 15
    const val RR_TXT = 16
    const val RR_AAAA = 28
    const val RR_SRV = 33
    const val RR_OPT = 41
    const val RR_CAA = 257

    private const val B32 = "abcdefghijklmnopqrstuvwxyz234567"

    fun recordType(name: String): Int = when (name.trim().lowercase(Locale.US)) {
        "", "txt" -> RR_TXT
        "cname" -> RR_CNAME
        "null" -> RR_NULL
        "a" -> RR_A
        "aaaa" -> RR_AAAA
        "mx" -> RR_MX
        "ns" -> RR_NS
        "srv" -> RR_SRV
        "caa" -> RR_CAA
        else -> throw IllegalArgumentException("VDNS record must be txt, null, cname, ns, mx, srv, a, aaaa or caa")
    }

    fun b32Encode(data: ByteArray): String {
        val sb = StringBuilder((data.size * 8 + 4) / 5)
        var buf = 0
        var bits = 0
        for (x in data) {
            buf = (buf shl 8) or (x.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                sb.append(B32[(buf ushr bits) and 31])
            }
            buf = buf and ((1 shl bits) - 1)
        }
        if (bits > 0) sb.append(B32[(buf shl (5 - bits)) and 31])
        return sb.toString()
    }

    fun b32Decode(s: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(s.size * 5 / 8)
        var buf = 0
        var bits = 0
        for (c0 in s) {
            val c = Character.toLowerCase((c0.toInt() and 0xff).toChar())
            val v = when (c) { in 'a'..'z' -> c - 'a'; in '2'..'7' -> c - '2' + 26; else -> throw IOException("bad base32") }
            buf = (buf shl 5) or v
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out.write((buf ushr bits) and 0xff)
                buf = buf and ((1 shl bits) - 1)
            }
        }
        return out.toByteArray()
    }

    /** "t.example.com" -> labels. */
    fun parseName(s: String): List<ByteArray> {
        val t = s.trim().trimEnd('.')
        if (t.isEmpty()) return emptyList()
        val labels = t.split('.').map { it.toByteArray(Charsets.US_ASCII) }
        checkName(labels)
        return labels
    }

    private fun checkName(labels: List<ByteArray>) {
        var total = 1
        for (l in labels) {
            if (l.isEmpty()) throw IOException("name contains a zero-length label")
            if (l.size > 63) throw IOException("name contains a label longer than 63 octets")
            total += 1 + l.size
        }
        if (total > 255) throw IOException("name is longer than 255 octets")
    }

    fun nameWireLen(n: List<ByteArray>): Int { var t = 1; for (l in n) t += 1 + l.size; return t }

    private fun nameWire(n: List<ByteArray>): ByteArray {
        val o = java.io.ByteArrayOutputStream()
        for (l in n) { o.write(l.size); o.write(l) }
        o.write(0)
        return o.toByteArray()
    }

    /** Raw raw bytes that fit one query name (client MTU before the ClientID / length framing). */
    fun nameCapacity(domain: List<ByteArray>, maxQnameLen: Int, maxLabels: Int): Int {
        var mq = maxQnameLen
        if (mq <= 0 || mq > 253) mq = 253
        var dom = 0
        for (l in domain) dom += 1 + l.size
        if (mq <= dom) return 0
        var cap = (mq - dom) * 63 / 64
        if (maxLabels > 0 && cap > maxLabels * 63) cap = maxLabels * 63
        return cap * 5 / 8
    }

    /** A complete query packet carrying [raw] in its name, with an EDNS(0) OPT advertising 4096 bytes. */
    fun buildQuery(id: Int, raw: ByteArray, domain: List<ByteArray>, maxQnameLen: Int, maxLabels: Int, qtype: Int): ByteArray {
        var mq = maxQnameLen
        if (mq <= 0 || mq > 253) mq = 253
        var dom = 0
        for (l in domain) dom += 1 + l.size
        if (mq <= dom) throw IOException("domain too long for max-qname-len")
        var cap = (mq - dom) * 63 / 64
        if (maxLabels > 0 && cap > maxLabels * 63) cap = maxLabels * 63
        var enc = b32Encode(raw)
        if (enc.length > cap) enc = enc.substring(0, cap)
        val labels = ArrayList<ByteArray>()
        var i = 0
        while (i < enc.length) { val e = minOf(i + 63, enc.length); labels.add(enc.substring(i, e).toByteArray(Charsets.US_ASCII)); i = e }
        labels.addAll(domain)
        checkName(labels)
        val o = java.io.ByteArrayOutputStream(64 + enc.length)
        fun u16(v: Int) { o.write(v ushr 8); o.write(v) }
        u16(id); u16(0x0100); u16(1); u16(0); u16(0); u16(1)
        o.write(nameWire(labels)); u16(qtype); u16(1)
        o.write(0); u16(RR_OPT); u16(4096); u16(0); u16(0); u16(0)          // root name, OPT, class=4096, ttl=0, rdlen=0
        return o.toByteArray()
    }

    private class Rd(val b: ByteArray, var p: Int = 0) {
        fun u8(): Int { if (p >= b.size) throw IOException("short"); return b[p++].toInt() and 0xff }
        fun u16(): Int = (u8() shl 8) or u8()
        fun take(n: Int): ByteArray { if (p + n > b.size) throw IOException("short"); val r = b.copyOfRange(p, p + n); p += n; return r }
        fun name(): List<ByteArray> {
            val labels = ArrayList<ByteArray>()
            var ptrs = 0
            var back = -1
            while (true) {
                val t = u8()
                when (t and 0xc0) {
                    0x00 -> { val n = t and 0x3f; if (n == 0) break; labels.add(take(n)) }
                    0xc0 -> {
                        val off = ((t and 0x3f) shl 8) or u8()
                        if (back < 0) back = p
                        if (++ptrs > 10) throw IOException("too many compression pointers")
                        if (off >= b.size) throw IOException("bad pointer")
                        p = off
                    }
                    else -> throw IOException("reserved label type")
                }
            }
            if (back >= 0) p = back
            checkName(labels)
            return labels
        }
    }

    class Answer(val name: List<ByteArray>, val type: Int, val data: ByteArray)
    class Response(val flags: Int, val answers: List<Answer>) { val rcode: Int get() = flags and 0xf }

    fun parseResponse(buf: ByteArray, len: Int): Response {
        val r = Rd(buf.copyOf(len))
        r.u16()
        val flags = r.u16()
        val qd = r.u16(); val an = r.u16(); val ns = r.u16(); val ar = r.u16()
        for (i in 0 until qd) { r.name(); r.u16(); r.u16() }
        val answers = ArrayList<Answer>()
        for (i in 0 until an + ns + ar) {
            val name = r.name()
            val type = r.u16()
            r.u16(); r.u16(); r.u16()                  // class, ttl hi, ttl lo
            val rdlen = r.u16()
            val start = r.p
            if (start + rdlen > r.b.size) throw IOException("short rdata")
            var data: ByteArray? = null
            val hdr = when {
                type == RR_MX && rdlen > 2 -> 2
                type == RR_SRV && rdlen > 6 -> 6
                (type == RR_CNAME || type == RR_NS) && rdlen > 0 -> 0
                else -> -1
            }
            if (hdr >= 0) {
                try {
                    val h = r.take(hdr)
                    val n = r.name()
                    data = h + nameWire(n)
                    r.p = start + rdlen
                } catch (e: IOException) { r.p = start; data = null }
            }
            if (data == null) data = r.take(rdlen)
            if (i < an) answers.add(Answer(name, type, data))
        }
        return Response(flags, answers)
    }

    private fun suffixOk(name: List<ByteArray>, domain: List<ByteArray>): List<ByteArray>? {
        if (name.size < domain.size) return null
        val split = name.size - domain.size
        for (i in domain.indices) {
            if (!String(name[split + i], Charsets.ISO_8859_1).equals(String(domain[i], Charsets.ISO_8859_1), ignoreCase = true)) return null
        }
        return name.subList(0, split)
    }

    private fun fromName(data: ByteArray, domain: List<ByteArray>): ByteArray? {
        val labels = ArrayList<ByteArray>()
        var i = 0
        while (true) {
            if (i >= data.size) return null
            val n = data[i++].toInt() and 0xff
            if (n == 0) break
            if (n > 63 || i + n > data.size) return null
            labels.add(data.copyOfRange(i, i + n)); i += n
        }
        val prefix = suffixOk(labels, domain) ?: return null
        val o = java.io.ByteArrayOutputStream()
        for (l in prefix) o.write(l)
        return try { b32Decode(o.toByteArray()) } catch (e: IOException) { null }
    }

    private fun decodeMulti(chunks: List<ByteArray>): ByteArray? {
        val o = java.io.ByteArrayOutputStream()
        for (c in chunks) o.write(c)
        val all = o.toByteArray()
        if (all.size < 2) return null
        val n = ((all[0].toInt() and 0xff) shl 8) or (all[1].toInt() and 0xff)
        if (all.size < 2 + n) return null
        return all.copyOfRange(2, 2 + n)
    }

    /** Downstream payload of a response; null when it is not a usable answer (also for error rcodes: forged / failed). */
    fun payload(resp: Response, domain: List<ByteArray>, rtype: Int): ByteArray? {
        if (resp.flags and 0x8000 == 0) return null
        if (resp.rcode != 0) return null
        if (resp.answers.isEmpty()) return null
        if (rtype == RR_A || rtype == RR_AAAA) {
            val chunks = ArrayList<ByteArray>()
            for (a in resp.answers) { if (a.type != rtype) return null; chunks.add(a.data) }
            return decodeMulti(chunks)
        }
        if (resp.answers.size != 1) return null
        val a = resp.answers[0]
        if (suffixOk(a.name, domain) == null || a.type != rtype) return null
        val d = a.data
        return when (rtype) {
            RR_NULL -> d
            RR_CAA -> if (d.size < 2 || d.size < 2 + (d[1].toInt() and 0xff)) null else d.copyOfRange(2 + (d[1].toInt() and 0xff), d.size)
            RR_CNAME, RR_NS -> fromName(d, domain)
            RR_MX -> if (d.size < 2) null else fromName(d.copyOfRange(2, d.size), domain)
            RR_SRV -> if (d.size < 6) null else fromName(d.copyOfRange(6, d.size), domain)
            else -> decodeTxt(d)
        }
    }

    private fun decodeTxt(p0: ByteArray): ByteArray? {
        val o = java.io.ByteArrayOutputStream()
        var p = 0
        while (true) {
            if (p >= p0.size) return null
            val n = p0[p++].toInt() and 0xff
            if (p + n > p0.size) return null
            o.write(p0, p, n)
            p += n
            if (p >= p0.size) break
        }
        return o.toByteArray()
    }
}
