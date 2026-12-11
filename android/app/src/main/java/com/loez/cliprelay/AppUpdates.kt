package com.loez.cliprelay

import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal enum class UpdateSource(val label: String) {
    HUB("下载站"),
    GITHUB("GitHub"),
}

internal data class SourceUpdate(
    val source: UpdateSource,
    val version: String,
    val url: String,
    val pageUrl: String,
    val notes: List<String> = emptyList(),
)

internal sealed interface SourceCheck {
    data class Available(val update: SourceUpdate) : SourceCheck
    data class UpToDate(val latestVersion: String?) : SourceCheck
    data class Failed(val reason: String) : SourceCheck
}

internal data class UpdateCheckReport(
    val hub: SourceCheck,
    val github: SourceCheck,
) {
    val hubUpdate: SourceUpdate? get() = (hub as? SourceCheck.Available)?.update
    val githubUpdate: SourceUpdate? get() = (github as? SourceCheck.Available)?.update
    val hasUpdate: Boolean get() = hubUpdate != null || githubUpdate != null
    val allFailed: Boolean get() = hub is SourceCheck.Failed && github is SourceCheck.Failed

    fun summaryLine(): String {
        val hubAvail = hubUpdate
        val ghAvail = githubUpdate
        return when {
            hubAvail != null && ghAvail != null ->
                "发现新版本（下载站 ${hubAvail.version} · GitHub ${ghAvail.version}），可任选渠道下载。"
            hubAvail != null && github is SourceCheck.UpToDate ->
                "下载站发现新版本 ${hubAvail.version}（GitHub 当前为 ${github.latestVersion ?: "最新版本"}）。"
            hubAvail != null ->
                "下载站发现新版本 ${hubAvail.version}（GitHub 暂不可达）。"
            ghAvail != null && hub is SourceCheck.UpToDate ->
                "GitHub 发现新版本 ${ghAvail.version}（下载站当前为 ${hub.latestVersion ?: "最新版本"}）。"
            ghAvail != null ->
                "GitHub 发现新版本 ${ghAvail.version}（下载站暂不可达）。"
            hub is SourceCheck.UpToDate && github is SourceCheck.UpToDate ->
                "已是最新版本（下载站与 GitHub 均已确认）。"
            hub is SourceCheck.UpToDate ->
                "已是最新版本（下载站已确认；GitHub 暂不可达）。"
            github is SourceCheck.UpToDate ->
                "已是最新版本（GitHub 已确认；下载站暂不可达）。"
            else ->
                "暂时无法检查更新（下载站与 GitHub 均连接失败），请检查网络后重试。"
        }
    }
}

internal object AppUpdates {
    const val GITHUB_RELEASES = "https://github.com/lioez/cliprelay/releases"
    const val RELEASES = GITHUB_RELEASES
    const val HUB_PAGE = "https://apps.lioez.top/?app=cliprelay"
    private const val GITHUB_LATEST_API = "https://api.github.com/repos/lioez/cliprelay/releases/latest"
    private const val HUB_UPDATES_API = "https://apps.lioez.top/api/updates"
    private val client = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
    private val versionPattern = Regex("v?(\\d+)\\.(\\d+)\\.(\\d+)(?:\\+(\\d+))?")

    suspend fun checkAll(
        currentVersion: String,
        currentBuild: Int,
        channel: String,
        arch: String = detectArch(),
    ): UpdateCheckReport = coroutineScope {
        val hubDeferred = async(Dispatchers.IO) {
            checkHub(currentVersion, currentBuild, channel, arch)
        }
        val githubDeferred = async(Dispatchers.IO) {
            checkGitHub(currentVersion)
        }
        UpdateCheckReport(
            hub = hubDeferred.await(),
            github = githubDeferred.await(),
        )
    }

    internal fun detectArch(abis: Array<String> = Build.SUPPORTED_ABIS): String {
        val primary = abis.firstOrNull()?.lowercase() ?: return "universal"
        return when (primary) {
            "arm64-v8a" -> "arm64"
            "x86_64" -> "x86_64"
            "armeabi-v7a" -> "armv7"
            else -> "universal"
        }
    }

