package com.loez.cliprelay

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal object AppUpdates {
    const val RELEASES = "https://github.com/lioez/cliprelay/releases"
    private const val LATEST_API = "https://api.github.com/repos/lioez/cliprelay/releases/latest"
    private val client = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
    private val versionPattern = Regex("v?(\\d+)\\.(\\d+)\\.(\\d+)")

    suspend fun latestDownload(current: String): String? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(LATEST_API)
            .header("Accept", "application/vnd.github+json")
            .build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "GitHub HTTP ${response.code}" }
            val tag = JSONObject(checkNotNull(response.body).string()).getString("tag_name")
            if (isNewer(tag, current)) "$RELEASES/tag/$tag" else null
        }
    }

    internal fun isNewer(candidate: String, current: String): Boolean {
        val next = versionParts(candidate)
        val installed = versionParts(current)
        for (index in next.indices) {
            if (next[index] != installed[index]) return next[index] > installed[index]
        }
        return false
    }

    private fun versionParts(value: String): List<Int> =
        requireNotNull(versionPattern.matchEntire(value)).groupValues.drop(1).map(String::toInt)
}
