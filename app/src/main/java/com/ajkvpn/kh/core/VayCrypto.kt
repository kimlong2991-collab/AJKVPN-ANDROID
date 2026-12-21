package com.ajkvpn.kh.core

import java.io.IOException
import java.math.BigInteger
import java.security.SecureRandom

/*
 * Pure-Kotlin crypto for the VayDNS tunnel (minSdk 21 has no X25519 / BLAKE2s / ChaCha20-Poly1305 with AAD in the JCA):
 * X25519, BLAKE2s, HMAC-BLAKE2s, ChaCha20-Poly1305 (with associated data) and Noise_NK_25519_ChaChaPoly_BLAKE2s.
 * Every primitive was checked against reference libraries (see docs/VAYDNS.md, tools/vaydns_*_ref.py).
 */

internal object X25519 {
    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val A24: BigInteger = BigInteger.valueOf(121665)

    private fun leToBig(b: ByteArray): BigInteger {
        val r = ByteArray(b.size)
        for (i in b.indices) r[i] = b[b.size - 1 - i]
        return BigInteger(1, r)
    }

    private fun bigToLe(v: BigInteger): ByteArray {
        val out = ByteArray(32)
        val be = v.toByteArray()                       // big endian, may have a leading zero byte
        var i = 0
        var j = be.size - 1
        while (j >= 0 && i < 32) { out[i++] = be[j--] }
        return out
    }

    fun scalarMult(k: ByteArray, u: ByteArray): ByteArray {
        val kc = k.copyOf(32)
        kc[0] = (kc[0].toInt() and 248).toByte()
        kc[31] = ((kc[31].toInt() and 127) or 64).toByte()
        val ki = leToBig(kc)
        val uc = u.copyOf(32)
        uc[31] = (uc[31].toInt() and 127).toByte()
        val x1 = leToBig(uc).mod(P)
        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0
        for (t in 254 downTo 0) {
            val kt = if (ki.testBit(t)) 1 else 0
            swap = swap xor kt
            if (swap == 1) { val a = x2; x2 = x3; x3 = a; val b = z2; z2 = z3; z3 = b }
            swap = kt
            val a = x2.add(z2).mod(P)
            val aa = a.multiply(a).mod(P)
            val b = x2.subtract(z2).mod(P)
            val bb = b.multiply(b).mod(P)
            val e = aa.subtract(bb).mod(P)
            val c = x3.add(z3).mod(P)
            val d = x3.subtract(z3).mod(P)
            val da = d.multiply(a).mod(P)
            val cb = c.multiply(b).mod(P)
            val s = da.add(cb).mod(P)
            val df = da.subtract(cb).mod(P)
            x3 = s.multiply(s).mod(P)
            z3 = x1.multiply(df.multiply(df).mod(P)).mod(P)
            x2 = aa.multiply(bb).mod(P)
            z2 = e.multiply(aa.add(A24.multiply(e)).mod(P)).mod(P)
        }
        if (swap == 1) { val a = x2; x2 = x3; x3 = a; val b = z2; z2 = z3; z3 = b }
        return bigToLe(x2.multiply(z2.modPow(P.subtract(BigInteger.valueOf(2)), P)).mod(P))
    }

    val BASE: ByteArray = ByteArray(32).also { it[0] = 9 }
    fun publicKey(priv: ByteArray): ByteArray = scalarMult(priv, BASE)
}

