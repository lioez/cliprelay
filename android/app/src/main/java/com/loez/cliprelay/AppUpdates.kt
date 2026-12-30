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
import kotlinx.coroutines.launch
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

internal data class UpdateDownloadState(
    val activeSource: UpdateSource? = null,
    val version: String? = null,
    val progress: DownloadProgress? = null,
    val downloadedApk: File? = null,
    val error: String? = null,
) {
    val isDownloading: Boolean get() = activeSource != null
}

/**
 * Process-scoped APK downloader so swiping the app to background or closing the dialog
 * never cancels an in-flight update download.
 */
internal object UpdateDownloader {
    private val scope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
    )
    private val _state = kotlinx.coroutines.flow.MutableStateFlow(UpdateDownloadState())
    val state: kotlinx.coroutines.flow.StateFlow<UpdateDownloadState> = _state

    @Volatile
    private var job: kotlinx.coroutines.Job? = null

    fun start(
        context: Context,
        update: SourceUpdate,
        onDownloaded: (File) -> Unit = {},
    ) {
        if (job?.isActive == true) return
        val appContext = context.applicationContext
        _state.value = UpdateDownloadState(
            activeSource = update.source,
            version = update.version,
            progress = DownloadProgress(0L, -1L),
            downloadedApk = null,
            error = null,
        )
        job = scope.launch {
            val res = AppUpdates.downloadApk(appContext, update) { p ->
                _state.value = _state.value.copy(progress = p)
            }
            res.onSuccess { file ->
                _state.value = UpdateDownloadState(
                    activeSource = null,
                    version = update.version,
                    progress = null,
                    downloadedApk = file,
                    error = null,
                )
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    onDownloaded(file)
                }
            }.onFailure { err ->
                _state.value = UpdateDownloadState(
                    activeSource = null,
                    version = update.version,
                    progress = null,
                    downloadedApk = null,
                    error = err.message ?: "下载失败，请稍后重试或改用另一个渠道。",
                )
            }
        }
    }

    fun clearError() {
        if (_state.value.error != null) {
            _state.value = _state.value.copy(error = null)
        }
    }
}

