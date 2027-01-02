package com.loez.cliprelay

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Inflater

/**
 * ClipRelay v3 temporary-session protocol & E2E crypto (M3-1).
 *
 * Byte-for-byte compatible with:
 * - docs/protocol.md §13
 * - crates/protocol/src/lib.rs (`temp_v3_aad`, `seal_with_aad`, `open_with_aad`)
 * - web/temp/src/protocol/v3.ts
 *
 * Uses audited BouncyCastle 1.78 primitives exclusively; zero hand-rolled crypto.
 */
object TempProtocol {
    const val VERSION = 3
    const val MAX_PLAINTEXT_BYTES = 2 * 1024 * 1024
    const val MAX_SEALED_WIRE_BYTES = 8 * 1024 * 1024
    const val MAX_IMAGE_DIMENSION = 16384
    const val MAX_IMAGE_PIXELS = 40_000_000L

    private val LOWER_HEX_32 = Regex("^[0-9a-f]{32}$")
    private val CANONICAL_B64URL_32 = Regex("^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$")
    private val B64_STD = Regex("^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$")
    private val ALLOWED_IMAGE_MIMES = setOf("image/png", "image/jpeg", "image/webp")
    private val rng = SecureRandom()
    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()
    private val urlDecoder = Base64.getUrlDecoder()

    enum class Preset(val wire: String, val label: String, val defaultMinutes: Int) {
        CUSTOM("custom", "自定义", 30),
        CLASS("class", "机房上课", 90),
        QUICK("quick", "快捷互传", 10);

        companion object {
            fun fromWire(raw: String?): Preset = when (raw) {
                "class" -> CLASS
                "quick" -> QUICK
                else -> CUSTOM
            }
        }
    }

    enum class Role(val wire: String) {
        HOST("host"),
        GUEST("guest");

        fun peer(): Role = if (this == HOST) GUEST else HOST
    }

    data class KeyPair(val privateKey: ByteArray, val publicKey: ByteArray) {
        fun wipe() {
            privateKey.fill(0)
        }
    }

    data class DerivedKeys(
        val kH2G: ByteArray,
        val kG2H: ByteArray,
        val kConfirm: ByteArray,
        val sas: String,
        val th: ByteArray,
    ) {
        fun wipe() {
            kH2G.fill(0)
            kG2H.fill(0)
            kConfirm.fill(0)
        }
    }

    data class QrInvite(
        val server: String,
        val pairId: String,
        val guestPk: String,
    )

    data class ImageInfo(val mime: String, val width: Int, val height: Int)

    sealed class ClipPayload {
        data class Text(val text: String) : ClipPayload()
        data class Image(
            val mime: String,
            val width: Int,
            val height: Int,
            val b64: String,
        ) : ClipPayload()
    }

    data class SealedMessage(val id: String, val blob: Blob)

    fun randomIdHex(): String {
        val bytes = ByteArray(16)
        rng.nextBytes(bytes)
        return ClipCrypto.hex(bytes)
    }

    fun isValidLowerHex32(s: String?): Boolean = s != null && LOWER_HEX_32.matches(s)

    fun isValidCanonicalBase64Url32(s: String?): Boolean = s != null && CANONICAL_B64URL_32.matches(s)

    fun bytesToBase64Url(bytes: ByteArray): String = urlEncoder.encodeToString(bytes)

    fun parseCanonicalBase64Url32(s: String?, label: String = "value"): ByteArray {
        require(isValidCanonicalBase64Url32(s)) { "invalid canonical 32-byte base64url $label" }
        val decoded = urlDecoder.decode(s)
        require(decoded.size == 32) { "decoded $label must be 32 bytes" }
        return decoded
    }

    fun normalizeOrigin(raw: String): String {
        val uri = URI(raw.trim())
        val scheme = uri.scheme?.lowercase() ?: throw IllegalArgumentException("missing scheme")
        require(scheme == "https" || scheme == "http") { "unsupported scheme: $scheme" }
        val host = uri.host?.lowercase() ?: throw IllegalArgumentException("missing host")
        val authorityHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        val port = if (uri.port != -1 &&
            !((scheme == "https" && uri.port == 443) || (scheme == "http" && uri.port == 80))
        ) ":${uri.port}" else ""
        return "$scheme://$authorityHost$port"
    }

    fun normalizeShortCode(raw: String): String = raw.replace(Regex("[\\s-]"), "")

    fun parseQrPayload(raw: String): QrInvite? = runCatching {
        val obj = JSONObject(raw.trim())
        if (obj.optInt("v", 0) != VERSION) return null
        // Reject any credential accidentally embedded in QR JSON.
        if (obj.has("pair_token") || obj.has("token") || obj.has("host_token") || obj.has("guest_token")) {
            return null
        }
        val server = normalizeOrigin(obj.getString("server"))
        val pairId = obj.getString("pair_id")
        val guestPk = obj.getString("guest_pk")
        if (!isValidLowerHex32(pairId) || !isValidCanonicalBase64Url32(guestPk)) return null
        QrInvite(server, pairId, guestPk)
    }.getOrNull()