    internal fun hubUpdateUrl(arch: String, channel: String, build: Int): String =
        "$HUB_UPDATES_API?software=cliprelay&platform=android&arch=$arch&channel=$channel&build=$build"

    private suspend fun checkHub(
        currentVersion: String,
        currentBuild: Int,
        channel: String,
        arch: String,
    ): SourceCheck = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(hubUpdateUrl(arch, channel, currentBuild))
                .header("Accept", "application/json")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext SourceCheck.Failed("下载站 HTTP ${response.code}")
                val body = response.body?.string() ?: return@withContext SourceCheck.Failed("下载站响应为空")
                parseHubResponse(body, currentVersion, currentBuild)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SourceCheck.Failed(e.message ?: "下载站连接失败")
        }
    }

    private suspend fun checkGitHub(currentVersion: String): SourceCheck = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(GITHUB_LATEST_API)
                .header("Accept", "application/vnd.github+json")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext SourceCheck.Failed("GitHub HTTP ${response.code}")
                val body = response.body?.string() ?: return@withContext SourceCheck.Failed("GitHub 响应为空")
                parseGitHubResponse(body, currentVersion)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SourceCheck.Failed(e.message ?: "GitHub 连接失败")
        }
    }

    internal fun parseHubResponse(body: String, currentVersion: String, currentBuild: Int): SourceCheck {
        val root = JSONObject(body)
        if (root.isNull("latest")) {
            return SourceCheck.UpToDate(null)
        }
        val latest = root.getJSONObject("latest")
        val version = latest.optString("version", "").trim()
        val buildNumber = latest.optInt("buildNumber", 0)
        val updateAvailable = root.optBoolean("updateAvailable", false) ||
            (buildNumber > currentBuild) ||
            (version.isNotEmpty() && isNewer(version, currentVersion))
        if (!updateAvailable) {
            return SourceCheck.UpToDate(version.ifEmpty { null })
        }
        val pageUrl = latest.optString("pageUrl", "").ifBlank { HUB_PAGE }
        val fileUrl = latest.optJSONObject("file")?.optString("url", "").orEmpty().ifBlank { pageUrl }
        val notesArray = latest.optJSONArray("notes")
        val notes = buildList {
            if (notesArray != null) {
                for (i in 0 until notesArray.length()) {
                    val note = notesArray.optString(i, "").trim()
                    if (note.isNotEmpty()) add(note)
                }
            }
        }
        return SourceCheck.Available(
            SourceUpdate(
                source = UpdateSource.HUB,
                version = version.ifEmpty { "build $buildNumber" },
                url = fileUrl,
                pageUrl = pageUrl,
                notes = notes,
            )
        )
    }

    internal fun parseGitHubResponse(body: String, currentVersion: String): SourceCheck {
        val root = JSONObject(body)
        val tag = root.getString("tag_name").trim()
        if (!isNewer(tag, currentVersion)) {
            return SourceCheck.UpToDate(tag)
        }
        val htmlUrl = root.optString("html_url", "").trim().ifBlank { "$GITHUB_RELEASES/tag/$tag" }
        return SourceCheck.Available(
            SourceUpdate(
                source = UpdateSource.GITHUB,
                version = tag,
                url = htmlUrl,
                pageUrl = htmlUrl,
            )
        )
    }

    internal fun isNewer(candidate: String, current: String): Boolean {
        val next = parseVersion(candidate) ?: return false
        val installed = parseVersion(current) ?: return false
        for (index in 0..2) {
            if (next.core[index] != installed.core[index]) return next.core[index] > installed.core[index]
        }
        if (next.build != null && installed.build != null) {
            return next.build > installed.build
        }
        return false
    }

    private data class ParsedVersion(val core: List<Int>, val build: Int?)

    private fun parseVersion(value: String): ParsedVersion? {
        val match = versionPattern.matchEntire(value.trim()) ?: return null
        val core = match.groupValues.subList(1, 4).map(String::toInt)
        val build = match.groupValues[4].takeIf { it.isNotEmpty() }?.toInt()
        return ParsedVersion(core, build)
    }
}
