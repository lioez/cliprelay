package com.loez.cliprelay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Lan2VectorTest {
    @Test
    fun matchesRustLan2VectorAndRejectsTamperedAad() {
        val tk = ByteArray(32) { 0x11 }
        val id = ByteArray(16) { 0x22 }
        val from = ByteArray(16) { 0x33 }
        val to = ByteArray(16) { 0x44 }
        val cap = ByteArray(16) { 0x55 }
        val cn = ByteArray(12) { 0x66 }

        val sk = Lan2.deriveSessionKey(tk, id, from, to, cap, cn)
        assertEquals(
            "a004a9e178f1afeb5dd075e68dc7a86d1f29b3d83aaa868fc5f6eb95fd86190f",
            ClipCrypto.hex(sk)
        )

        val nonce = Lan2.frameNonce(0L)
        val aad = Lan2.frameAad(id, from, to, 5L, Lan2.FRAME_DATA, 0L)
        val plain = "hello lan2".toByteArray(Charsets.UTF_8)
        val ct = ClipCrypto.sealAead12(sk, nonce, aad, plain)
        assertEquals(
            "b25d9ea6d066841dda1a5f4e8d56ff2fef02e7f97a3078dd90ba",
            ClipCrypto.hex(ct)
        )
        assertArrayEquals(plain, ClipCrypto.openAead12(sk, nonce, aad, ct))

        // Wrong seq, block index, or tag must fail authentication.
        assertNull(ClipCrypto.openAead12(sk, Lan2.frameNonce(1L), aad, ct))
        assertNull(ClipCrypto.openAead12(sk, nonce, Lan2.frameAad(id, from, to, 6L, Lan2.FRAME_DATA, 0L), ct))
        assertNull(ClipCrypto.openAead12(sk, nonce, Lan2.frameAad(id, from, to, 5L, Lan2.FRAME_EOF, 0L), ct))
    }
}