    fun generateKeyPair(): KeyPair {
        val priv = X25519PrivateKeyParameters(rng)
        val pub = priv.generatePublicKey()
        return KeyPair(priv.encoded, pub.encoded)
    }

    private fun lp(out: ByteArrayOutputStream, data: ByteArray) {
        out.write(ByteBuffer.allocate(4).putInt(data.size).array())
        out.write(data)
    }

    fun computeTranscriptHash(
        serverOrigin: String,
        pairId: String,
        hostPk: ByteArray,
        guestPk: ByteArray,
        preset: Preset,
        expiresAt: Long,
    ): ByteArray {
        require(hostPk.size == 32 && guestPk.size == 32)
        val out = ByteArrayOutputStream()
        out.write("cliprelay-temp-v3-transcript".toByteArray(StandardCharsets.UTF_8))
        lp(out, normalizeOrigin(serverOrigin).toByteArray(StandardCharsets.UTF_8))
        lp(out, pairId.toByteArray(StandardCharsets.UTF_8))
        lp(out, hostPk)
        lp(out, guestPk)
        lp(out, preset.wire.toByteArray(StandardCharsets.UTF_8))
        out.write(ByteBuffer.allocate(8).putLong(expiresAt).array())
        return MessageDigest.getInstance("SHA-256").digest(out.toByteArray())
    }

    private fun hkdfExpand(ikm: ByteArray, salt: ByteArray, info: String, len: Int): ByteArray {
        val gen = HKDFBytesGenerator(SHA256Digest())
        gen.init(HKDFParameters(ikm, salt, info.toByteArray(StandardCharsets.UTF_8)))
        val out = ByteArray(len)
        gen.generateBytes(out, 0, len)
        return out
    }

    fun deriveKeys(myPrivateKey: ByteArray, peerPublicKey: ByteArray, th: ByteArray): DerivedKeys {
        val agreement = X25519Agreement()
        agreement.init(X25519PrivateKeyParameters(myPrivateKey, 0))
        val ss = ByteArray(agreement.agreementSize)
        agreement.calculateAgreement(X25519PublicKeyParameters(peerPublicKey, 0), ss, 0)
        try {
            val kH2G = hkdfExpand(ss, th, "cliprelay-temp-v3-h2g", 32)
            val kG2H = hkdfExpand(ss, th, "cliprelay-temp-v3-g2h", 32)
            val kConfirm = hkdfExpand(ss, th, "cliprelay-temp-v3-confirm", 32)
            val sasBytes = hkdfExpand(ss, th, "cliprelay-temp-v3-sas", 4)
            val sasInt = (ByteBuffer.wrap(sasBytes).int.toLong() and 0xffffffffL) % 10000L
            return DerivedKeys(
                kH2G = kH2G,
                kG2H = kG2H,
                kConfirm = kConfirm,
                sas = sasInt.toString().padStart(4, '0'),
                th = th,
            )
        } finally {
            ss.fill(0)
        }
    }

    fun computeConfirmTag(kConfirm: ByteArray, role: Role, th: ByteArray): ByteArray {
        val mac = HMac(SHA256Digest())
        mac.init(KeyParameter(kConfirm))
        val roleBytes = role.wire.toByteArray(StandardCharsets.UTF_8)
        mac.update(roleBytes, 0, roleBytes.size)
        mac.update(th, 0, th.size)
        val out = ByteArray(32)
        mac.doFinal(out, 0)
        return out
    }

    fun verifyConfirmTag(kConfirm: ByteArray, role: Role, th: ByteArray, tag: ByteArray): Boolean {
        val expected = computeConfirmTag(kConfirm, role, th)
        return MessageDigest.isEqual(expected, tag)
    }

    fun tempV3Aad(sessionId: String, role: Role, msgId: String): ByteArray {
        return "$sessionId:${role.wire}:$msgId".toByteArray(StandardCharsets.UTF_8)
    }

    fun sealTempMessage(
        directionalKey: ByteArray,
        sessionId: String,
        senderRole: Role,
        payload: ClipPayload,
        msgId: String = randomIdHex(),
    ): SealedMessage {
        require(isValidLowerHex32(sessionId) && isValidLowerHex32(msgId))
        val json = when (payload) {
            is ClipPayload.Text -> JSONObject().put("k", "text").put("t", payload.text)
            is ClipPayload.Image -> JSONObject()
                .put("k", "image")
                .put("mime", payload.mime)
                .put("w", payload.width)
                .put("h", payload.height)
                .put("b64", payload.b64)
        }
        val plain = json.toString().toByteArray(StandardCharsets.UTF_8)
        require(plain.size <= MAX_PLAINTEXT_BYTES) { "payload exceeds 2 MiB limit" }
        val aad = tempV3Aad(sessionId, senderRole, msgId)
        val blob = ClipCrypto.sealWithAad(directionalKey, plain, aad)
        require(blob.n.length + blob.c.length <= MAX_SEALED_WIRE_BYTES) { "sealed blob exceeds 8 MiB limit" }
        return SealedMessage(msgId, blob)
    }