internal data class ChangelogEntry(
    val version: String,
    val date: String,
    val notes: List<String>,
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
    private const val HUB_CATALOG_API = "https://apps.lioez.top/api/catalog"
    private val client = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.MINUTES)
        .followRedirects(true)
        .build()
    private val versionPattern = Regex("v?(\\d+)\\.(\\d+)\\.(\\d+)(?:-beta\\.(\\d+))?(?:\\+(\\d+))?")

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

    val builtinChangelog: List<ChangelogEntry> = listOf(
        ChangelogEntry(
            version = "v0.2.15",
            date = "2026-12-14",
            notes = listOf(
                "修复 Android 端接收图片无法写入系统剪贴板的问题。",
                "修复手机收到图片后偶发重复回发的问题。",
                "优化复制图片的后台读取与解码流程，减少卡顿和漏同步。",
                "优化「一键检测」与页面并排按钮排版，适配窄屏、大字体和手写字体。",
            )
        ),
        ChangelogEntry(
            version = "v0.2.14",
            date = "2026-12-14",
            notes = listOf(
                "更新公告改为每次回到前台自动提醒（未忽略当前版本时），不再需要重启应用才弹出。",
                "软件内快速更新升级为后台不中断下载，切到后台或关闭弹窗仍会继续下载校验。",
                "优化更新公告与更新日志的编号悬挂缩进排版，修复下载站按钮折行并补充 USB 增强重激活提示。",
            )
        ),
        ChangelogEntry(
            version = "v0.2.13",
            date = "2026-12-14",
            notes = listOf(
                "重构「房间与设备」页面并修复退出房间按钮每隔几秒闪灰的问题，新增管理员解散提示。",
                "房间设备列表支持显示加入时间、设备 IP 及中文归属地（需中转服务器升级至 v0.2.13）。",
                "USB 文字增强通知现支持通知中心一键清除，清除后增强功能继续生效。",
                "关于与更新页新增二级「更新日志」页面，按时间倒序展示历次更新内容。",
            )
        ),
        ChangelogEntry(
            version = "v0.2.12",
            date = "2026-12-14",
            notes = listOf(
                "新增启动自动更新公告：发现新版本时自动弹窗提醒，支持一键忽略当前版本。",
                "更新弹窗同时提供软件内快速下载安装、去下载站下载和 GitHub 下载三种方式。",
                "macOS 端同步支持启动静默检查更新，并在同步概览顶部展示更新公告卡片。",
            )
        ),
        ChangelogEntry(
            version = "v0.2.11",
            date = "2026-12-14",
            notes = listOf(
                "简化 Android 设置页并新增一键检测与预估同步率（最高 99%），支持应用内直接下载校验并安装更新。",
                "修复手机重启后常驻通知卡在「正在启动…」的问题，无障碍绑定且同步连接后自动撤掉常驻通知。",
                "新增息屏 2 分钟连接休眠与轮询降频省电优化，并开启 R8 压缩使 APK 体积由 18.8 MB 瘦身至 11 MB。",
            )
        ),
        ChangelogEntry(
            version = "v0.2.10",
            date = "2026-12-13",
            notes = listOf(
                "新增可选的 USB 文字增强，开启后可用 Mac 激活监听后台文字复制（重启需重新激活）。",
                "房间故障日志增加设备名、中文说明和排查建议，修复换房后旧记录可能被补传的问题。",
                "新增可选的文件传输与诊断报告共享，改进后台恢复、快捷磁贴、房间管理及权限引导。",
            )
        ),
        ChangelogEntry(
            version = "v0.2.7",
            date = "2026-12-12",
            notes = listOf(
                "Android 改用正式签名证书，支持同签名版本间直接覆盖升级。",
                "新增首次配对引导，首页可快速同步、暂停和邀请设备，Mac 优先显示二维码。",
                "更新暖白与青绿色界面，采用剪贴板桥拱线条图标。",
            )
        ),
        ChangelogEntry(
            version = "v0.2.6",
            date = "2026-12-12",
            notes = listOf(
                "macOS 缩短写入剪贴板时的空白间隔，减少第三方剪贴板工具漏收同步文本的情况。",
                "Android 修复点击含“复制”等字样的长便签时误触发剪贴板读取的问题。",
            )
        ),
        ChangelogEntry(
            version = "v0.2.5",
            date = "2026-12-12",
            notes = listOf(
                "Android 升级 CameraX + zxing-cpp 高灵敏扫码，支持自动放大、双指变焦、点按对焦与相册识图。",
                "修复无障碍已开启但未开悬浮窗权限时后台无法读取剪贴板的问题。",
                "新增离线待发补发、半开连接断线回收与长待机亮屏/网络恢复自动重连。",
                "修复首次启动缺通知权限无响应及日志页复制全部不同步的问题。",
            )
        ),
        ChangelogEntry(
            version = "v0.2.4",
            date = "2026-12-11",
            notes = listOf(
                "Android 与 macOS 支持同时从下载站与 GitHub 检查更新。",
                "关于与设置页新增下载站与 GitHub 双渠道版本下载入口。",
                "macOS 打包构建号与 Android 同步，支持下载站增量更新检测。",
            )
        ),
        ChangelogEntry(
            version = "v0.2.3",
            date = "2026-12-11",
            notes = listOf(
                "推出 macOS 独立一体化客户端与「轻量模式」，内置 Rust 后台内核，关闭窗口释放 UI 内存。",
                "Android 接入系统分享菜单，支持相册等任意应用直接分享图片与文本到剪贴桥。",
                "新增双向智能图片压缩（WebP / JPEG 自适应），自动纠偏竖拍照片方向。",
            )
        ),
        ChangelogEntry(
            version = "v0.2.2",
            date = "2026-12-11",
            notes = listOf(
                "新增 v2 房间管理：支持创建房间、10 分钟单次有效二维码邀请、成员在线状态与管理员移出。",
                "新增全端持久化故障日志与同房间跨设备故障互查。",
                "补充扫码相机权限引导与页签过渡动效。",
            )
        ),
        ChangelogEntry(
            version = "v0.1.4",
            date = "2026-12-11",
            notes = listOf(
                "Android 采用极简卡片风格，简化首次配对、后台权限与控制中心快捷磁贴。",
                "新增设置 → 关于 → 检查更新，支持查询 GitHub 最新版本。",
            )
        ),
    )

    suspend fun fetchChangelog(): List<ChangelogEntry> = withContext(Dispatchers.IO) {
        val remote = runCatching {
            val request = Request.Builder()
                .url(HUB_CATALOG_API)
                .header("Accept", "application/json")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use emptyList()
                val body = response.body?.string().orEmpty()
                parseCatalogChangelog(body)
            }
        }.getOrDefault(emptyList())
        mergeChangelog(remote, builtinChangelog)
    }

    internal fun parseCatalogChangelog(body: String): List<ChangelogEntry> {
        val root = JSONObject(body)
        val software = root.optJSONArray("software") ?: return emptyList()
        var cliprelay: JSONObject? = null
        for (i in 0 until software.length()) {
            val item = software.optJSONObject(i) ?: continue
            if (item.optString("id") == "cliprelay") {
                cliprelay = item
                break
            }
        }
        val releases = cliprelay?.optJSONArray("releases") ?: return emptyList()
        val seen = LinkedHashMap<String, Pair<String, ChangelogEntry>>()
        for (i in 0 until releases.length()) {
            val rel = releases.optJSONObject(i) ?: continue
            val rawVersion = rel.optString("version", "").trim()
            if (rawVersion.isEmpty()) continue
            val normalized = "v" + rawVersion.substringBefore('+').removePrefix("v")
            val isoDate = rel.optString("date", "").trim()
            val shortDate = isoDate.take(10).ifBlank { "未知日期" }
            val notesArray = rel.optJSONArray("notes")
            val notes = buildList {
                if (notesArray != null) {
                    for (j in 0 until notesArray.length()) {
                        val line = notesArray.optString(j, "").trim()
                        if (line.isNotEmpty()) add(line)
                    }
                }
            }
            if (notes.isEmpty()) continue
            val existing = seen[normalized]
            if (existing == null || isoDate > existing.first) {
                seen[normalized] = isoDate to ChangelogEntry(normalized, shortDate, notes)
            }
        }
        return seen.values
            .sortedByDescending { it.first }
            .map { it.second }
    }

    internal fun mergeChangelog(
        remote: List<ChangelogEntry>,
        builtin: List<ChangelogEntry>,
    ): List<ChangelogEntry> {
        val merged = LinkedHashMap<String, ChangelogEntry>()
        for (entry in remote) {
            merged[entry.version] = entry
        }
        for (entry in builtin) {
            merged.putIfAbsent(entry.version, entry)
        }
        return merged.values.sortedWith(
            compareByDescending<ChangelogEntry> { it.date }
                .thenComparator { a, b ->
                    when {
                        isNewer(a.version, b.version) -> -1
                        isNewer(b.version, a.version) -> 1
                        else -> 0
                    }
                }
        )
    }

    internal fun isNewer(candidate: String, current: String): Boolean {
        val next = parseVersion(candidate) ?: return false
        val installed = parseVersion(current) ?: return false
        for (index in 0..2) {
            if (next.core[index] != installed.core[index]) return next.core[index] > installed.core[index]
        }
        if (next.beta != installed.beta) {
            if (next.beta == null) return true
            if (installed.beta == null) return false
            return next.beta > installed.beta
        }
        if (next.build != null && installed.build != null) {
            return next.build > installed.build
        }
        return false
    }

    private data class ParsedVersion(val core: List<Int>, val beta: Int?, val build: Int?)

    private fun parseVersion(value: String): ParsedVersion? {
        val match = versionPattern.matchEntire(value.trim()) ?: return null
        val core = match.groupValues.subList(1, 4).map(String::toInt)
        val beta = match.groupValues[4].takeIf { it.isNotEmpty() }?.toInt()
        val build = match.groupValues[5].takeIf { it.isNotEmpty() }?.toInt()
        return ParsedVersion(core, beta, build)
    }
}
