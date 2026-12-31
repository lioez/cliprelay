package com.loez.cliprelay

import android.app.Activity
import android.content.*
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.IntentCompat
import kotlinx.coroutines.*
import org.json.JSONObject

class TransferActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        if (!ConfigStore(this).transfersEnabled || intent.action != Intent.ACTION_SEND || uri?.scheme != "content") {
            finish()
            return
        }
        setContent { ClipRelayTheme { TransferPage(uri) { finish() } } }
    }
}

private class CreateDocumentWithMimeContract : ActivityResultContract<Pair<String, String>, Pair<Uri, Int>?>() {
    override fun createIntent(context: Context, input: Pair<String, String>): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(input.second.ifBlank { "application/octet-stream" })
            .putExtra(Intent.EXTRA_TITLE, input.first)

    override fun parseResult(resultCode: Int, intent: Intent?): Pair<Uri, Int>? {
        if (resultCode != Activity.RESULT_OK) return null
        val uri = intent?.data ?: return null
        return uri to intent.flags
    }
}

private fun JSONObject.safeName() = getString("name").substringAfterLast('/').substringAfterLast('\\')
    .filter { it >= ' ' && it !in '\u202A'..'\u202E' }.trim('.', ' ').take(180).ifBlank { "ClipRelay-file" }

private fun routeLabel(route: String): String = when (route) {
    "lan2" -> "局域网加密直连"
    "lan" -> "局域网兼容模式"
    "relay" -> "公网中转"
    else -> ""
}

private fun formatSpeed(bps: Long): String {
    if (bps <= 0) return "—"
    val mib = bps / (1024.0 * 1024.0)
    return if (mib >= 1.0) String.format("%.2f MiB/s", mib)
    else String.format("%.0f KiB/s", bps / 1024.0)
}

private fun formatEta(sec: Long): String = when {
    sec <= 0 -> "—"
    sec < 60 -> "${sec} 秒"
    else -> "${sec / 60} 分 ${sec % 60} 秒"
}

private fun fileIconRes(name: String): Int {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "mp4", "mov", "mkv", "avi", "webm", "m4v" -> R.drawable.ic_tr_video
        else -> R.drawable.ic_tr_doc
    }
}

private fun friendlyFolderName(uri: Uri?): String {
    if (uri == null) return "每次接收时询问"
    val raw = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrDefault(uri.lastPathSegment.orEmpty())
    return raw.removePrefix("primary:").ifBlank { raw }
}

private fun displayNameForUri(context: Context, uri: Uri): String =
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull().orEmpty().ifBlank { uri.lastPathSegment.orEmpty().ifBlank { "已选文件" } }