    fun openTempMessage(
        directionalKey: ByteArray,
        sessionId: String,
        senderRole: Role,
        msgId: String,
        blob: Blob,
    ): ClipPayload? {
        if (!isValidLowerHex32(sessionId) || !isValidLowerHex32(msgId)) return null
        if (blob.n.length + blob.c.length == 0 || blob.n.length + blob.c.length > MAX_SEALED_WIRE_BYTES) {
            return null
        }
        if (!B64_STD.matches(blob.n) || !B64_STD.matches(blob.c)) return null
        val aad = tempV3Aad(sessionId, senderRole, msgId)
        val plain = ClipCrypto.openWithAad(directionalKey, blob, aad) ?: return null
        if (plain.size > MAX_PLAINTEXT_BYTES) return null
        return runCatching {
            val obj = JSONObject(String(plain, StandardCharsets.UTF_8))
            when (obj.optString("k")) {
                "text" -> {
                    val text = obj.get("t") as? String ?: return null
                    ClipPayload.Text(text)
                }
                "image" -> {
                    val mime = obj.optString("mime")
                    if (mime !in ALLOWED_IMAGE_MIMES) return null
                    val w = obj.optInt("w", 0)
                    val h = obj.optInt("h", 0)
                    val b64 = obj.optString("b64")
                    if (w <= 0 || h <= 0 || w > MAX_IMAGE_DIMENSION || h > MAX_IMAGE_DIMENSION) return null
                    if (w.toLong() * h.toLong() > MAX_IMAGE_PIXELS) return null
                    if (b64.isEmpty() || b64.length > MAX_PLAINTEXT_BYTES || !B64_STD.matches(b64)) return null
                    val raw = ClipCrypto.unb64(b64) ?: return null
                    val info = inspectImageBytes(raw) ?: return null
                    if (info.mime != mime || info.width != w || info.height != h) return null
                    if (info.mime == "image/png" && !verifyPngCrcAndZlib(raw)) return null
                    ClipPayload.Image(info.mime, info.width, info.height, b64)
                }
                else -> null
            }
        }.getOrNull()
    }

    private fun readAscii4(bytes: ByteArray, offset: Int): String =
        String(bytes, offset, 4, StandardCharsets.US_ASCII)

