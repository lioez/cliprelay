package com.loez.cliprelay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.charset.StandardCharsets

/**
 * Fixed vectors printed by crates/protocol/examples/vectors.rs. If any of
 * these fail the Android client cannot talk to the desktop agent.
 */
class CryptoVectorTest {
    private val passphrase = "test-passphrase"
    private val token = "test-token-0123456789"
    private val saltHex = "93b01915ef217ed9eb776b2e473270b00418b7bfc8c89d30696ece5eb5d91240"
    private val keyHex = "f9d0e8bcc77a31f25b1772f435cae4dca022f2785c95cc9a6245234e5bad6c04"
    private val nonce = ByteArray(24) { 7 }
    private val plaintext = "{\"k\":\"text\",\"t\":\"hello 世界\"}"
    private val plaintextHex = "7b226b223a2274657874222c2274223a2268656c6c6f20e4b896e7958c227d"
    private val cipherHex =
        "5f0b7599bc3842bbdc0ab4d8c3cefcb12983d2cb6c23c7a37495f3143888c025710b0057a5143ac2fcdec25e85a7a2"

    @Test
    fun saltAndKeyMatchDesktopVector() {
        assertEquals(saltHex, ClipCrypto.tokenSalt(token))
        val key = ClipCrypto.deriveKey(passphrase, token)
        assertEquals(keyHex, ClipCrypto.hex(key))
    }

    @Test
    fun sealWithFixedNonceMatchesDesktopVector() {
        val key = ClipCrypto.deriveKey(passphrase, token)
        val encoded = PayloadCodec.encode(ClipPayload.Text("hello 世界"))
        assertEquals(plaintextHex, ClipCrypto.hex(encoded))

        val blob = ClipCrypto.seal(key, encoded, nonce)
        assertEquals(ClipCrypto.b64(nonce), blob.n)
        assertEquals(cipherHex, ClipCrypto.hex(ClipCrypto.unb64(blob.c)!!))
        assertEquals(cipherHex, ClipCrypto.hex(ClipCrypto.sealRaw(key, nonce, encoded)))
    }

    @Test
    fun openVectorYieldsDesktopPlaintext() {
        val key = ClipCrypto.deriveKey(passphrase, token)
        val blob = Blob(ClipCrypto.b64(nonce), ClipCrypto.b64(ClipCrypto.unhex(cipherHex)))
        val plain = ClipCrypto.open(key, blob) ?: kotlin.error("decrypt returned null")
        assertEquals(plaintext, String(plain, StandardCharsets.UTF_8))
        assertEquals(plaintextHex, ClipCrypto.hex(plain))

        val payload = PayloadCodec.decode(plain)
        assertTrue(payload is ClipPayload.Text)
        assertEquals("hello 世界", (payload as ClipPayload.Text).t)
    }

    @Test
    fun tamperedCiphertextIsRejected() {
        val key = ClipCrypto.deriveKey(passphrase, token)
        val ciphertext = ClipCrypto.unhex(cipherHex)
        ciphertext[0] = (ciphertext[0].toInt() xor 0xff).toByte()
        val blob = Blob(ClipCrypto.b64(nonce), ClipCrypto.b64(ciphertext))
        assertNull(ClipCrypto.open(key, blob))
    }

    @Test
    fun payloadEncodingKeepsCjkRaw() {
        val encoded = String(PayloadCodec.encode(ClipPayload.Text("你好")), StandardCharsets.UTF_8)
        assertFalse(encoded.contains("\\u4f60"))
        assertTrue(encoded.contains("你好"))
        assertEquals("{\"k\":\"text\",\"t\":\"你好\"}", encoded)
    }

    @Test
    fun randomNonceIs24Bytes() {
        val random = ClipCrypto.randomNonce()
        assertEquals(24, random.size)
        assertFalse(random.contentEquals(nonce))
    }

    @Test
    fun hexHelpersRoundTrip() {
        val bytes = byteArrayOf(0, 1, 15, 16, 127, -1)
        assertArrayEquals(bytes, ClipCrypto.unhex(ClipCrypto.hex(bytes)))
    }
}