internal object Blake2s {
    private val IV = intArrayOf(0x6A09E667, 0xBB67AE85.toInt(), 0x3C6EF372, 0xA54FF53A.toInt(),
        0x510E527F, 0x9B05688C.toInt(), 0x1F83D9AB, 0x5BE0CD19)
    private val SIGMA = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
        intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
        intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
        intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
        intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
        intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
        intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
        intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
        intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
        intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0))

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)

    private fun g(v: IntArray, a: Int, b: Int, c: Int, d: Int, x: Int, y: Int) {
        v[a] = v[a] + v[b] + x; v[d] = Integer.rotateRight(v[d] xor v[a], 16)
        v[c] = v[c] + v[d]; v[b] = Integer.rotateRight(v[b] xor v[c], 12)
        v[a] = v[a] + v[b] + y; v[d] = Integer.rotateRight(v[d] xor v[a], 8)
        v[c] = v[c] + v[d]; v[b] = Integer.rotateRight(v[b] xor v[c], 7)
    }

    fun hash(vararg parts: ByteArray): ByteArray = digest(0x01010020, parts)

    /** Keyed BLAKE2s with a 16-byte result (WireGuard's MAC). */
    fun keyed16(key: ByteArray, data: ByteArray): ByteArray =
        digest(0x01010000 or (key.size shl 8) or 16, arrayOf(key.copyOf(64), data)).copyOf(16)

    private fun digest(param: Int, parts: Array<out ByteArray>): ByteArray {
        var total = 0
        for (p in parts) total += p.size
        val data = ByteArray(total)
        var o = 0
        for (p in parts) { System.arraycopy(p, 0, data, o, p.size); o += p.size }
        val h = IV.copyOf()
        h[0] = h[0] xor param
        var t = 0L
        var pos = 0
        val blk = ByteArray(64)
        val m = IntArray(16)
        val v = IntArray(16)
        while (true) {
            val chunk = minOf(64, data.size - pos)
            val last = data.size - pos <= 64
            java.util.Arrays.fill(blk, 0)
            System.arraycopy(data, pos, blk, 0, chunk)
            t += chunk
            for (i in 0 until 16) m[i] = le32(blk, i * 4)
            for (i in 0 until 8) { v[i] = h[i]; v[i + 8] = IV[i] }
            v[12] = v[12] xor (t and 0xffffffffL).toInt()
            v[13] = v[13] xor ((t ushr 32) and 0xffffffffL).toInt()
            if (last) v[14] = v[14].inv()
            for (r in 0 until 10) {
                val s = SIGMA[r]
                g(v, 0, 4, 8, 12, m[s[0]], m[s[1]]); g(v, 1, 5, 9, 13, m[s[2]], m[s[3]])
                g(v, 2, 6, 10, 14, m[s[4]], m[s[5]]); g(v, 3, 7, 11, 15, m[s[6]], m[s[7]])
                g(v, 0, 5, 10, 15, m[s[8]], m[s[9]]); g(v, 1, 6, 11, 12, m[s[10]], m[s[11]])
                g(v, 2, 7, 8, 13, m[s[12]], m[s[13]]); g(v, 3, 4, 9, 14, m[s[14]], m[s[15]])
            }
            for (i in 0 until 8) h[i] = h[i] xor v[i] xor v[i + 8]
            pos += 64
            if (last) break
        }
        val out = ByteArray(32)
        for (i in 0 until 8) for (j in 0 until 4) out[i * 4 + j] = (h[i] ushr (8 * j)).toByte()
        return out
    }

    /** HMAC-BLAKE2s (block size 64) as the Noise spec defines it. */
    fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val k = ByteArray(64)
        val kk = if (key.size > 64) hash(key) else key
        System.arraycopy(kk, 0, k, 0, kk.size)
        val ipad = ByteArray(64) { (k[it].toInt() xor 0x36).toByte() }
        val opad = ByteArray(64) { (k[it].toInt() xor 0x5c).toByte() }
        return hash(opad, hash(ipad, data))
    }
}

/**
 * ChaCha20-Poly1305 (RFC 8439) with associated data and an explicit 12-byte nonce.
 * The work is done by [FastChaPoly] (allocation-free 26-bit-limb Poly1305): the BigInteger version that used to live
 * here limited the whole VayDNS tunnel to about 20 Mbit/s because every Noise message passed through it.
 */
internal object ChaPoly {
    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, pt: ByteArray): ByteArray = FastChaPoly.seal(key, nonce, aad, pt)

    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, ctTag: ByteArray): ByteArray = FastChaPoly.open(key, nonce, aad, ctTag)
}

/** One direction of the Noise transport phase. */
internal class NoiseCipher(private val key: ByteArray) {
    private var n = 0L
    private val none = ByteArray(0)
    private fun nonce(): ByteArray {
        val v = ByteArray(12)
        for (i in 0 until 8) v[4 + i] = (n ushr (8 * i)).toByte()
        return v
    }
    fun encrypt(pt: ByteArray): ByteArray = seal(none, pt)
    fun decrypt(ct: ByteArray): ByteArray = open(none, ct)
    fun seal(ad: ByteArray, pt: ByteArray): ByteArray { val r = ChaPoly.seal(key, nonce(), ad, pt); n++; return r }
    fun open(ad: ByteArray, ct: ByteArray): ByteArray { val r = ChaPoly.open(key, nonce(), ad, ct); n++; return r }
}

