package com.ajkvpn.kh.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Known-answer tests: the expected values come from independent implementations (hashlib, RFC 7748, `cryptography`, tools/*.py). */
class VayCryptoTest {
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun blake2s_abc() {
        assertEquals("508c5e8c327c14e2e1a72ba34eeb452f37458b209ed63a294d999b4c86675982", hex(Blake2s.hash("abc".toByteArray())))
    }

    @Test fun blake2s_multi_block_matches_concatenation() {
        val a = ByteArray(100) { it.toByte() }
        val b = ByteArray(77) { (it * 3).toByte() }
        assertEquals(hex(Blake2s.hash(a + b)), hex(Blake2s.hash(a, b)))
    }

    @Test fun x25519_rfc7748() {
        val k = unhex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4")
        val u = unhex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c")
        assertEquals("c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552", hex(X25519.scalarMult(k, u)))
    }

    @Test fun x25519_public_key_of_vector_server() {
        val priv = unhex("0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20")
        assertEquals("07a37cbc142093c8b755dc1b10e86cb426374ad16aa853ed0bdfc0b2b86d1c7c", hex(X25519.publicKey(priv)))
    }

    @Test fun chacha20poly1305_with_aad() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(12).also { for (i in 0 until 8) it[4 + i] = i.toByte() }
        val pt = "The quick brown fox jumps over the lazy dog".toByteArray()
        val ct = ChaPoly.seal(key, nonce, "header".toByteArray(), pt)
        assertEquals("6c68eeba57c95cf77504266513fdb046efb1ed0623f3b428fadb0f9e235be9c9f23feb70a062c7765ad6d43f898413c998a64a1cf8a71aa66dcd5b", hex(ct))
        assertArrayEquals(pt, ChaPoly.open(key, nonce, "header".toByteArray(), ct))
        ct[3] = (ct[3].toInt() xor 1).toByte()
        try { ChaPoly.open(key, nonce, "header".toByteArray(), ct); assertTrue("tampered data must be rejected", false) } catch (e: java.io.IOException) { }
    }

    @Test fun chacha20poly1305_rfc8439_vector() {
        val key = ByteArray(32) { (0x80 + it).toByte() }
        val nonce = unhex("070000004041424344454647")
        val aad = unhex("50515253c0c1c2c3c4c5c6c7")
        val pt = "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.".toByteArray()
        val ct = ChaPoly.seal(key, nonce, aad, pt)
        assertEquals("d31a8d34648e60db7b86afbc53ef7ec2a4aded51296e08fea9e2b5a736ee62d63dbea45e8ca9671282fafb69da92728b1a71de0a9e060b2905d6a5b67ecd3b3692ddbd7f2d778b8c9803aee328091b58fab324e4fad675945585808b4831d7bc3ff4def08e4b7a9de576d26586cec64b61161ae10b594f09e26a7e902ecbd0600691", hex(ct))
        assertArrayEquals(pt, ChaPoly.open(key, nonce, aad, ct))
    }

    @Test fun chacha20poly1305_full_noise_message() {
        // a maximum-size (4096 byte) Noise message: the hot path of every download; expected digest from `cryptography`
        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(12).also { for (i in 0 until 8) it[4 + i] = i.toByte() }
        val pt = ByteArray(4096) { ((it * 7 + 3) and 255).toByte() }
        val ct = ChaPoly.seal(key, nonce, ByteArray(0), pt)
        assertEquals("aee57f09b14f279b8eaea7513a0a1fafc059c0647492b46baabed20736222891", hex(java.security.MessageDigest.getInstance("SHA-256").digest(ct)))
        assertArrayEquals(pt, ChaPoly.open(key, nonce, ByteArray(0), ct))
    }

    @Test fun noise_nk_handshake_vector() {
        val serverPub = unhex("07a37cbc142093c8b755dc1b10e86cb426374ad16aa853ed0bdfc0b2b86d1c7c")
        val e1 = unhex("65666768696a6b6c6d6e6f707172737475767778797a7b7c7d7e7f8081828384")
        val ini = NoiseInitiator(serverPub, e1)
        assertEquals("5714769d116bf76436ae74bc793d2c30ad1903c59ac5273805c7e2698b410c364f64b090a220e927b61e39259a6ea323", hex(ini.firstMessage()))
        val msg2 = unhex("4c29f4996985e80d247e80b70303824592ff9fbad74904ea7c3d2bda24e51c12e88babc84445d18e756fe0b4ddd9d13b")
        val (send, _) = ini.readSecond(msg2)
        assertEquals("84b82011261f467cfff1f359d0b8d517ef38495704f40b35369e1aa1", hex(send.encrypt("hello vaydns".toByteArray())))
    }

    @Test fun dns_query_roundtrip_through_a_txt_answer() {
        val domain = VayDnsMsg.parseName("t.example.com")
        val raw = byteArrayOf(1, 2, 3, 4, 5, 6, 7)
        val q = VayDnsMsg.buildQuery(0x1234, raw, domain, 101, 0, VayDnsMsg.RR_TXT)
        // build a response by hand: header + question copied + one TXT answer (name pointer to offset 12)
        val qEnd = q.size - 11                                    // strip the 11-byte OPT record
        val payload = "hello".toByteArray()
        val txt = byteArrayOf(payload.size.toByte()) + payload
        val resp = java.io.ByteArrayOutputStream()
        resp.write(q, 0, 2); resp.write(0x84); resp.write(0x00)  // id, QR|AA
        resp.write(byteArrayOf(0, 1, 0, 1, 0, 0, 0, 0))
        resp.write(q, 12, qEnd - 12)
        resp.write(byteArrayOf(0xC0.toByte(), 12, 0, 16, 0, 1, 0, 0, 0, 60, 0, txt.size.toByte()))
        resp.write(txt)
        val parsed = VayDnsMsg.parseResponse(resp.toByteArray(), resp.size())
        assertEquals("hello", String(VayDnsMsg.payload(parsed, domain, VayDnsMsg.RR_TXT)!!))
    }

    @Test fun kcp_delivers_a_stream_under_loss() {
        val a = VayKcp(7, 70)
        val b = VayKcp(7, 1232)
        a.setWindow(256, 256); b.setWindow(256, 256)
        val data = ByteArray(40_000) { (it * 31 % 251).toByte() }
        a.send(data)
        val got = java.io.ByteArrayOutputStream()
        val rnd = java.util.Random(5)
        var now = 0
        a.flushNow(now)
        while (got.size() < data.size && now < 300_000) {
            a.update(now); b.update(now)
            for (p in a.takeOutput()) if (rnd.nextDouble() >= 0.15) b.input(p)
            for (p in b.takeOutput()) if (rnd.nextDouble() >= 0.15) a.input(p)
            b.recvAll(got)
            now += 5
        }
        assertArrayEquals(data, got.toByteArray())
    }
}
