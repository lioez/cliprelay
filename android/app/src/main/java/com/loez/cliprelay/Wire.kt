package com.loez.cliprelay

import org.json.JSONObject
import java.security.SecureRandom

data class WireBlob(val n: String, val c: String)

data class IncomingFrame(
    val type: String,
    val id: String,
    val ts: Long,
    val device: String?,
    val seq: Long?,
    val blob: WireBlob?,
    val error: String?,
    val event: String? = null
)

/** Frame construction and parsing for protocol v1. */
object Wire {
    private val rng = SecureRandom()

    fun nowMs(): Long = System.currentTimeMillis()

    fun randomId(): String {
        val bytes = ByteArray(16)
        rng.nextBytes(bytes)
        return ClipCrypto.hex(bytes)
    }

    fun pushFrame(device: String, blob: Blob): String {
        return "{\"v\":1,\"type\":\"push\",\"id\":\"" + randomId() +
            "\",\"ts\":" + nowMs() +
            ",\"device\":\"" + PayloadCodec.escape(device) +
            "\",\"blob\":{\"n\":\"" + blob.n +
            "\",\"c\":\"" + blob.c + "\"}}"
    }

    fun pongFrame(): String =
        """{"v":1,"type":"pong","id":"${randomId()}","ts":${nowMs()}}"""

    fun parse(text: String): IncomingFrame? {
        return try {
            val json = JSONObject(text)
            val type = json.optString("type")
            if (type.isEmpty()) return null
            val blobJson = json.optJSONObject("blob")
            IncomingFrame(
                type = type,
                id = json.optString("id"),
                ts = json.optLong("ts", 0L),
                device = if (json.has("device")) json.optString("device") else null,
                seq = if (json.has("seq")) json.optLong("seq") else null,
                blob = if (blobJson == null) null else WireBlob(
                    blobJson.optString("n"),
                    blobJson.optString("c")
                ),
                error = if (json.has("error")) json.optString("error") else null,
                event = if (json.has("event")) json.optString("event") else null
            )
        } catch (t: Throwable) {
            null
        }
    }
}
