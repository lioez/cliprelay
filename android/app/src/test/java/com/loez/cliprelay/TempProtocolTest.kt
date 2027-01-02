package com.loez.cliprelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32

class TempProtocolTest {
    private val validPng1x1 = byteArrayOf(
        137.toByte(), 80, 78, 71, 13, 10, 26, 10,
        0, 0, 0, 13, 73, 72, 68, 82,
        0, 0, 0, 1, 0, 0, 0, 1, 8, 6, 0, 0, 0, 31, 21, 196.toByte(), 137.toByte(),
        0, 0, 0, 10, 73, 68, 65, 84, 120, 156.toByte(), 99, 0, 1, 0, 0, 5, 0, 1, 13, 10, 45, 180.toByte(),
        0, 0, 0, 0, 73, 69, 78, 68, 174.toByte(), 66, 96, 130.toByte(),
    )

    @Test
    fun x25519_hkdf_hmac_sas_and_v3_aad_roundtrip() {
        val hostKp = TempProtocol.generateKeyPair()
        val guestKp = TempProtocol.generateKeyPair()
        val pairId = "0123456789abcdef0123456789abcdef"
        val sessionId = "fedcba9876543210fedcba9876543210"
        val exp = 1_800_000_000_000L

        val thH = TempProtocol.computeTranscriptHash(
            "https://relay.example.com/", pairId, hostKp.publicKey, guestKp.publicKey, TempProtocol.Preset.CLASS, exp
        )
        val thG = TempProtocol.computeTranscriptHash(
            "https://relay.example.com", pairId, hostKp.publicKey, guestKp.publicKey, TempProtocol.Preset.CLASS, exp
        )
        assertTrue(thH.contentEquals(thG))

        val hk = TempProtocol.deriveKeys(hostKp.privateKey, guestKp.publicKey, thH)
        val gk = TempProtocol.deriveKeys(guestKp.privateKey, hostKp.publicKey, thG)
        assertEquals(hk.sas, gk.sas)
        assertEquals(4, hk.sas.length)

        val hTag = TempProtocol.computeConfirmTag(hk.kConfirm, TempProtocol.Role.HOST, thH)
        val gTag = TempProtocol.computeConfirmTag(gk.kConfirm, TempProtocol.Role.GUEST, thG)
        assertTrue(TempProtocol.verifyConfirmTag(gk.kConfirm, TempProtocol.Role.HOST, thG, hTag))
        assertTrue(TempProtocol.verifyConfirmTag(hk.kConfirm, TempProtocol.Role.GUEST, thH, gTag))
        assertFalse(TempProtocol.verifyConfirmTag(gk.kConfirm, TempProtocol.Role.GUEST, thG, hTag))

        // Host -> Guest text with formal AAD binding.
        val sample = "0042  你好世界\n\tconst x = 1; // 🚀"
        val sealedText = TempProtocol.sealTempMessage(hk.kH2G, sessionId, TempProtocol.Role.HOST, TempProtocol.ClipPayload.Text(sample))
        val opened = TempProtocol.openTempMessage(gk.kH2G, sessionId, TempProtocol.Role.HOST, sealedText.id, sealedText.blob)
        assertEquals(TempProtocol.ClipPayload.Text(sample), opened)
        // Wrong AAD role MUST fail.
        assertNull(TempProtocol.openTempMessage(gk.kH2G, sessionId, TempProtocol.Role.GUEST, sealedText.id, sealedText.blob))
    }

    @Test
    fun qr_parser_accepts_public_fields_and_rejects_embedded_credentials() {
        val pk = TempProtocol.bytesToBase64Url(ByteArray(32))
        val ok = """{"v":3,"server":"https://clip.example.edu/","pair_id":"0123456789abcdef0123456789abcdef","guest_pk":"$pk"}"""
        val parsed = TempProtocol.parseQrPayload(ok)
        assertNotNull(parsed)
        assertEquals("https://clip.example.edu", parsed!!.server)

        // Reject QR containing pair_token!
        val bad = """{"v":3,"server":"https://clip.example.edu","pair_id":"0123456789abcdef0123456789abcdef","guest_pk":"$pk","pair_token":"tp.secret"}"""
        assertNull(TempProtocol.parseQrPayload(bad))
    }

    @Test
    fun png_decoder_validation_rejects_corrupt_idat_even_with_valid_crc() {
        assertNotNull(TempProtocol.inspectImageBytes(validPng1x1))
        assertTrue(TempProtocol.verifyPngCrcAndZlib(validPng1x1))

        val corrupt = validPng1x1.copyOf()
        corrupt[44] = (corrupt[44].toInt() xor 0x55).toByte()
        val crc = CRC32()
        crc.update(corrupt, 37, 14)
        val crcBytes = ByteBuffer.allocate(4).putInt(crc.value.toInt()).array()
        System.arraycopy(crcBytes, 0, corrupt, 51, 4)

        assertFalse(TempProtocol.verifyPngCrcAndZlib(corrupt))
    }

    @Test
    fun canonical_base64url_32_enforces_zero_padding_bits() {
        assertTrue(TempProtocol.isValidCanonicalBase64Url32("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"))
        assertFalse(TempProtocol.isValidCanonicalBase64Url32("BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"))
        assertFalse(TempProtocol.isValidCanonicalBase64Url32("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="))
    }
}

class TempClipGuardTest {
    @Test
    fun suppresses_temp_copy_hash_and_allows_normal_clipboard_text() {
        TempClipGuard.clear()
        val tempHash = ClipboardIO.hashText("0042-temp-secret")
        val normalHash = ClipboardIO.hashText("normal-user-text")
        val t0 = 1_000_000L

        TempClipGuard.markTempCopy(tempHash, nowMs = t0, ttlMs = 120_000L)
        assertTrue(TempClipGuard.isSuppressed(tempHash, nowMs = t0 + 1_000L))
        assertTrue(TempClipGuard.isSuppressed(tempHash, nowMs = t0 + 119_999L))
        assertFalse(TempClipGuard.isSuppressed(tempHash, nowMs = t0 + 120_000L))
        assertFalse(TempClipGuard.isSuppressed(normalHash, nowMs = t0 + 1_000L))
    }
}
