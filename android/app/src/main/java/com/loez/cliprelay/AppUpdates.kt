package com.loez.cliprelay

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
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
    val apkUrl: String? = null,
    val sha256: String? = null,
)

internal data class DownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
) {
    val fraction: Float?
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null
}

internal sealed interface InstallLaunchResult {
    data object Launched : InstallLaunchResult
    data object NeedPermission : InstallLaunchResult
    data class Failed(val reason: String) : InstallLaunchResult
}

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
    val latestVersion: String? get() = hubUpdate?.version ?: githubUpdate?.version
    val preferredInAppUpdate: SourceUpdate?
        get() = hubUpdate?.takeIf { !it.apkUrl.isNullOrBlank() }
            ?: githubUpdate?.takeIf { !it.apkUrl.isNullOrBlank() }
    val announcementNotes: List<String>
        get() = hubUpdate?.notes?.takeIf { it.isNotEmpty() }
            ?: githubUpdate?.notes.orEmpty()

    fun shouldNotify(ignoredVersion: String): Boolean {
        val next = latestVersion ?: return false
        return next.isNotBlank() && next != ignoredVersion.trim()
    }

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
    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.MINUTES)
        .followRedirects(true)
        .build()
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
        val fileObj = latest.optJSONObject("file")
        val rawFileUrl = fileObj?.optString("url", "").orEmpty().trim()
        val fileUrl = rawFileUrl.ifBlank { pageUrl }
        val apkUrl = rawFileUrl.takeIf { it.isNotEmpty() }
        val sha256 = fileObj?.optString("sha256", "").orEmpty().trim().lowercase().takeIf { it.length == 64 }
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
                apkUrl = apkUrl,
                sha256 = sha256,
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
        var apkUrl: String? = null
        var sha256: String? = null
        val assets = root.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "").trim()
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                val dl = asset.optString("browser_download_url", "").trim()
                if (dl.isEmpty()) continue
                val digest = asset.optString("digest", "").trim().removePrefix("sha256:").lowercase()
                apkUrl = dl
                sha256 = digest.takeIf { it.length == 64 }
                if (name.contains("release", ignoreCase = true)) break
            }
        }
        val bodyNotes = root.optString("body", "")
            .lineSequence()
            .map { it.trim().removePrefix("- ").removePrefix("* ").removePrefix("• ").trim() }
            .filter { it.isNotEmpty() && !it.startsWith("同步上架下载站") && !it.startsWith("http") }
            .take(8)
            .toList()
        return SourceCheck.Available(
            SourceUpdate(
                source = UpdateSource.GITHUB,
                version = tag,
                url = apkUrl ?: htmlUrl,
                pageUrl = htmlUrl,
                notes = bodyNotes,
                apkUrl = apkUrl,
                sha256 = sha256,
            )
        )
    }

    suspend fun downloadApk(
        context: Context,
        update: SourceUpdate,
        onProgress: (DownloadProgress) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        val downloadUrl = update.apkUrl ?: return@withContext Result.failure(
            IllegalStateException("该渠道未提供可直接下载的 APK 链接")
        )
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val partFile = File(updatesDir, "cliprelay-update.apk.part")
        val targetFile = File(updatesDir, "cliprelay-update.apk")
        try {
            if (partFile.exists()) partFile.delete()
            val request = Request.Builder().url(downloadUrl).build()
            downloadClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("下载失败（HTTP ${response.code}）"))
                }
                val body = response.body ?: return@withContext Result.failure(
                    IllegalStateException("服务器返回空安装包")
                )
                val total = body.contentLength()
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var lastReportAt = 0L
                onProgress(DownloadProgress(0L, total))
                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportAt >= 120L || (total > 0L && downloaded >= total)) {
                                lastReportAt = now
                                onProgress(DownloadProgress(downloaded, total))
                            }
                        }
                        output.flush()
                    }
                }
                if (downloaded <= 0L) {
                    partFile.delete()
                    return@withContext Result.failure(IllegalStateException("下载的安装包为空"))
                }
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                val expectedSha = update.sha256
                if (!expectedSha.isNullOrBlank() && !actualSha.equals(expectedSha, ignoreCase = true)) {
                    partFile.delete()
                    return@withContext Result.failure(IllegalStateException("安装包校验失败（SHA-256 不一致）"))
                }
                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }
                Result.success(targetFile)
            }
        } catch (e: CancellationException) {
            partFile.delete()
            throw e
        } catch (e: Exception) {
            partFile.delete()
            Result.failure(IllegalStateException(e.message ?: "下载安装包失败"))
        }
    }

    fun launchInstaller(context: Context, apkFile: File): InstallLaunchResult {
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            return InstallLaunchResult.Failed("安装包不存在，请重新下载")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            return InstallLaunchResult.NeedPermission
        }
        return try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            InstallLaunchResult.Launched
        } catch (t: Throwable) {
            InstallLaunchResult.Failed(t.message ?: "无法调起系统安装器")
        }
    }

    fun openUnknownSourcesSettings(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Throwable) {
        }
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