@Composable
private fun RouteBadge(text: String, isLan: Boolean) {
    val fg = if (isLan) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary
    val bg = fg.copy(alpha = 0.14f)
    Surface(color = bg, shape = RoundedCornerShape(999.dp)) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                painter = painterResource(if (isLan) R.drawable.ic_tr_lock else R.drawable.ic_tr_warning),
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(12.dp)
            )
            Text(
                text,
                color = fg,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun TransferCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(modifier = Modifier.padding(16.dp), content = content)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TransferPage(shared: Uri?, back: () -> Unit) {
    val context = LocalContext.current
    val config = remember { ConfigStore(context).load() }
    val exchange = remember { FileExchange(context.applicationContext, config) }
    val prefs = remember { context.getSharedPreferences("transfer", Context.MODE_PRIVATE) }
    var folder by remember { mutableStateOf(prefs.getString("folder", null)?.let(Uri::parse)) }
    var incoming by remember { mutableStateOf(emptyList<JSONObject>()) }
    var members by remember { mutableStateOf(emptyList<JSONObject>()) }
    var selectedMemberId by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf(shared) }
    var message by remember { mutableStateOf("") }
    var progressState by remember { mutableStateOf<TransferProgress?>(null) }
    var activeTitle by remember { mutableStateOf("") }
    var activePeer by remember { mutableStateOf("") }
    var activeDirection by remember { mutableStateOf("") } // send | receive | ""
    var activeRouteHint by remember { mutableStateOf("") }
    var lastError by remember { mutableStateOf(false) }
    var lastRetry by remember { mutableStateOf<(() -> Unit)?>(null) }
    var lastSaveLocationError by remember { mutableStateOf<Triple<JSONObject, Boolean, String>?>(null) }
    var pendingDoneList by remember { mutableStateOf(TransferFiles.loadPendingDone(prefs)) }
    var lastReceived by remember { mutableStateOf<TransferHistoryEntry?>(null) }
    val resolver = context.contentResolver
    var history by remember { mutableStateOf(TransferFiles.loadHistory(prefs, resolver = resolver, activeFolderUri = folder?.toString())) }
    var relaunchCreate: ((Pair<String, String>) -> Unit)? = null
    var uriStatusMap by remember { mutableStateOf<Map<String, TransferUriStatus>>(emptyMap()) }
    var historyEnabled by remember { mutableStateOf(TransferFiles.isHistoryEnabled(prefs)) }
    var historyRetentionDays by remember { mutableStateOf(TransferFiles.getRetentionDays(prefs)) }
    var historyMenuExpanded by remember { mutableStateOf(false) }
    var pendingExecutableOpen by remember { mutableStateOf<Pair<Uri, String>?>(null) }
    var activeTaskUris by remember { mutableStateOf(emptySet<String>()) }
    var offline by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf<Job?>(null) }
    var prompt by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf<Pair<JSONObject, Boolean>?>(null) }
    var sheetOffer by remember { mutableStateOf<JSONObject?>(null) }
    var seenSheetIds by remember { mutableStateOf(emptySet<String>()) }
    val scope = rememberCoroutineScope()

    fun task(
        title: String = "",
        peer: String = "",
        direction: String = "",
        routeHint: String = "",
        retry: (() -> Unit)? = null,
        action: suspend () -> String
    ) {
        if (working != null) return
        activeTitle = title
        activePeer = peer
        activeDirection = direction
        activeRouteHint = routeHint
        message = "正在处理…"
        progressState = null
        lastError = false
        lastRetry = retry
        lastSaveLocationError = null
        working = scope.launch {
            try {
                message = withContext(Dispatchers.IO) { action() }
                lastRetry = null
                lastSaveLocationError = null
            } catch (_: CancellationException) {
                message = "已取消，可重新发起或重试"
                lastError = true
            } catch (e: SaveLocationFailure) {
                Trace.record("transfer_save_failed", 0)
                message = e.reason
                lastError = true
            } catch (e: TransferFailure) {
                Trace.record("transfer_failed", 0)
                message = e.reason
                lastError = true
            } catch (e: Exception) {
                Trace.record("transfer_failed", (e as? ManagedRooms.Rejected)?.status?.toLong() ?: 0)
                message = when ((e as? ManagedRooms.Rejected)?.status) {
                    404 -> "请求已失效、被拒绝或中转尚未升级。"
                    409 -> "请求冲突或列表已满，请稍后重试。"
                    else -> "未完成：${e.message ?: "请检查连接与存储权限"}。"
                }
                lastError = true
            } finally {
                working = null
            }
        }
    }

    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) runCatching {
            val prevFolder = folder
            resolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            prefs.edit().putString("folder", uri.toString()).apply()
            folder = uri
            if (prevFolder != null && prevFolder != uri) {
                val stillReferenced = TransferFiles.folderIsStillReferenced(
                    treeUri = prevFolder.toString(),
                    keptEntries = history,
                    activeFolderUri = uri.toString(),
                    inFlightTreeUris = activeTaskUris,
                )
                if (!stillReferenced) {
                    TransferFiles.releaseFolderPermission(resolver, prevFolder)
                }
            }
        }.onFailure {
            message = "未获得文件夹写入权限，请重新选择。"
            lastError = true
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) picked = it }

    fun requestOpenFile(uri: Uri, name: String, mime: String, chooser: Boolean = false) {
        if (TransferFiles.isPotentiallyExecutable(name)) {
            pendingExecutableOpen = uri to (if (chooser) "CHOOSER:$mime" else mime)
            return
        }
        val err = if (chooser) {
            TransferFiles.openWithChooser(context, uri, mime)
        } else {
            TransferFiles.openWithDefault(context, uri, mime)
        }
        if (err != null) {
            message = err
            lastError = true
        }
    }

    fun save(v: JSONObject, lan: Boolean, destination: Uri?, persistedGrant: Boolean = false) {
        val treeUri = folder
        val isLan2 = lan && v.optInt("lan2", 0) == 1
        val isReport = v.optString("to").isEmpty()
        val safeName = v.safeName()
        val targetMime = TransferFiles.resolveMimeType(safeName)
        val savedTreeUri = if (!isReport && destination == null && treeUri != null) treeUri.toString() else ""
        if (destination != null) {
            activeTaskUris = activeTaskUris + destination.toString()
        } else if (savedTreeUri.isNotEmpty()) {
            activeTaskUris = activeTaskUris + savedTreeUri
        }
        task(
            title = safeName,
            peer = v.optString("device"),
            direction = "receive",
            routeHint = if (lan) (if (isLan2) "lan2" else "lan") else "relay",
            retry = {
                // On retry, never reuse a previously created/deleted one-time destination URI.
                if (!isReport && folder != null) {
                    save(v, lan, null, persistedGrant = false)
                } else {
                    saving = v to lan
                    relaunchCreate?.invoke(safeName to targetMime)
                }
            }
        ) {
            var createdByThisAttempt: Uri? = null
            var finalUri: Uri? = destination
            var deliveredToFile = false
            val persistCacheToTarget: (java.io.File) -> Unit = { cacheFile ->
                val target = try {
                    destination ?: checkNotNull(treeUri).let {
                        val parent = DocumentsContract.buildDocumentUriUsingTree(it, DocumentsContract.getTreeDocumentId(it))
                        checkNotNull(DocumentsContract.createDocument(resolver, parent, targetMime, safeName))
                            .also { made ->
                                createdByThisAttempt = made
                                finalUri = made
                            }
                    }
                } catch (e: Exception) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        lastSaveLocationError = Triple(v, lan, safeName)
                    }
                    throw SaveLocationFailure("无法在当前保存目录创建文件（目录可能已失效或无权限），请选择「另存为」或「更换默认目录」")
                }
                try {
                    checkNotNull(resolver.openOutputStream(target, "w")).use { out ->
                        cacheFile.inputStream().buffered(512 * 1024).use { input ->
                            val copied = input.copyTo(out, 512 * 1024)
                            out.flush()
                            check(copied == cacheFile.length()) { "写入字节数不完整" }
                        }
                    }
                } catch (e: Exception) {
                    val cleaned = if (createdByThisAttempt != null) {
                        runCatching { DocumentsContract.deleteDocument(resolver, target) }.getOrDefault(false)
                    } else {
                        false
                    }
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        lastSaveLocationError = Triple(v, lan, safeName)
                    }
                    val suffix = when {
                        createdByThisAttempt == null -> "（已保留已校验缓存，可点「另存为」重试，未删除用户目标）"
                        cleaned -> "（已清理未完成文件，已保留已校验缓存，可点「另存为」重试）"
                        else -> "（未能自动清理残留文件，请检查保存位置；已保留已校验缓存，可点「另存为」重试）"
                    }
                    throw SaveLocationFailure("保存到目标位置失败$suffix：${e.message ?: "请检查空间或权限"}")
                }
                // Only delete verified cache file AFTER final target write + flush + close succeeded!
                cacheFile.delete()
            }
            val canDirect = (!isReport && (destination != null || treeUri != null))
            val openDirect: (() -> java.io.OutputStream)? = if (canDirect) {
                {
                    try {
                        val target = destination ?: checkNotNull(treeUri).let {
                            val parent = DocumentsContract.buildDocumentUriUsingTree(it, DocumentsContract.getTreeDocumentId(it))
                            checkNotNull(DocumentsContract.createDocument(resolver, parent, targetMime, safeName))
                                .also { made ->
                                    createdByThisAttempt = made
                                    finalUri = made
                                }
                        }
                        checkNotNull(resolver.openOutputStream(target, "w"))
                    } catch (e: Exception) {
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            lastSaveLocationError = Triple(v, lan, safeName)
                        }
                        throw SaveLocationFailure("无法写入当前保存目录（可能已移除、失效或无权限），请点「另存为」或「更换默认目录」")
                    }
                }
            } else null
            val cleanupDirect: (() -> Boolean)? = if (canDirect) {
                {
                    val target = createdByThisAttempt
                    if (target != null && !deliveredToFile) {
                        runCatching { DocumentsContract.deleteDocument(resolver, target) }.getOrDefault(false)
                    } else {
                        false
                    }
                }
            } else null

            val result = try {
                exchange.receive(
                    v, lan,
                    openDirectOutput = openDirect,
                    cleanupDirectOutput = cleanupDirect,
                    persistFromCache = if (!isReport) persistCacheToTarget else null,
                ) { st ->
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        progressState = st
                        message = st.detail
                    }
                }
            } catch (e: Exception) {
                if (persistedGrant && destination != null) {
                    val stillReferenced = history.any { it.uri == destination.toString() } || folder?.toString() == destination.toString()
                    if (!stillReferenced) {
                        TransferFiles.releaseUnusedReadPermissions(resolver, setOf(destination.toString()))
                    }
                }
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    activeTaskUris = activeTaskUris - setOfNotNull(destination?.toString(), savedTreeUri.ifBlank { null })
                }
                throw e
            }

            if (!result.wroteDirect && result.cacheFile != null) {
                persistCacheToTarget(result.cacheFile)
            }
            deliveredToFile = true
            val synced = exchange.complete(v)
            val confirmedRoute = result.route
            val via = routeLabel(confirmedRoute).ifBlank { "未知路径" }
            val savedTarget = finalUri
            val (actualName, actualMime) = if (savedTarget != null) {
                TransferFiles.querySavedMetadata(resolver, savedTarget, safeName)
            } else {
                safeName to targetMime
            }
            val savedEntry = if (!isReport) {
                TransferHistoryEntry(
                    id = v.optString("id").ifBlank { java.util.UUID.randomUUID().toString() },
                    name = actualName,
                    size = result.bytes,
                    direction = "receive",
                    route = confirmedRoute,
                    peer = v.optString("device"),
                    uri = savedTarget?.toString().orEmpty(),
                    mime = actualMime,
                    timeMs = System.currentTimeMillis(),
                    treeUri = savedTreeUri,
                )
            } else null
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                activeTaskUris = activeTaskUris - setOfNotNull(destination?.toString(), savedTreeUri.ifBlank { null })
                if (!synced && !isReport) {
                    val updatedPending = TransferFiles.enqueuePendingDone(
                        pendingDoneList,
                        id = v.getString("id"),
                        name = actualName,
                    )
                    pendingDoneList = updatedPending
                    TransferFiles.savePendingDone(prefs, updatedPending)
                }
                if (savedEntry != null) {
                    lastReceived = savedEntry
                    history = TransferFiles.appendHistory(
                        prefs, savedEntry,
                        resolver = resolver,
                        activeFolderUri = folder?.toString(),
                        inFlightUris = activeTaskUris
                    )
                } else {
                    lastReceived = null
                }
            }
            if (synced) "已保存 $actualName（$via）"
            else "已保存 $actualName（$via），完成状态待同步"
        }
    }

    val create = rememberLauncherForActivityResult(CreateDocumentWithMimeContract()) { res ->
        val choice = saving
        saving = null
        if (choice != null && res != null) {
            val (dest, flags) = res
            val isReport = choice.first.optString("to").isEmpty()
            val shouldPersist = !isReport && historyEnabled && ((flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0)
            if (shouldPersist) {
                runCatching {
                    resolver.takePersistableUriPermission(dest, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            save(choice.first, choice.second, dest, persistedGrant = shouldPersist)
        }
    }
    relaunchCreate = { req -> create.launch(req) }

    fun receive(item: JSONObject, lan: Boolean) {
        if (sheetOffer?.optString("id") == item.optString("id")) sheetOffer = null
        val isReport = item.optString("to").isEmpty()
        if (!isReport && folder != null) save(item, lan, null, persistedGrant = false)
        else {
            saving = item to lan
            val safeName = item.safeName()
            create.launch(safeName to TransferFiles.resolveMimeType(safeName))
        }
    }

    fun sendToMember(uri: Uri, member: JSONObject) {
        val memberId = member.getString("id")
        val memberName = member.getString("device")
        val fileName = displayNameForUri(context, uri)
        fun launchSend() {
            task(
                title = fileName,
                peer = memberName,
                direction = "send",
                routeHint = "lan2",
                retry = { launchSend() }
            ) {
                val sendRes = exchange.send(uri, memberId) { st ->
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        progressState = st
                        message = st.detail
                    }
                }
                val confirmedRoute = sendRes.route
                val via = routeLabel(confirmedRoute).ifBlank { "未知路径" }
                val sendEntry = TransferHistoryEntry(
                    id = java.util.UUID.randomUUID().toString(),
                    name = fileName,
                    size = sendRes.bytes,
                    direction = "send",
                    route = confirmedRoute,
                    peer = memberName,
                    uri = "",
                    mime = TransferFiles.resolveMimeType(fileName),
                    timeMs = System.currentTimeMillis(),
                )
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    history = TransferFiles.appendHistory(
                        prefs, sendEntry,
                        resolver = resolver,
                        activeFolderUri = folder?.toString(),
                        inFlightUris = activeTaskUris
                    )
                    lastReceived = null
                }
                "对方已接收文件（$via）"
            }
        }
        launchSend()
    }

    // Check file readability off the UI thread whenever history changes.
    LaunchedEffect(history) {
        val snapshot = history.filter { it.direction == "receive" && it.uri.isNotBlank() }
        if (snapshot.isEmpty()) {
            uriStatusMap = emptyMap()
            return@LaunchedEffect
        }
        val checked = withContext(Dispatchers.IO) {
            snapshot.associate { entry ->
                entry.id to TransferFiles.checkUriStatus(resolver, entry.uri)
            }
        }
        uriStatusMap = checked
    }

    LaunchedEffect(config) {
        if (config.managedRoomId == null) {
            message = "请先在剪贴桥首页加入房间"
            return@LaunchedEffect
        }
        val refreshLock = kotlinx.coroutines.sync.Mutex()
        var refreshDirty = false
        val refreshNow = suspend {
            if (!refreshLock.tryLock()) {
                refreshDirty = true
            } else {
                try {
                    do {
                        refreshDirty = false
                        // Refresh info and inbox independently so an info failure never blocks incoming offers.
                        val infoOk = runCatching {
                            val info = ManagedRooms.request(ManagedRooms.endpoint(config), "info", config.token)
                            val all = info.getJSONArray("members")
                            val list = (0 until all.length()).map { all.getJSONObject(it) }.filter { it.getString("id") != exchange.me }
                            members = list
                            if (selectedMemberId.isEmpty() || list.none { it.getString("id") == selectedMemberId }) {
                                selectedMemberId = list.firstOrNull()?.getString("id").orEmpty()
                            }
                        }.isSuccess
                        val inboxResult = runCatching { withContext(Dispatchers.IO) { exchange.inbox() } }
                        if (inboxResult.isSuccess) {
                            val fetched = inboxResult.getOrThrow()
                            incoming = fetched
                            val validIds = fetched.mapNotNull { it.optString("id").ifBlank { null } }.toSet()
                            if (sheetOffer != null && sheetOffer?.optString("id") !in validIds) {
                                sheetOffer = null
                            }
                            val newOffer = fetched.firstOrNull {
                                it.getString("to").isNotEmpty() &&
                                    it.getString("from") != exchange.me &&
                                    it.getString("id") !in seenSheetIds
                            }
                            if (newOffer != null && working == null && sheetOffer == null) {
                                seenSheetIds = seenSheetIds + newOffer.getString("id")
                                sheetOffer = newOffer
                            }
                            offline = false
                        } else if (!infoOk) {
                            offline = true
                        }
                    } while (refreshDirty && isActive)
                } finally {
                    refreshLock.unlock()
                }
            }
        }
        launch {
            TransferEvents.flow.collect { ev ->
                if (ev.event == "offer" || ev.event == "cancelled" || ev.event == "rejected" || ev.event == "done" || ev.event == "sync") {
                    refreshNow()
                }
                if (ev.event == "sync" && pendingDoneList.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    var nextList = pendingDoneList
                    for (item in pendingDoneList) {
                        if (now < item.nextRetryMs) continue
                        val ok = withContext(Dispatchers.IO) { exchange.completeById(item.id) }
                        nextList = if (ok) {
                            nextList.filterNot { it.id == item.id }
                        } else {
                            TransferFiles.recordPendingDoneFailure(nextList, item.id, now)
                        }
                    }
                    pendingDoneList = nextList
                    TransferFiles.savePendingDone(prefs, nextList)
                }
            }
        }
        while (isActive) {
            refreshNow()
            delay(4000)
        }
    }

    val incomingFiles = incoming.filter { it.getString("to").isNotEmpty() }
    val reportItems = incoming.filter { it.getString("to").isEmpty() }

    PageScaffold(
        title = "文件传输",
        onBack = back,
        actions = {
            IconButton(
                onClick = { prompt = true },
                enabled = working == null,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_tr_doc),
                    contentDescription = "共享诊断报告",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(21.dp)
                )
            }
        }
    ) { modifier ->
        Column(
            modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (offline) {
                TransferCard(
                    containerColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.12f),
                    borderColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.3f)
                ) {
                    Text(
                        "暂时无法获取请求，请确认中转支持文件传输。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
            }

            // 正在发送/接收：实时大数字英雄卡片
            val activeProgress = progressState
            if (working != null) {
                val r = activeProgress?.route.orEmpty().ifBlank { activeRouteHint }
                val isLan = r.startsWith("lan")
                val badge = routeLabel(r).ifBlank { "等待协商" }
                val accent = if (isLan) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary
                val hasBytes = activeProgress != null && activeProgress.total > 0 && activeProgress.phase == "transfer"
                val pct = if (hasBytes) ((activeProgress!!.bytes.toFloat() / activeProgress.total.toFloat()) * 100).toInt().coerceIn(0, 100) else 0

                TransferCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(accent.copy(alpha = 0.14f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    painter = painterResource(fileIconRes(activeTitle)),
                                    contentDescription = null,
                                    tint = accent,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    activeTitle.ifBlank { "正在传输" },
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (activePeer.isNotBlank()) {
                                    Text(
                                        if (activeDirection == "receive") "来自 $activePeer" else "发送至 $activePeer",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                            }
                            RouteBadge(badge, isLan)
                        }

                        if (hasBytes) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.Bottom
                            ) {
                                Text(
                                    formatSpeed(activeProgress.bps),
                                    style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                                    color = accent
                                )
                                Text(
                                    "$pct%",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            LinearProgressIndicator(
                                progress = { (activeProgress.bytes.toFloat() / activeProgress.total.toFloat()).coerceIn(0f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(8.dp)
                                    .clip(RoundedCornerShape(999.dp)),
                                color = accent,
                                trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
                            )
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "${Formatter.formatFileSize(context, activeProgress.bytes)} / ${Formatter.formatFileSize(context, activeProgress.total)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    softWrap = false
                                )
                                Text(
                                    "剩余 ${formatEta(activeProgress.etaSec)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_tr_shield),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    "SHA-256 实时校验",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                        } else {
                            LinearProgressIndicator(
                                Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(999.dp)),
                                color = accent
                            )
                            Text(
                                message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        OutlinedButton(
                            onClick = { working?.cancel() },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                            shape = RoundedCornerShape(999.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            Text("取消本次传输", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            } else if (message.isNotBlank()) {
                val warnColor = if (lastError) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.secondary
                val doneEntry = if (!lastError) lastReceived else null
                TransferCard(
                    containerColor = warnColor.copy(alpha = 0.12f),
                    borderColor = warnColor.copy(alpha = 0.28f)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                painter = painterResource(if (lastError) R.drawable.ic_tr_warning else R.drawable.ic_tr_shield),
                                contentDescription = null,
                                tint = warnColor,
                                modifier = Modifier.size(20.dp)
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    if (lastError) "无法完成传输" else "已完成",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    if (lastError) "$message · 不会自动切换公网中转" else message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (lastError && lastSaveLocationError != null) {
                                val (saveOffer, saveLan, saveName) = checkNotNull(lastSaveLocationError)
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    OutlinedButton(
                                        onClick = {
                                            saving = saveOffer to saveLan
                                            relaunchCreate?.invoke(saveName to TransferFiles.resolveMimeType(saveName))
                                        },
                                        shape = RoundedCornerShape(999.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                    ) {
                                        Text("另存为", maxLines = 1)
                                    }
                                    TextButton(
                                        onClick = { tree.launch(null) },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                                    ) {
                                        Text("换目录", maxLines = 1)
                                    }
                                }
                            } else if (lastError && lastRetry != null) {
                                OutlinedButton(
                                    onClick = { lastRetry?.invoke() },
                                    shape = RoundedCornerShape(999.dp),
                                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                                ) {
                                    Text("重试")
                                }
                            }
                        }
                        if (doneEntry != null && doneEntry.uri.isNotBlank()) {
                            val doneUri = runCatching { Uri.parse(doneEntry.uri) }.getOrNull()
                            if (doneUri != null) {
                                var moreOpen by remember(doneEntry.id) { mutableStateOf(false) }
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Button(
                                        onClick = { requestOpenFile(doneUri, doneEntry.name, doneEntry.mime, chooser = false) },
                                        shape = RoundedCornerShape(999.dp),
                                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                                    ) {
                                        Text("打开", maxLines = 1)
                                    }
                                    OutlinedButton(
                                        onClick = { requestOpenFile(doneUri, doneEntry.name, doneEntry.mime, chooser = true) },
                                        shape = RoundedCornerShape(999.dp),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                                    ) {
                                        Text("打开方式", maxLines = 1)
                                    }
                                    Box {
                                        TextButton(onClick = { moreOpen = true }) {
                                            Text("更多", maxLines = 1)
                                        }
                                        DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                                            OpenAsCategory.entries.forEach { cat ->
                                                DropdownMenuItem(
                                                    text = { Text("以${cat.label}打开") },
                                                    onClick = {
                                                        moreOpen = false
                                                        requestOpenFile(doneUri, doneEntry.name, cat.mimeOverride ?: doneEntry.mime, chooser = true)
                                                    }
                                                )
                                            }
                                        }
                                    }
                                    if (pendingDoneList.isNotEmpty()) {
                                        TextButton(
                                            onClick = {
                                                scope.launch {
                                                    val now = System.currentTimeMillis()
                                                    var nextList = pendingDoneList
                                                    var okCount = 0
                                                    for (item in pendingDoneList) {
                                                        val ok = withContext(Dispatchers.IO) { exchange.completeById(item.id) }
                                                        if (ok) {
                                                            okCount++
                                                            nextList = nextList.filterNot { it.id == item.id }
                                                        } else {
                                                            nextList = TransferFiles.recordPendingDoneFailure(nextList, item.id, now)
                                                        }
                                                    }
                                                    pendingDoneList = nextList
                                                    TransferFiles.savePendingDone(prefs, nextList)
                                                    message = if (nextList.isEmpty()) {
                                                        "已完成 $okCount 项状态补报"
                                                    } else {
                                                        "已补报 $okCount 项，仍有 ${nextList.size} 项待同步（文件已安全保留）"
                                                    }
                                                }
                                            }
                                        ) {
                                            Text("补报(${pendingDoneList.size})", maxLines = 1)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 发送原文件卡片
            TransferCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("发送原文件", style = MaterialTheme.typography.titleLarge)
                        Text(
                            "直连失败不会自动切换公网中转",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Button(
                        onClick = { pick.launch(arrayOf("*/*")) },
                        enabled = working == null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Text(
                            if (picked == null) "选择照片、视频或文件" else "重新选择文件",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }

                    if (members.isNotEmpty()) {
                        val rows = members.chunked(2)
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            rows.forEach { pair ->
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    pair.forEach { member ->
                                        val mId = member.getString("id")
                                        val mName = member.getString("device")
                                        val online = member.optBoolean("online")
                                        val selected = (mId == selectedMemberId)
                                        val isMac = mName.lowercase().contains("mac")
                                        Surface(
                                            modifier = Modifier
                                                .weight(1f)
                                                .clip(RoundedCornerShape(14.dp))
                                                .clickable(enabled = working == null) { selectedMemberId = mId },
                                            shape = RoundedCornerShape(14.dp),
                                            color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                                            else MaterialTheme.colorScheme.surface,
                                            border = BorderStroke(
                                                if (selected) 1.5.dp else 1.dp,
                                                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                                            )
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 12.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(34.dp)
                                                        .clip(CircleShape)
                                                        .background(
                                                            if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                                            else MaterialTheme.colorScheme.surfaceContainerHigh
                                                        ),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Icon(
                                                        painter = painterResource(if (isMac) R.drawable.ic_tr_laptop else R.drawable.ic_tr_phone),
                                                        contentDescription = null,
                                                        tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                    Text(
                                                        mName,
                                                        style = MaterialTheme.typography.titleSmall,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                                    ) {
                                                        Box(
                                                            Modifier
                                                                .size(6.dp)
                                                                .clip(CircleShape)
                                                                .background(
                                                                    if (online) MaterialTheme.colorScheme.secondary
                                                                    else MaterialTheme.colorScheme.outline
                                                                )
                                                        )
                                                        Text(
                                                            if (online) "局域网可用" else "离线",
                                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp),
                                                            color = if (online) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                            maxLines = 1,
                                                            softWrap = false,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                                }
                            }
                        }

                        if (picked != null) {
                            val targetMember = members.firstOrNull { it.getString("id") == selectedMemberId } ?: members.first()
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_tr_doc),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        displayNameForUri(context, checkNotNull(picked)),
                                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(
                                        onClick = { sendToMember(checkNotNull(picked), targetMember) },
                                        enabled = working == null,
                                        shape = RoundedCornerShape(999.dp),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                                    ) {
                                        Text("发送", maxLines = 1)
                                    }
                                }
                            }
                        }
                    } else {
                        Text(
                            "当前房间暂无其他可发送设备",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // 紧凑接收位置条
            TransferCard(
                containerColor = MaterialTheme.colorScheme.surface,
                borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_tr_folder),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                    Text("接收位置", style = MaterialTheme.typography.titleSmall)
                    Text(
                        friendlyFolderName(folder),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (folder != null) {
                        TextButton(
                            onClick = {
                                val prevFolder = folder
                                prefs.edit().remove("folder").apply()
                                folder = null
                                if (prevFolder != null && !TransferFiles.folderIsStillReferenced(
                                        treeUri = prevFolder.toString(),
                                        keptEntries = history,
                                        activeFolderUri = null,
                                        inFlightTreeUris = activeTaskUris,
                                    )
                                ) {
                                    TransferFiles.releaseFolderPermission(resolver, prevFolder)
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                        ) {
                            Text("每次询问", maxLines = 1)
                        }
                    }
                    TextButton(
                        onClick = { tree.launch(folder) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text("更改", maxLines = 1)
                    }
                }
            }

            // 待接收文件列表
            Text("待接收文件", style = MaterialTheme.typography.titleMedium)
            if (incomingFiles.isEmpty() && reportItems.isEmpty()) {
                TransferCard(
                    containerColor = MaterialTheme.colorScheme.surface,
                    borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                ) {
                    Text(
                        "暂无待接收文件",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            incomingFiles.forEach { v ->
                val supportsLan2 = v.optInt("lan2", 0) == 1
                val hasLan = v.has("host")
                TransferCard(containerColor = MaterialTheme.colorScheme.surface) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    painter = painterResource(fileIconRes(v.safeName())),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    v.safeName(),
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    "${Formatter.formatFileSize(context, v.getLong("size"))} · 来自 ${v.getString("device")}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        if (hasLan) {
                            RouteBadge(if (supportsLan2) "局域网加密直连" else "局域网兼容模式", true)
                            Button(
                                onClick = { receive(v, true) },
                                enabled = working == null,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                                shape = RoundedCornerShape(999.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_tr_download),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text("局域网接收", style = MaterialTheme.typography.labelLarge)
                            }
                        } else {
                            RouteBadge("公网中转", false)
                        }

                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FilledTonalButton(
                                onClick = { receive(v, false) },
                                enabled = working == null,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 44.dp),
                                shape = RoundedCornerShape(999.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.14f),
                                    contentColor = MaterialTheme.colorScheme.tertiary
                                )
                            ) {
                                Text("中转接收", maxLines = 1, softWrap = false)
                            }
                            TextButton(
                                onClick = {
                                    task(title = v.safeName()) { exchange.cancel(v.getString("id")); "已拒绝该请求" }
                                },
                                enabled = working == null,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 44.dp)
                            ) {
                                Text("拒绝", color = MaterialTheme.colorScheme.error, maxLines = 1)
                            }
                        }
                    }
                }
            }

            reportItems.forEach { v ->
                TransferCard(containerColor = MaterialTheme.colorScheme.surface) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_tr_doc),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                        Column(Modifier.weight(1f)) {
                            Text(v.safeName(), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "诊断报告 · ${Formatter.formatFileSize(context, v.getLong("size"))}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = { receive(v, false) }, enabled = working == null) {
                            Text("下载报告")
                        }
                        if (v.getString("from") == exchange.me) {
                            TextButton(
                                onClick = { task { exchange.cancel(v.getString("id")); "已删除" } },
                                enabled = working == null
                            ) {
                                Text("删除", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }

            // 本机最近传输记录（仅存本机，不上报服务器）
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("最近传输（仅本机）", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (historyEnabled) {
                            "最多 20 条 · ${HistoryRetention.fromDays(historyRetentionDays).label} · 仍受条数上限 · 不上传"
                        } else {
                            "已关闭保存记录"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Box {
                    TextButton(onClick = { historyMenuExpanded = true }) {
                        Text("记录设置", maxLines = 1)
                    }
                    DropdownMenu(expanded = historyMenuExpanded, onDismissRequest = { historyMenuExpanded = false }) {
                        DropdownMenuItem(
                            text = { Text(if (historyEnabled) "关闭保存记录" else "开启保存记录") },
                            onClick = {
                                historyMenuExpanded = false
                                historyEnabled = !historyEnabled
                                TransferFiles.setHistoryEnabled(prefs, historyEnabled)
                            }
                        )
                        HorizontalDivider()
                        HistoryRetention.entries.forEach { opt ->
                            DropdownMenuItem(
                                text = {
                                    Text(if (historyRetentionDays == opt.days) "✓ ${opt.label}" else opt.label)
                                },
                                onClick = {
                                    historyMenuExpanded = false
                                    historyRetentionDays = opt.days
                                    history = TransferFiles.setRetentionDays(
                                        prefs, opt.days,
                                        resolver = resolver,
                                        activeFolderUri = folder?.toString(),
                                        inFlightUris = activeTaskUris
                                    )
                                }
                            )
                        }
                        if (history.isNotEmpty()) {
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("清空记录（不删除原文件）", color = MaterialTheme.colorScheme.error) },
                                onClick = {
                                    historyMenuExpanded = false
                                    TransferFiles.clearHistory(
                                        prefs,
                                        resolver = resolver,
                                        activeFolderUri = folder?.toString(),
                                        inFlightUris = activeTaskUris
                                    )
                                    history = emptyList()
                                    lastReceived = null
                                }
                            )
                        }
                    }
                }
            }

            if (history.isEmpty()) {
                if (historyEnabled) {
                    TransferCard(
                        containerColor = MaterialTheme.colorScheme.surface,
                        borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                    ) {
                        Text(
                            "暂无本机传输记录",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    history.forEach { entry ->
                        val isReceive = entry.direction == "receive"
                        val uriStatus = if (isReceive) (uriStatusMap[entry.id] ?: TransferUriStatus.OK) else TransferUriStatus.OK
                        val canOpen = isReceive && uriStatus == TransferUriStatus.OK && entry.uri.isNotBlank()
                        var rowMenuOpen by remember(entry.id) { mutableStateOf(false) }
                        val shortRoute = when (entry.route) {
                            "lan2" -> "局域网"
                            "lan" -> "兼容直连"
                            "relay" -> "中转"
                            else -> "未知"
                        }
                        val statusTag = when (uriStatus) {
                            TransferUriStatus.MISSING -> " · 已删除"
                            TransferUriStatus.PERMISSION_LOST -> " · 无权限"
                            TransferUriStatus.OK -> ""
                        }
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    painter = painterResource(fileIconRes(entry.name)),
                                    contentDescription = null,
                                    tint = if (isReceive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                    Text(
                                        entry.name,
                                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        "${if (isReceive) "收" else "发"} · ${Formatter.formatFileSize(context, entry.size)} · $shortRoute · ${TransferFiles.formatClock(entry.timeMs)}$statusTag",
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                        color = if (uriStatus != TransferUriStatus.OK) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (canOpen) {
                                    val targetUri = Uri.parse(entry.uri)
                                    OutlinedButton(
                                        onClick = { requestOpenFile(targetUri, entry.name, entry.mime, chooser = false) },
                                        shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier.height(30.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                    ) {
                                        Text("打开", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                                    }
                                }
                                Box {
                                    TextButton(
                                        onClick = { rowMenuOpen = true },
                                        modifier = Modifier.height(30.dp),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                    ) {
                                        Text("更多", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                                    }
                                    DropdownMenu(expanded = rowMenuOpen, onDismissRequest = { rowMenuOpen = false }) {
                                        if (canOpen) {
                                            val targetUri = Uri.parse(entry.uri)
                                            DropdownMenuItem(
                                                text = { Text("打开方式…") },
                                                onClick = {
                                                    rowMenuOpen = false
                                                    requestOpenFile(targetUri, entry.name, entry.mime, chooser = true)
                                                }
                                            )
                                            HorizontalDivider()
                                            OpenAsCategory.entries.forEach { cat ->
                                                DropdownMenuItem(
                                                    text = { Text("以${cat.label}打开") },
                                                    onClick = {
                                                        rowMenuOpen = false
                                                        requestOpenFile(targetUri, entry.name, cat.mimeOverride ?: entry.mime, chooser = true)
                                                    }
                                                )
                                            }
                                            HorizontalDivider()
                                        }
                                        DropdownMenuItem(
                                            text = { Text("移除记录", color = MaterialTheme.colorScheme.error) },
                                            onClick = {
                                                rowMenuOpen = false
                                                history = TransferFiles.removeHistoryEntry(
                                                    prefs, entry.id,
                                                    resolver = resolver,
                                                    activeFolderUri = folder?.toString(),
                                                    inFlightUris = activeTaskUris
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
        }
    }

    pendingExecutableOpen?.let { (uri, mimeSpec) ->
        AlertDialog(
            onDismissRequest = { pendingExecutableOpen = null },
            title = { Text("确认交给系统打开？") },
            text = { Text("此文件可能是安装包或脚本。剪贴桥不会自动安装或申请安装权限，仅在你确认来源可信时交给系统处理。") },
            confirmButton = {
                TextButton(onClick = {
                    pendingExecutableOpen = null
                    val err = if (mimeSpec.startsWith("CHOOSER:")) {
                        TransferFiles.openWithChooser(context, uri, mimeSpec.removePrefix("CHOOSER:"))
                    } else {
                        TransferFiles.openWithDefault(context, uri, mimeSpec)
                    }
                    if (err != null) {
                        message = err
                        lastError = true
                    }
                }) { Text("继续") }
            },
            dismissButton = {
                TextButton(onClick = { pendingExecutableOpen = null }) { Text("取消") }
            }
        )
    }

    // 收到文件请求底部弹窗（对齐 Stitch V3）
    val incomingSheet = sheetOffer
    if (incomingSheet != null) {
        val supportsLan2 = incomingSheet.optInt("lan2", 0) == 1
        val hasLan = incomingSheet.has("host")
        ModalBottomSheet(
            onDismissRequest = { sheetOffer = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    "${incomingSheet.getString("device")} 想发送文件",
                    style = MaterialTheme.typography.headlineSmall
                )
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                painter = painterResource(fileIconRes(incomingSheet.safeName())),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                incomingSheet.safeName(),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                Formatter.formatFileSize(context, incomingSheet.getLong("size")),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            RouteBadge(
                                if (hasLan) (if (supportsLan2) "局域网加密直连" else "局域网兼容模式") else "公网中转",
                                hasLan
                            )
                        }
                    }
                }
                Text(
                    "直连失败不会自动切换公网中转，接收后自动校验 SHA-256。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (hasLan) {
                    Button(
                        onClick = { receive(incomingSheet, true) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 50.dp),
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_tr_download),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (supportsLan2) "局域网接收（加密直连）" else "局域网接收",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalButton(
                        onClick = { receive(incomingSheet, false) },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 46.dp),
                        shape = RoundedCornerShape(999.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.14f),
                            contentColor = MaterialTheme.colorScheme.tertiary
                        )
                    ) {
                        Text("通过公网中转接收", maxLines = 1, softWrap = false)
                    }
                    TextButton(
                        onClick = {
                            val id = incomingSheet.getString("id")
                            sheetOffer = null
                            task { exchange.cancel(id); "已拒绝该请求" }
                        },
                        modifier = Modifier.heightIn(min = 46.dp)
                    ) {
                        Text("拒绝", color = MaterialTheme.colorScheme.error, maxLines = 1)
                    }
                }
            }
        }
    }

    if (prompt) AlertDialog(
        onDismissRequest = { prompt = false },
        title = { Text("共享给当前房间成员？") },
        text = { Text("报告包含最近的运行时间、状态和故障代码，不包含剪贴板内容。加密报告最多保留七天。") },
        confirmButton = {
            TextButton(onClick = {
                prompt = false
                task(title = "诊断报告", direction = "send", routeHint = "relay") {
                    exchange.shareReport()
                    "已共享诊断报告"
                }
            }) { Text("共享") }
        },
        dismissButton = { TextButton(onClick = { prompt = false }) { Text("取消") } }
    )
}
