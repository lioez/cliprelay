package com.loez.cliprelay

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** Private, bounded fault history. Call sites provide a fixed code, never an exception message. */
internal object FaultJournal {
    private const val LIMIT = 256 * 1024
    private var configStore: ConfigStore? = null
    private var directory: File? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS).followRedirects(false).build()
    private val jsonType = "application/json".toMediaType()
    private val faultPattern = Regex("[a-z0-9_]{1,64}")

    fun install(context: Context) {
        directory = File(context.noBackupFilesDir, "diagnostics")
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            record("uncaught_panic", fatal = true)
            if (old != null) old.uncaughtException(thread, error)
            else android.os.Process.killProcess(android.os.Process.myPid())
        }
        val store = ConfigStore(context)
        configStore = store
        scope.launch {
            val sent = HashSet<String>()
            var lastTarget: String? = null
            while (isActive) {
                val config = store.load()
                val target = endpoint(config)
                val tag = routingTag(config)
                if (lastTarget != tag) {
                    sent.clear()
                    lastTarget = tag
                }
                if (tag != null && RelayState.state.value.status == ConnStatus.CONNECTED && target != null) {
                    val existing = localLines(tag)
                    sent.retainAll(existing.toSet())
                    val batch = existing.asSequence().filterNot(sent::contains).take(32).toList()
                    if (batch.isNotEmpty()) {
                        val body = JSONObject().put("events", JSONArray(batch.map(::JSONObject))).toString()
                        val request = Request.Builder().url(target)
                            .header("Authorization", "Bearer ${config.token}")
                            .post(body.toRequestBody(jsonType)).build()
                        try {
                            http.newCall(request).execute().use {
                                if (it.isSuccessful) sent.addAll(batch)
                            }
                        } catch (_: java.io.IOException) {
                            // Keep the batch on disk until the relay is reachable.
                        }
                    }
                }
                delay(30_000)
            }
        }
    }

    @Synchronized
    fun record(code: String, status: Int? = null, fatal: Boolean = false) {
        val dir = directory ?: return
        if (!faultPattern.matches(code)) return
        val row = JSONObject()
            .put("time_ms", System.currentTimeMillis())
            .put("component", "android")
            .put("level", if (fatal) "ERROR" else "WARN")
            .put("version", BuildConfig.VERSION_NAME)
            .put("fault", code)
        if (status != null && status in 100..599) row.put("http_status", status)
        configStore?.load()?.let(::routingTag)?.let { row.put("_route", it) }
        val line = row.toString() + "\n"
        try {
            dir.mkdirs()
            val current = File(dir, "faults.jsonl")
            if (current.length() + line.length > LIMIT) {
                val previous = File(dir, "faults.previous.jsonl")
                previous.delete()
                if (!current.renameTo(previous)) return
            }
            current.appendText(line)
        } catch (_: java.io.IOException) {
            android.util.Log.w("ClipRelay", "无法写入故障日志")
        } catch (_: SecurityException) {
            android.util.Log.w("ClipRelay", "故障日志目录不可写")
        }
    }

    internal fun routingTag(config: AppConfig): String? {
        if (config.token.isBlank() || endpoint(config) == null) return null
        val bytes = (config.server + "\u0000" + config.token).encodeToByteArray()
        return java.util.Base64.getEncoder().encodeToString(
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        )
    }

    internal fun visibleLine(line: String, tag: String?): String? {
        val row = runCatching { JSONObject(line) }.getOrNull() ?: return null
        val route = row.remove("_route")
        if (tag != null && route != tag) return null
        return row.toString()
    }

    fun localLines(): List<String> = localLines(null)

    @Synchronized
    private fun localLines(tag: String?): List<String> {
        val dir = directory ?: return emptyList()
        return listOf("faults.previous.jsonl", "faults.jsonl").flatMap { name ->
            val file = File(dir, name)
            try {
                if (file.isFile) file.readLines().takeLast(2048).mapNotNull {
                    visibleLine(it, tag)
                } else emptyList()
            } catch (_: java.io.IOException) { emptyList() }
        }
    }

    fun describe(event: JSONObject, catalog: JSONObject, localName: String?): JSONObject {
        val source = event.optString("source", event.optString("component"))
        val platform = when (source) {
            "server" -> "中转服务器"
            "android" -> "Android"
            "desktop" -> "电脑"
            "macos_menubar" -> "Mac 菜单栏"
            else -> "未知设备"
        }
        val name = localName ?: event.optString("device", "")
        val help = catalog.optJSONArray("http_" + event.optInt("http_status"))
            ?: catalog.optJSONArray(event.optString("fault")) ?: catalog.getJSONArray("unknown")
        return event.put("device_label", if (name.isBlank()) platform else "$name · $platform")
            .put("summary", help.getString(0)).put("advice", help.getString(1))
    }

    suspend fun roomLines(config: AppConfig): List<String> = withContext(Dispatchers.IO) {
        val target = endpoint(config) ?: error("secure relay required")
        require(config.token.isNotBlank())
        val request = Request.Builder().url(target).header("Authorization", "Bearer ${config.token}").build()
        http.newCall(request).execute().use { response ->
            check(response.isSuccessful)
            val rows = JSONObject(checkNotNull(response.body).string()).getJSONArray("events")
            (0 until rows.length()).map { rows.getJSONObject(it).toString() }
        }
    }

    private fun endpoint(config: AppConfig): okhttp3.HttpUrl? {
        if (!config.server.startsWith("wss://")) return null
        val server = ("https://" + config.server.removePrefix("wss://")).toHttpUrlOrNull() ?: return null
        if (server.username.isNotEmpty() || server.password.isNotEmpty()) return null
        return server.newBuilder().encodedPath("/v2/diagnostics").query(null).fragment(null).build()
    }
}
