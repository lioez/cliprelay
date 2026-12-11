package com.loez.cliprelay

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.crypto.params.KeyParameter
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** base64(nonce) + base64(ciphertext||tag), exactly as the relay ships it. */
data class Blob(val n: String, val c: String)

/**
 * Byte-for-byte port of crates/protocol: Argon2id key derivation and
 * XChaCha20-Poly1305 sealing. Bouncy Castle 1.78 has no XChaCha20Poly1305
 * mode class, so the HChaCha20 subkey step is implemented here and the
 * resulting 12-byte nonce is fed to BC's RFC 7539 ChaCha20Poly1305 AEAD.
 */
object ClipCrypto {
    private const val ARGON_MEMORY_KIB = 64 * 1024
    private const val ARGON_ITERATIONS = 3
    private const val ARGON_LANES = 1
    private const val KEY_BYTES = 32
    private const val NONCE_BYTES = 24

    private val b64Encoder: Base64.Encoder = Base64.getEncoder()
    private val b64Decoder: Base64.Decoder = Base64.getDecoder()
    private val rng = SecureRandom()

    private val sigma = intArrayOf(0x61707865, 0x3320646e, 0x79622d32, 0x6b206574)

    fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            out.append("0123456789abcdef"[v ushr 4])
            out.append("0123456789abcdef"[v and 0x0f])
        }
        return out.toString()
    }

    fun unhex(text: String): ByteArray {
        val clean = text.trim()
        require(clean.length % 2 == 0) { "hex length must be even" }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = ((Character.digit(clean[i * 2], 16) shl 4) or Character.digit(clean[i * 2 + 1], 16)).toByte()
        }
        return out
    }

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    /** sha256(token) as 64 lowercase hex chars, used directly as the Argon2 salt. */
    fun tokenSalt(token: String): String = hex(sha256(token.toByteArray(StandardCharsets.UTF_8)))

    fun deriveKey(passphrase: String, token: String): ByteArray {
        val salt = tokenSalt(token).toByteArray(StandardCharsets.US_ASCII)
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withIterations(ARGON_ITERATIONS)
            .withMemoryAsKB(ARGON_MEMORY_KIB)
            .withParallelism(ARGON_LANES)
            .withSalt(salt)
            .build()
        val generator = Argon2BytesGenerator()
        generator.init(params)
        val key = ByteArray(KEY_BYTES)
        generator.generateBytes(passphrase.toByteArray(StandardCharsets.UTF_8), key)
        return key
    }

    fun randomNonce(): ByteArray = ByteArray(NONCE_BYTES).also { rng.nextBytes(it) }

    fun seal(key: ByteArray, plaintext: ByteArray, nonce: ByteArray = randomNonce()): Blob {
        require(nonce.size == NONCE_BYTES) { "nonce must be 24 bytes" }
        return Blob(b64(nonce), b64(sealRaw(key, nonce, plaintext)))
    }

    fun open(key: ByteArray, blob: Blob): ByteArray? {
        val nonce = try {
            b64Decoder.decode(blob.n)
        } catch (t: Throwable) {
            return null
        }
        val ciphertext = try {
            b64Decoder.decode(blob.c)
        } catch (t: Throwable) {
            return null
        }
        if (nonce.size != NONCE_BYTES || ciphertext.size < 16) return null
        return openRaw(key, nonce, ciphertext)
    }

    fun sealRaw(key: ByteArray, nonce: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(true, AEADParameters(KeyParameter(subkey(key, nonce)), 128, ietfNonce(nonce)))
        val out = ByteArray(cipher.getOutputSize(plaintext.size))
        var written = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
        written += cipher.doFinal(out, written)
        return out.copyOf(written)
    }

    fun openRaw(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray): ByteArray? {
        return try {
            val cipher = ChaCha20Poly1305()
            cipher.init(false, AEADParameters(KeyParameter(subkey(key, nonce)), 128, ietfNonce(nonce)))
            val out = ByteArray(cipher.getOutputSize(ciphertext.size))
            var written = cipher.processBytes(ciphertext, 0, ciphertext.size, out, 0)
            written += cipher.doFinal(out, written)
            out.copyOf(written)
        } catch (t: Throwable) {
            null
        }
    }

    private fun subkey(key: ByteArray, nonce: ByteArray): ByteArray {
        require(key.size == KEY_BYTES) { "key must be 32 bytes" }
        require(nonce.size == NONCE_BYTES) { "nonce must be 24 bytes" }
        return hchacha20(key, nonce.copyOfRange(0, 16))
    }

    private fun ietfNonce(nonce: ByteArray): ByteArray {
        val out = ByteArray(12)
        System.arraycopy(nonce, 16, out, 4, 8)
        return out
    }

    /** HChaCha20: ChaCha20 block function without the feed-forward, 16-byte nonce. */
    fun hchacha20(key: ByteArray, nonce16: ByteArray): ByteArray {
        require(key.size == 32) { "key must be 32 bytes" }
        require(nonce16.size == 16) { "nonce prefix must be 16 bytes" }
        val state = IntArray(16)
        System.arraycopy(sigma, 0, state, 0, 4)
        for (i in 0 until 8) state[4 + i] = le32(key, i * 4)
        for (i in 0 until 4) state[12 + i] = le32(nonce16, i * 4)
        for (round in 0 until 10) {
            quarterRound(state, 0, 4, 8, 12)
            quarterRound(state, 1, 5, 9, 13)
            quarterRound(state, 2, 6, 10, 14)
            quarterRound(state, 3, 7, 11, 15)
            quarterRound(state, 0, 5, 10, 15)
            quarterRound(state, 1, 6, 11, 12)
            quarterRound(state, 2, 7, 8, 13)
            quarterRound(state, 3, 4, 9, 14)
        }
        val out = ByteArray(32)
        for (i in 0 until 4) put32(out, i * 4, state[i])
        for (i in 0 until 4) put32(out, 16 + i * 4, state[12 + i])
        return out
    }

    private fun quarterRound(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
        s[a] += s[b]; s[d] = Integer.rotateLeft(s[d] xor s[a], 16)
        s[c] += s[d]; s[b] = Integer.rotateLeft(s[b] xor s[c], 12)
        s[a] += s[b]; s[d] = Integer.rotateLeft(s[d] xor s[a], 8)
        s[c] += s[d]; s[b] = Integer.rotateLeft(s[b] xor s[c], 7)
    }

    private fun le32(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xff) or
            ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16) or
            ((bytes[offset + 3].toInt() and 0xff) shl 24)
    }

    private fun put32(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value ushr 8).toByte()
        bytes[offset + 2] = (value ushr 16).toByte()
        bytes[offset + 3] = (value ushr 24).toByte()
    }

    fun b64(bytes: ByteArray): String = b64Encoder.encodeToString(bytes)

    fun unb64(text: String): ByteArray? = try {
        b64Decoder.decode(text)
    } catch (t: Throwable) {
        null
    }
}

