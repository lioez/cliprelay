package com.loez.cliprelay

import android.content.Context
import org.json.JSONObject
import java.io.InputStream
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Only signed data. No executable code, paths, intents or URLs from extension packages. */
internal data class Plugin(
    val id: String, val title: String, val version: Int, val capability: String,
    val active: Int, val idle: Int, val days: Int, val protocol: String, val ports: Set<Int>
) {
    fun accepts(transport: String, port: Int) =
        (protocol == "all" || protocol == transport) && (ports.isEmpty() || port in ports)

    fun interval(interactive: Boolean, low: Boolean) = when {
        low -> maxOf(120, idle)
        interactive -> active
        else -> idle
    }

    companion object {
        private const val KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEiRu08GN9WKrU6V54weSjh9OmxLWT8KvRFLZSQpASIforuK67hjkT5qV/8WP41cFsd7VQ+gT1TM6MnNTunQfe5w=="
        const val LIMIT = 8192
        fun verify(bytes: ByteArray): Plugin {
            require(bytes.size in 1..LIMIT)
            val split = bytes.indexOf(10)
            require(split in 1..128)
            val decoder = Base64.getDecoder()
            val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decoder.decode(KEY)))
            val payload = bytes.copyOfRange(split + 1, bytes.size)
            require(Signature.getInstance("SHA256withECDSA").run {
                initVerify(pub)
                update(payload)
                verify(decoder.decode(bytes.copyOfRange(0, split)))
            })
            val obj = JSONObject(payload.decodeToString(throwOnInvalidSequence = true))
            require(obj.getInt("api") == 1 && obj.getString("capability") == "connections")
            val ports = obj.getJSONArray("ports")
            require(ports.length() <= 64)
            return Plugin(obj.getString("id"), obj.getString("title"), obj.getInt("version"),
                obj.getString("capability"), obj.getInt("activeSeconds"), obj.getInt("idleSeconds"),
                obj.getInt("days"), obj.getString("protocol"),
                (0 until ports.length()).map { ports.getInt(it) }.toSet()).also {
                require(it.id.matches(Regex("[a-z][a-z0-9-]{0,39}")) && it.version > 0)
                require(it.title.length in 1..32 && it.title.none(Char::isISOControl))
                require(it.active in 5..300 && it.idle in maxOf(30,it.active)..900 && it.days in 1..7)
                require(it.protocol in setOf("all","tcp","udp") && it.ports.all { port -> port in 1..65535 })
            }
        }
    }
}

internal class Plugins(private val context: Context) {
    private val prefs = context.getSharedPreferences("signed_plugins_v1", Context.MODE_PRIVATE)
    fun catalog() = context.assets.list("plugins").orEmpty().mapNotNull { name ->
        runCatching { context.assets.open("plugins/$name").use { read(it) } }.getOrNull()
    }
    fun read(input: InputStream): ByteArray {
        val buf = ByteArray(Plugin.LIMIT + 1)
        var n = 0
        while (n < buf.size) {
            val count = input.read(buf,n,buf.size-n)
            if (count < 0) break
            n += count
        }
        return buf.copyOf(n).also { Plugin.verify(it) }
    }
    fun installed() = prefs.all.values.mapNotNull {
        runCatching { Plugin.verify(Base64.getDecoder().decode(it as String)) }.getOrNull()
    }.sortedBy { it.id }
    fun install(raw: ByteArray) {
        val item = Plugin.verify(raw)
        require(installed().none { it.id == item.id && it.version >= item.version })
        require(prefs.contains(item.id) || prefs.all.size < 32)
        prefs.edit().putString(item.id, Base64.getEncoder().encodeToString(raw)).apply()
    }
    fun remove(item: Plugin) {
        prefs.edit().remove(item.id).apply()
    }
}