    private fun u32Be(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xff) shl 24) or
            ((bytes[offset + 1].toLong() and 0xff) shl 16) or
            ((bytes[offset + 2].toLong() and 0xff) shl 8) or
            (bytes[offset + 3].toLong() and 0xff)

    private fun u16Be(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

    private fun u16Le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    private fun u32Le(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xff) or
            ((bytes[offset + 1].toLong() and 0xff) shl 8) or
            ((bytes[offset + 2].toLong() and 0xff) shl 16) or
            ((bytes[offset + 3].toLong() and 0xff) shl 24)

    fun inspectImageBytes(bytes: ByteArray): ImageInfo? {
        if (bytes.isEmpty() || bytes.size > MAX_PLAINTEXT_BYTES) return null
        val info = parsePng(bytes) ?: parseJpeg(bytes) ?: parseWebp(bytes) ?: return null
        if (info.width <= 0 || info.height <= 0 ||
            info.width > MAX_IMAGE_DIMENSION || info.height > MAX_IMAGE_DIMENSION ||
            info.width.toLong() * info.height.toLong() > MAX_IMAGE_PIXELS
        ) return null
        return info
    }

    private fun parsePng(bytes: ByteArray): ImageInfo? {
        if (bytes.size < 33) return null
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        for (i in sig.indices) if (bytes[i] != sig[i]) return null
        if (u32Be(bytes, 8) != 13L || readAscii4(bytes, 12) != "IHDR") return null
        val w = u32Be(bytes, 16).toInt()
        val h = u32Be(bytes, 20).toInt()
        if (w <= 0 || h <= 0) return null
        var offset = 8
        var sawIdat = false
        var sawIend = false
        while (offset + 12 <= bytes.size) {
            val len = u32Be(bytes, offset).toInt()
            if (len < 0) return null
            val type = readAscii4(bytes, offset + 4)
            val next = offset.toLong() + 12L + len.toLong()
            if (next > bytes.size.toLong()) return null
            if (type == "IDAT") sawIdat = true
            if (type == "IEND") {
                if (len != 0) return null
                sawIend = true
                break
            }
            offset = next.toInt()
        }
        return if (sawIdat && sawIend) ImageInfo("image/png", w, h) else null
    }

    fun verifyPngCrcAndZlib(bytes: ByteArray): Boolean {
        val crc = CRC32()
        val idat = ByteArrayOutputStream()
        var offset = 8
        while (offset + 12 <= bytes.size) {
            val len = u32Be(bytes, offset).toInt()
            if (len < 0) return false
            val type = readAscii4(bytes, offset + 4)
            val next = offset + 12 + len
            if (next > bytes.size) return false
            val stored = u32Be(bytes, offset + 8 + len)
            crc.reset()
            crc.update(bytes, offset + 4, 4 + len)
            if (crc.value != stored) return false
            if (type == "IDAT") {
                if (idat.size() + len > MAX_PLAINTEXT_BYTES) return false
                idat.write(bytes, offset + 8, len)
            }
            if (type == "IEND") break
            offset = next
        }
        if (idat.size() == 0) return false
        val inflater = Inflater()
        return try {
            inflater.setInput(idat.toByteArray())
            val buf = ByteArray(8192)
            var total = 0
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) return false
                total += n
                if (total > 64 * 1024 * 1024) return false
            }
            total > 0
        } catch (_: Throwable) {
            false
        } finally {
            inflater.end()
        }
    }

    private fun parseJpeg(bytes: ByteArray): ImageInfo? {
        if (bytes.size < 4 || (bytes[0].toInt() and 0xff) != 0xff || (bytes[1].toInt() and 0xff) != 0xd8) return null
        var offset = 2
        while (offset + 1 < bytes.size) {
            if ((bytes[offset].toInt() and 0xff) != 0xff) return null
            while (offset < bytes.size && (bytes[offset].toInt() and 0xff) == 0xff) offset++
            if (offset >= bytes.size) return null
            val marker = bytes[offset++].toInt() and 0xff
            if (marker == 0x00 || marker == 0xd8) return null
            if (marker == 0xd9 || marker == 0xda) break
            if (marker == 0x01 || marker in 0xd0..0xd7) continue
            if (offset + 2 > bytes.size) return null
            val segLen = u16Be(bytes, offset)
            if (segLen < 2 || offset + segLen > bytes.size) return null
            if (marker in listOf(0xc0, 0xc1, 0xc2, 0xc3, 0xc5, 0xc6, 0xc7, 0xc9, 0xca, 0xcb, 0xcd, 0xce, 0xcf)) {
                if (segLen < 8) return null
                val h = u16Be(bytes, offset + 3)
                val w = u16Be(bytes, offset + 5)
                return if (w > 0 && h > 0) ImageInfo("image/jpeg", w, h) else null
            }
            offset += segLen
        }
        return null
    }

    private fun parseWebp(bytes: ByteArray): ImageInfo? {
        if (bytes.size < 21) return null
        if (readAscii4(bytes, 0) != "RIFF" || readAscii4(bytes, 8) != "WEBP") return null
        val riffSize = u32Le(bytes, 4)
        if (riffSize < 12 || riffSize + 8 > bytes.size) return null
        val tag = readAscii4(bytes, 12)
        val chunkSize = u32Le(bytes, 16)
        if (20 + chunkSize > bytes.size) return null
        return when (tag) {
            "VP8X" -> if (chunkSize >= 10 && bytes.size >= 30) {
                val w = 1 + ((bytes[24].toInt() and 0xff) or ((bytes[25].toInt() and 0xff) shl 8) or ((bytes[26].toInt() and 0xff) shl 16))
                val h = 1 + ((bytes[27].toInt() and 0xff) or ((bytes[28].toInt() and 0xff) shl 8) or ((bytes[29].toInt() and 0xff) shl 16))
                if (w > 0 && h > 0) ImageInfo("image/webp", w, h) else null
            } else null
            "VP8 " -> if (chunkSize >= 10 && bytes.size >= 30 &&
                (bytes[23].toInt() and 0xff) == 0x9d &&
                (bytes[24].toInt() and 0xff) == 0x01 &&
                (bytes[25].toInt() and 0xff) == 0x2a
            ) {
                val w = u16Le(bytes, 26) and 0x3fff
                val h = u16Le(bytes, 28) and 0x3fff
                if (w > 0 && h > 0) ImageInfo("image/webp", w, h) else null
            } else null
            "VP8L" -> if (chunkSize >= 5 && bytes.size >= 25 && (bytes[20].toInt() and 0xff) == 0x2f) {
                val bits = u32Le(bytes, 21)
                val w = ((bits and 0x3fff) + 1).toInt()
                val h = (((bits ushr 14) and 0x3fff) + 1).toInt()
                if (w > 0 && h > 0) ImageInfo("image/webp", w, h) else null
            } else null
            else -> null
        }
    }
}