sealed class ClipPayload {
    data class Text(val t: String) : ClipPayload()

    data class Image(val mime: String, val w: Int, val h: Int, val b64: String) : ClipPayload()

    fun preview(): String = when (this) {
        is Text -> t.replace("\n", " ⏎ ").take(40)
        is Image -> "图片 " + w + "x" + h
    }
}

/**
 * Encodes the plaintext exactly like serde_json on the desktop: UTF-8, only
 * quote/backslash/control characters escaped, CJK left as raw bytes.
 */
object PayloadCodec {
    fun encode(payload: ClipPayload): ByteArray {
        val json = when (payload) {
            is ClipPayload.Text -> "{\"k\":\"text\",\"t\":\"" + escape(payload.t) + "\"}"
            is ClipPayload.Image -> "{\"k\":\"image\",\"mime\":\"" + escape(payload.mime) +
                "\",\"w\":" + payload.w + ",\"h\":" + payload.h + ",\"b64\":\"" + payload.b64 + "\"}"
        }
        return json.toByteArray(StandardCharsets.UTF_8)
    }

    fun decode(bytes: ByteArray): ClipPayload? {
        return try {
            val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
            when (json.optString("k")) {
                "text" -> ClipPayload.Text(json.getString("t"))
                "image" -> ClipPayload.Image(
                    json.optString("mime", "image/png"),
                    json.optInt("w", 0),
                    json.optInt("h", 0),
                    json.getString("b64")
                )
                else -> null
            }
        } catch (t: Throwable) {
            null
        }
    }

    fun escape(text: String): String {
        val out = StringBuilder(text.length + 16)
        for (ch in text) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (ch < ' ') {
                    out.append("\\u")
                    val v = ch.code
                    out.append("0123456789abcdef"[v ushr 12 and 0xf])
                    out.append("0123456789abcdef"[v ushr 8 and 0xf])
                    out.append("0123456789abcdef"[v ushr 4 and 0xf])
                    out.append("0123456789abcdef"[v and 0xf])
                } else {
                    out.append(ch)
                }
            }
        }
        return out.toString()
    }
}
