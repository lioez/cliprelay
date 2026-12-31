package com.loez.cliprelay

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileNotFoundException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class TransferHistoryEntry(
    val id: String,
    val name: String,
    val size: Long,
    val direction: String, // "send" | "receive"
    val route: String,     // "lan2" | "lan" | "relay" | ""
    val peer: String,
    val uri: String,
    val mime: String,
    val timeMs: Long,
    val treeUri: String = "",
)

/** Persisted minimal metadata for pending `done` status reports (no file content/keys/creds). */
internal data class PendingDoneEntry(
    val id: String,
    val name: String,
    val createdMs: Long,
    val attempts: Int = 0,
    val nextRetryMs: Long = 0L,
)

internal enum class TransferUriStatus {
    OK,
    MISSING,
    PERMISSION_LOST,
}

internal enum class OpenAsCategory(val label: String, val mimeOverride: String?) {
    ORIGINAL("原格式", null),
    TEXT("文本", "text/plain"),
    IMAGE("图片", "image/*"),
    VIDEO("视频", "video/*"),
    AUDIO("音频", "audio/*"),
    ANY("不限类型", "*/*"),
}

internal enum class HistoryRetention(val days: Int, val label: String) {
    DAYS_7(7, "7 天"),
    DAYS_30(30, "30 天"),
    FOREVER(0, "不按天清理");

    companion object {
        fun fromDays(days: Int): HistoryRetention = entries.firstOrNull { it.days == days } ?: DAYS_30
    }
}

internal object TransferFiles {
    private const val PREF_HISTORY = "history"
    private const val PREF_PENDING_DONE = "pending_done"
    private const val PREF_HISTORY_ENABLED = "history_enabled"
    private const val PREF_HISTORY_RETENTION_DAYS = "history_retention_days"
    const val MAX_HISTORY = 20
    const val MAX_PENDING_DONE = 20
    const val PENDING_DONE_TTL_MS = 24L * 60L * 60L * 1000L
    const val MAX_PENDING_DONE_ATTEMPTS = 8
    const val DEFAULT_RETENTION_DAYS = 30

    private val fallbackMimes = mapOf(
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "mov" to "video/quicktime",
        "mkv" to "video/x-matroska",
        "avi" to "video/x-msvideo",
        "webm" to "video/webm",
        "3gp" to "video/3gpp",
        "mp3" to "audio/mpeg",
        "m4a" to "audio/mp4",
        "aac" to "audio/aac",
        "flac" to "audio/flac",
        "wav" to "audio/wav",
        "ogg" to "audio/ogg",
        "opus" to "audio/opus",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "png" to "image/png",
        "webp" to "image/webp",
        "gif" to "image/gif",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "bmp" to "image/bmp",
        "svg" to "image/svg+xml",
        "pdf" to "application/pdf",
        "txt" to "text/plain",
        "log" to "text/plain",
        "md" to "text/markdown",
        "csv" to "text/csv",
        "json" to "application/json",
        "xml" to "application/xml",
        "html" to "text/html",
        "htm" to "text/html",
        "zip" to "application/zip",
        "rar" to "application/vnd.rar",
        "7z" to "application/x-7z-compressed",
        "tar" to "application/x-tar",
        "gz" to "application/gzip",
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.ms-powerpoint",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "epub" to "application/epub+zip",
        "apk" to "application/vnd.android.package-archive",
    )

    private val executableExtensions = setOf(
        "apk", "apks", "xapk", "sh", "bash", "zsh", "py", "js", "jar", "exe", "msi", "bat", "cmd", "dmg", "pkg"
    )

    /** Resolves a best-effort MIME type combining provider hint, explicit map, and Android MimeTypeMap. */
    fun resolveMimeType(fileName: String, providerMime: String? = null): String {
        val hint = providerMime?.trim().orEmpty()
        if (hint.isNotEmpty() && hint != "application/octet-stream" && hint != "*/*") {
            return hint
        }
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isBlank()) return "application/octet-stream"
        fallbackMimes[ext]?.let { return it }
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    /** Returns true for installer/script/executable extensions that should require confirmation before opening. */
    fun isPotentiallyExecutable(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in executableExtensions
    }

    /** Returns user-facing label for a confirmed transfer route, or "未知路径" when absent. */
    fun routeDisplayLabel(route: String): String = when (route) {
        "lan2" -> "局域网加密直连"
        "lan" -> "局域网兼容模式"
        "relay" -> "公网中转"
        else -> "未知路径"
    }