/** Client side of Noise_NK_25519_ChaChaPoly_BLAKE2s with the dnstt / VayDNS prologue. */
internal class NoiseInitiator(private val serverPub: ByteArray, private val e: ByteArray = newPrivateKey(),
                              prologue: ByteArray = PROLOGUE) {
    private var ck: ByteArray
    private var h: ByteArray
    private var k: NoiseCipher? = null

    init {
        h = Blake2s.hash(PROTOCOL)
        ck = h
        mixHash(prologue)
        mixHash(serverPub)
    }

    private fun mixHash(d: ByteArray) { h = Blake2s.hash(h, d) }

    private fun hkdf2(ikm: ByteArray): Array<ByteArray> {
        val t = Blake2s.hmac(ck, ikm)
        val o1 = Blake2s.hmac(t, byteArrayOf(1))
        val o2 = Blake2s.hmac(t, o1 + byteArrayOf(2))
        return arrayOf(o1, o2)
    }

    private fun mixKey(ikm: ByteArray) {
        val r = hkdf2(ikm)
        ck = r[0]
        k = NoiseCipher(r[1])
    }

    private fun encHash(pt: ByteArray): ByteArray {
        val c = k
        val ct = if (c == null) pt else c.seal(h, pt)
        mixHash(ct)
        return ct
    }

    private fun decHash(ct: ByteArray): ByteArray {
        val c = k
        val pt = if (c == null) ct else c.open(h, ct)
        mixHash(ct)
        return pt
    }

    /** `-> e, es` */
    fun firstMessage(): ByteArray = firstMessage(ByteArray(0))

    /** `-> e, es` with an encrypted payload (the UDP IP tunnel sends its login in it). */
    fun firstMessage(payload: ByteArray): ByteArray {
        val ePub = X25519.publicKey(e)
        mixHash(ePub)
        mixKey(X25519.scalarMult(e, serverPub))
        return ePub + encHash(payload)
    }

    /**
     * `<- e, ee` with a payload: returns (send key, receive key, payload) as raw keys; the UDP IP tunnel uses them
     * with its own per-packet nonces (packets may be lost or reordered, so a running nonce would not work).
     */
    fun readSecondWithPayload(msg: ByteArray): Triple<ByteArray, ByteArray, ByteArray> {
        if (msg.size < 48) throw IOException("noise: short handshake message")
        val re = msg.copyOf(32)
        mixHash(re)
        mixKey(X25519.scalarMult(e, re))
        val p = decHash(msg.copyOfRange(32, msg.size))
        val r = hkdf2(ByteArray(0))
        return Triple(r[0], r[1], p)
    }

    /** `<- e, ee` : returns (send cipher, receive cipher). */
    fun readSecond(msg: ByteArray): Pair<NoiseCipher, NoiseCipher> {
        if (msg.size < 32) throw IOException("noise: short handshake message")
        val re = msg.copyOf(32)
        mixHash(re)
        mixKey(X25519.scalarMult(e, re))
        if (decHash(msg.copyOfRange(32, msg.size)).isNotEmpty()) throw IOException("noise: unexpected server payload")
        val r = hkdf2(ByteArray(0))
        return Pair(NoiseCipher(r[0]), NoiseCipher(r[1]))
    }

    companion object {
        private val PROTOCOL = "Noise_NK_25519_ChaChaPoly_BLAKE2s".toByteArray(Charsets.US_ASCII)
        private val PROLOGUE = "dnstt 2020-04-13".toByteArray(Charsets.US_ASCII)
        const val MAX_PLAIN = 4096

        fun newPrivateKey(): ByteArray {
            val b = ByteArray(32)
            SecureRandom().nextBytes(b)
            b[0] = (b[0].toInt() and 248).toByte()
            b[31] = ((b[31].toInt() and 127) or 64).toByte()
            return b
        }

        fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

        /** 64 hex characters -> 32 bytes, or null. */
        fun unhex(s: String): ByteArray? {
            val t = s.trim()
            if (t.length != 64) return null
            val out = ByteArray(32)
            for (i in 0 until 32) {
                val v = t.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
                out[i] = v.toByte()
            }
            return out
        }
    }
}