    /** Formats a short local timestamp like 19:05. */
    fun formatClock(timeMs: Long): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timeMs))

    /** Queries the final saved display name and MIME type from the SAF provider. */
    fun querySavedMetadata(resolver: ContentResolver, uri: Uri, fallbackName: String): Pair<String, String> {
        var name = fallbackName
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val queried = cursor.getString(0)
                    if (!queried.isNullOrBlank()) name = queried
                }
            }
        }
        val providerMime = runCatching { resolver.getType(uri) }.getOrNull()
        val mime = resolveMimeType(name, providerMime)
        return name to mime
    }

    /**
     * Checks whether a saved tree folder permission is still needed by:
     * - the active default save folder,
     * - any in-flight receive task, or
     * - any kept receive history entry whose `treeUri` matches (or whose document URI belongs to this tree
     *   via the official `DocumentsContract.getTreeDocumentId` API for legacy entries missing `treeUri`).
     */
    fun folderIsStillReferenced(
        treeUri: String,
        keptEntries: List<TransferHistoryEntry>,
        activeFolderUri: String? = null,
        inFlightTreeUris: Set<String> = emptySet(),
    ): Boolean {
        if (treeUri.isBlank()) return false
        if (treeUri == activeFolderUri || treeUri in inFlightTreeUris) return true
        val targetTreeId = runCatching {
            android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(treeUri))
        }.getOrNull()
        return keptEntries.any { entry ->
            if (entry.direction != "receive") return@any false
            if (entry.treeUri == treeUri) return@any true
            if (entry.treeUri.isBlank() && targetTreeId != null && entry.uri.isNotBlank()) {
                val entryTreeId = runCatching {
                    android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(entry.uri))
                }.getOrNull()
                entryTreeId == targetTreeId
            } else {
                false
            }
        }
    }

    /** Computes standalone receive URIs that are no longer referenced by kept history, folder, or active tasks. */
    internal fun urisToRelease(
        oldEntries: List<TransferHistoryEntry>,
        keptEntries: List<TransferHistoryEntry>,
        activeFolderUri: String? = null,
        inFlightUris: Set<String> = emptySet(),
    ): Set<String> {
        val stillUsed = keptEntries.asSequence()
            .filter { it.direction == "receive" && it.uri.isNotBlank() }
            .map { it.uri }
            .toMutableSet()
        if (!activeFolderUri.isNullOrBlank()) stillUsed.add(activeFolderUri)
        stillUsed.addAll(inFlightUris)
        val releasedDocs = oldEntries.asSequence()
            .filter { it.direction == "receive" && it.uri.isNotBlank() && it.treeUri.isBlank() }
            .map { it.uri }
            .filterNot { it in stillUsed }
            .toMutableSet()
        // Also release any tree folder grant whose last dependent history entry just disappeared.
        val oldTrees = oldEntries.asSequence()
            .filter { it.direction == "receive" && it.treeUri.isNotBlank() }
            .map { it.treeUri }
            .toSet()
        oldTrees.forEach { tree ->
            if (!folderIsStillReferenced(tree, keptEntries, activeFolderUri, inFlightUris)) {
                releasedDocs.add(tree)
            }
        }
        return releasedDocs
    }

    /** Safely releases persisted READ/WRITE grants for URIs that are currently held by this app. */
    fun releaseUnusedReadPermissions(resolver: ContentResolver, uris: Set<String>) {
        if (uris.isEmpty()) return
        val held = runCatching {
            resolver.persistedUriPermissions.associateBy { it.uri.toString() }
        }.getOrDefault(emptyMap())
        uris.forEach { uriStr ->
            val perm = held[uriStr] ?: return@forEach
            val flags = (if (perm.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                (if (perm.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            if (flags != 0) {
                runCatching {
                    resolver.releasePersistableUriPermission(Uri.parse(uriStr), flags)
                }
            }
        }
    }

    /** Safely releases persisted READ+WRITE grant for a previous tree folder if no longer needed. */
    fun releaseFolderPermission(resolver: ContentResolver, folderUri: Uri?) {
        if (folderUri == null) return
        runCatching {
            resolver.releasePersistableUriPermission(
                folderUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
    }
    /** Checks whether a saved content URI is still readable without throwing. */
    fun checkUriStatus(resolver: ContentResolver, uriString: String): TransferUriStatus {
        if (uriString.isBlank()) return TransferUriStatus.MISSING
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return TransferUriStatus.MISSING
        return try {
            resolver.openFileDescriptor(uri, "r")?.use {
                TransferUriStatus.OK
            } ?: TransferUriStatus.MISSING
        } catch (_: FileNotFoundException) {
            TransferUriStatus.MISSING
        } catch (_: SecurityException) {
            TransferUriStatus.PERMISSION_LOST
        } catch (_: Exception) {
            TransferUriStatus.MISSING
        }
    }

    /**
     * Opens [uri] with the system default app for [mimeType].
     * If no app matches the specific MIME type, falls back to the system chooser with wildcard MIME.
     */
    fun openWithDefault(context: Context, uri: Uri, mimeType: String): String? {
        val effectiveMime = mimeType.ifBlank { "application/octet-stream" }
        val viewIntent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, effectiveMime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(viewIntent)
            null
        } catch (_: ActivityNotFoundException) {
            openWithChooser(context, uri, "*/*")
        } catch (_: SecurityException) {
            "无法打开：文件读取权限已失效，请在文件管理器中打开"
        } catch (_: FileNotFoundException) {
            "无法打开：文件已移动或删除"
        } catch (e: Exception) {
            "无法打开：${e.message ?: "未知错误"}"
        }
    }

    /** Always launches the Android system app chooser ("打开方式") for [mimeType]. */
    fun openWithChooser(context: Context, uri: Uri, mimeType: String): String? {
        val target = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mimeType.ifBlank { "*/*" })
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val chooser = Intent.createChooser(target, "选择打开方式")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(chooser)
            null
        } catch (_: ActivityNotFoundException) {
            "未找到可打开此格式的应用"
        } catch (_: SecurityException) {
            "无法打开：文件读取权限已失效，请在文件管理器中打开"
        } catch (_: FileNotFoundException) {
            "无法打开：文件已移动或删除"
        } catch (e: Exception) {
            "无法打开：${e.message ?: "未知错误"}"
        }
    }

    fun isHistoryEnabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(PREF_HISTORY_ENABLED, true)

    fun setHistoryEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(PREF_HISTORY_ENABLED, enabled).apply()
    }

    fun getRetentionDays(prefs: SharedPreferences): Int =
        prefs.getInt(PREF_HISTORY_RETENTION_DAYS, DEFAULT_RETENTION_DAYS)

    fun setRetentionDays(
        prefs: SharedPreferences,
        days: Int,
        nowMs: Long = System.currentTimeMillis(),
        resolver: ContentResolver? = null,
        activeFolderUri: String? = null,
        inFlightUris: Set<String> = emptySet(),
    ): List<TransferHistoryEntry> {
        prefs.edit().putInt(PREF_HISTORY_RETENTION_DAYS, days).apply()
        val old = loadRawHistory(prefs)
        val pruned = pruneEntries(old, days, nowMs)
        saveHistory(prefs, pruned)
        if (resolver != null) {
            releaseUnusedReadPermissions(resolver, urisToRelease(old, pruned, activeFolderUri, inFlightUris))
        }
        return pruned
    }

    internal fun pruneEntries(
        entries: List<TransferHistoryEntry>,
        retentionDays: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): List<TransferHistoryEntry> {
        val filtered = if (retentionDays > 0) {
            val cutoffMs = nowMs - retentionDays.toLong() * 86_400_000L
            entries.filter { it.timeMs >= cutoffMs }
        } else {
            entries
        }
        return filtered.take(MAX_HISTORY)
    }

    private fun loadRawHistory(prefs: SharedPreferences): List<TransferHistoryEntry> {
        val raw = prefs.getString(PREF_HISTORY, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { idx ->
                val o = arr.optJSONObject(idx) ?: return@mapNotNull null
                TransferHistoryEntry(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    size = o.optLong("size", 0L),
                    direction = o.optString("direction"),
                    route = o.optString("route"),
                    peer = o.optString("peer"),
                    uri = o.optString("uri"),
                    mime = o.optString("mime"),
                    timeMs = o.optLong("timeMs", 0L),
                    treeUri = o.optString("treeUri"),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun saveHistory(prefs: SharedPreferences, entries: List<TransferHistoryEntry>) {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("name", e.name)
                    .put("size", e.size)
                    .put("direction", e.direction)
                    .put("route", e.route)
                    .put("peer", e.peer)
                    .put("uri", e.uri)
                    .put("mime", e.mime)
                    .put("timeMs", e.timeMs)
                    .put("treeUri", e.treeUri)
            )
        }
        prefs.edit().putString(PREF_HISTORY, arr.toString()).apply()
    }

    fun loadHistory(
        prefs: SharedPreferences,
        nowMs: Long = System.currentTimeMillis(),
        resolver: ContentResolver? = null,
        activeFolderUri: String? = null,
        inFlightUris: Set<String> = emptySet(),
    ): List<TransferHistoryEntry> {
        val raw = loadRawHistory(prefs)
        val pruned = pruneEntries(raw, getRetentionDays(prefs), nowMs)
        if (pruned.size != raw.size) {
            saveHistory(prefs, pruned)
            if (resolver != null) {
                releaseUnusedReadPermissions(resolver, urisToRelease(raw, pruned, activeFolderUri, inFlightUris))
            }
        }
        return pruned
    }

    fun appendHistory(
        prefs: SharedPreferences,
        entry: TransferHistoryEntry,
        nowMs: Long = System.currentTimeMillis(),
        resolver: ContentResolver? = null,
        activeFolderUri: String? = null,
        inFlightUris: Set<String> = emptySet(),
    ): List<TransferHistoryEntry> {
        if (!isHistoryEnabled(prefs)) return loadHistory(prefs, nowMs, resolver, activeFolderUri, inFlightUris)
        val old = loadRawHistory(prefs)
        val updated = pruneEntries(listOf(entry) + old, getRetentionDays(prefs), nowMs)
        saveHistory(prefs, updated)
        if (resolver != null) {
            releaseUnusedReadPermissions(resolver, urisToRelease(old, updated, activeFolderUri, inFlightUris))
        }
        return updated
    }

    fun removeHistoryEntry(
        prefs: SharedPreferences,
        id: String,
        resolver: ContentResolver? = null,
        activeFolderUri: String? = null,
        inFlightUris: Set<String> = emptySet(),
    ): List<TransferHistoryEntry> {
        val old = loadRawHistory(prefs)
        val updated = old.filterNot { it.id == id }
        saveHistory(prefs, updated)
        if (resolver != null) {
            releaseUnusedReadPermissions(resolver, urisToRelease(old, updated, activeFolderUri, inFlightUris))
        }
        return updated
    }

    fun clearHistory(
        prefs: SharedPreferences,
        resolver: ContentResolver? = null,
        activeFolderUri: String? = null,
        inFlightUris: Set<String> = emptySet(),
    ) {
        val old = loadRawHistory(prefs)
        prefs.edit().remove(PREF_HISTORY).apply()
        if (resolver != null) {
            releaseUnusedReadPermissions(resolver, urisToRelease(old, emptyList(), activeFolderUri, inFlightUris))
        }
    }

    internal fun enqueuePendingDone(
        list: List<PendingDoneEntry>,
        id: String,
        name: String,
        nowMs: Long = System.currentTimeMillis(),
    ): List<PendingDoneEntry> {
        val pruned = list.filter { nowMs - it.createdMs < PENDING_DONE_TTL_MS && it.attempts < MAX_PENDING_DONE_ATTEMPTS }
        val existing = pruned.firstOrNull { it.id == id }
        val next = if (existing != null) {
            pruned
        } else {
            (listOf(PendingDoneEntry(id = id, name = name, createdMs = nowMs)) + pruned).take(MAX_PENDING_DONE)
        }
        return next
    }

    internal fun recordPendingDoneFailure(
        list: List<PendingDoneEntry>,
        id: String,
        nowMs: Long = System.currentTimeMillis(),
    ): List<PendingDoneEntry> = list.mapNotNull { item ->
        if (item.id != id) {
            item
        } else {
            val nextAttempts = item.attempts + 1
            if (nextAttempts >= MAX_PENDING_DONE_ATTEMPTS || nowMs - item.createdMs >= PENDING_DONE_TTL_MS) {
                null
            } else {
                val backoffMs = minOf(60_000L, 2_000L shl minOf(nextAttempts, 5))
                item.copy(attempts = nextAttempts, nextRetryMs = nowMs + backoffMs)
            }
        }
    }

    fun loadPendingDone(prefs: SharedPreferences, nowMs: Long = System.currentTimeMillis()): List<PendingDoneEntry> {
        val raw = prefs.getString(PREF_PENDING_DONE, null) ?: return emptyList()
        val parsed = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { idx ->
                val o = arr.optJSONObject(idx) ?: return@mapNotNull null
                val id = o.optString("id")
                if (id.isBlank()) return@mapNotNull null
                PendingDoneEntry(
                    id = id,
                    name = o.optString("name"),
                    createdMs = o.optLong("createdMs", nowMs),
                    attempts = o.optInt("attempts", 0),
                    nextRetryMs = o.optLong("nextRetryMs", 0L),
                )
            }
        }.getOrDefault(emptyList())
        val valid = parsed.filter { nowMs - it.createdMs < PENDING_DONE_TTL_MS && it.attempts < MAX_PENDING_DONE_ATTEMPTS }
        if (valid.size != parsed.size) savePendingDone(prefs, valid)
        return valid
    }

    fun savePendingDone(prefs: SharedPreferences, entries: List<PendingDoneEntry>) {
        if (entries.isEmpty()) {
            prefs.edit().remove(PREF_PENDING_DONE).apply()
            return
        }
        val arr = JSONArray()
        entries.take(MAX_PENDING_DONE).forEach { e ->
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("name", e.name)
                    .put("createdMs", e.createdMs)
                    .put("attempts", e.attempts)
                    .put("nextRetryMs", e.nextRetryMs)
            )
        }
        prefs.edit().putString(PREF_PENDING_DONE, arr.toString()).apply()
    }
}
