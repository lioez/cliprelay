package com.loez.cliprelay

import android.content.*
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File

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
    sec < 60 -> "${sec}秒"
    else -> "${sec / 60}分${sec % 60}秒"
}

@Composable
internal fun TransferPage(shared: Uri?, back: () -> Unit) {
    val context = LocalContext.current
    val config = remember { ConfigStore(context).load() }
    val exchange = remember { FileExchange(context.applicationContext, config) }
    val prefs = remember { context.getSharedPreferences("transfer", Context.MODE_PRIVATE) }
    var folder by remember { mutableStateOf(prefs.getString("folder", null)?.let(Uri::parse)) }
    var incoming by remember { mutableStateOf(emptyList<JSONObject>()) }
    var members by remember { mutableStateOf(emptyList<JSONObject>()) }
    var picked by remember { mutableStateOf(shared) }
    var message by remember { mutableStateOf("") }
    var progressState by remember { mutableStateOf<TransferProgress?>(null) }
    var lastError by remember { mutableStateOf(false) }
    var lastRetry by remember { mutableStateOf<(() -> Unit)?>(null) }
    var offline by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf<Job?>(null) }
    var prompt by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf<Pair<JSONObject, Boolean>?>(null) }
    val scope = rememberCoroutineScope()
    val resolver = context.contentResolver

    fun task(retry: (() -> Unit)? = null, action: suspend () -> String) {
        if (working != null) return
        message = "正在处理…"
        progressState = null
        lastError = false
        lastRetry = retry
        working = scope.launch {
            try {
                message = withContext(Dispatchers.IO) { action() }
                lastRetry = null
            } catch (_: CancellationException) {
                message = "已取消，可重新发起或重试"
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
                    else -> "未完成：${e.message ?: "请检查连接与存储权限"}。直连失败不会自动切换公网中转。"
                }
                lastError = true
            } finally {
                working = null
            }
        }
    }

    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) runCatching {
            resolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            prefs.edit().putString("folder", uri.toString()).apply()
            folder = uri
        }.onFailure { message = "未获得文件夹写入权限，请重新选择。" }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) picked = it }

    fun save(v: JSONObject, lan: Boolean, destination: Uri?) {
        val treeUri = folder
        val retryAction: () -> Unit = { save(v, lan, destination) }
        task(retry = retryAction) {
            var createdUri: Uri? = destination
            val canDirect = (v.getString("to").isNotEmpty() && (destination != null || treeUri != null))
            val openDirect: (() -> java.io.OutputStream)? = if (canDirect) {
                {
                    val target = destination ?: checkNotNull(treeUri).let {
                        val parent = DocumentsContract.buildDocumentUriUsingTree(it, DocumentsContract.getTreeDocumentId(it))
                        checkNotNull(DocumentsContract.createDocument(resolver, parent, "application/octet-stream", v.safeName()))
                            .also { made -> createdUri = made }
                    }
                    checkNotNull(resolver.openOutputStream(target, "w"))
                }
            } else null
            val cleanupDirect: (() -> Unit)? = if (canDirect) {
                {
                    val target = createdUri
                    if (target != null) runCatching { DocumentsContract.deleteDocument(resolver, target) }
                }
            } else null

            val (cacheFile, wroteDirect) = exchange.receive(
                v, lan,
                openDirectOutput = openDirect,
                cleanupDirectOutput = cleanupDirect,
            ) { st ->
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    progressState = st
                    message = st.detail
                }
            }

            if (!wroteDirect && cacheFile != null) {
                val target = destination ?: checkNotNull(treeUri).let {
                    val parent = DocumentsContract.buildDocumentUriUsingTree(it, DocumentsContract.getTreeDocumentId(it))
                    checkNotNull(DocumentsContract.createDocument(resolver, parent, "application/octet-stream", v.safeName()))
                }
                try {
                    checkNotNull(resolver.openOutputStream(target, "w")).use { out ->
                        cacheFile.inputStream().buffered(512 * 1024).use { it.copyTo(out, 512 * 1024) }
                    }
                } catch (e: Exception) {
                    runCatching { DocumentsContract.deleteDocument(resolver, target) }
                    throw e
                }
                cacheFile.delete()
            }
            exchange.complete(v)
            val via = routeLabel(progressState?.route.orEmpty()).ifBlank { if (lan) "局域网" else "公网中转" }
            "已保存 ${v.safeName()}（$via）"
        }
    }

    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { dest ->
        val choice = saving
        saving = null
        if (choice != null && dest != null) save(choice.first, choice.second, dest)
    }

    fun receive(item: JSONObject, lan: Boolean) {
        if (folder != null) save(item, lan, null)
        else {
            saving = item to lan
            create.launch(item.safeName())
        }
    }

    LaunchedEffect(config) {
        if (config.managedRoomId == null) {
            message = "请先在剪贴桥首页加入房间"
            return@LaunchedEffect
        }
        while (isActive) {
            try {
                val info = ManagedRooms.request(ManagedRooms.endpoint(config), "info", config.token)
                val all = info.getJSONArray("members")
                members = (0 until all.length()).map { all.getJSONObject(it) }.filter { it.getString("id") != exchange.me }
                incoming = withContext(Dispatchers.IO) { exchange.inbox() }
                offline = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                offline = true
                incoming = emptyList()
            }
            delay(5000)
        }
    }

    PageScaffold("文件传输", back) { modifier ->
        Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (offline) Text("暂时无法获取请求，请确认中转支持文件传输。")

            val activeProgress = progressState
            if (working != null || message.isNotBlank()) {
                SettingsCard {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val badge = activeProgress?.let { routeLabel(it.route) }.orEmpty()
                        if (badge.isNotBlank()) {
                            Text(
                                badge,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (activeProgress?.route?.startsWith("lan") == true) {
                                    MaterialTheme.colorScheme.secondary
                                } else {
                                    MaterialTheme.colorScheme.tertiary
                                }
                            )
                        }
                        if (message.isNotBlank()) {
                            Text(
                                message,
                                color = if (lastError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                            )
                        }
                        if (working != null) {
                            if (activeProgress != null && activeProgress.total > 0 && activeProgress.phase == "transfer") {
                                val fraction = (activeProgress.bytes.toFloat() / activeProgress.total.toFloat()).coerceIn(0f, 1f)
                                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                                Text(
                                    "${Formatter.formatFileSize(context, activeProgress.bytes)} / ${Formatter.formatFileSize(context, activeProgress.total)}" +
                                        " · ${formatSpeed(activeProgress.bps)} · 剩余 ${formatEta(activeProgress.etaSec)}",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            } else {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                            TextButton(onClick = { working?.cancel() }) { Text("取消本次传输") }
                        } else if (lastError && lastRetry != null) {
                            TextButton(onClick = { lastRetry?.invoke() }) { Text("重试") }
                        }
                    }
                }
            }

            SettingsCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("发送原文件", style = MaterialTheme.typography.titleMedium)
                    Text("对方确认后才发送。同网优先加密直连，直连失败不会自动切换公网中转。", style = MaterialTheme.typography.bodySmall)
                    Button(onClick = { pick.launch(arrayOf("*/*")) }, enabled = working == null) {
                        Text(if (picked == null) "选择照片、视频或文件" else "重新选择文件")
                    }
                    if (picked != null) {
                        Text("选择接收设备")
                        members.forEach { member ->
                            val memberId = member.getString("id")
                            OutlinedButton(onClick = {
                                val uri = checkNotNull(picked)
                                fun launchSend() {
                                    task(retry = { launchSend() }) {
                                        exchange.send(uri, memberId) { st ->
                                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                                progressState = st
                                                message = st.detail
                                            }
                                        }
                                        val via = routeLabel(progressState?.route.orEmpty()).ifBlank { "完成" }
                                        "对方已接收文件（$via）"
                                    }
                                }
                                launchSend()
                            }, enabled = working == null) {
                                Text(member.getString("device") + if (member.optBoolean("online")) " · 在线" else " · 离线")
                            }
                        }
                    }
                }
            }

            SettingsCard {
                Column(Modifier.padding(16.dp)) {
                    Text("接收位置", style = MaterialTheme.typography.titleMedium)
                    Text(folder?.let { DocumentsContract.getTreeDocumentId(it) } ?: "每次接收时选择保存位置", style = MaterialTheme.typography.bodySmall)
                    Row {
                        TextButton(onClick = { tree.launch(folder) }) { Text("设置默认文件夹") }
                        if (folder != null) TextButton(onClick = {
                            prefs.edit().remove("folder").apply()
                            folder = null
                        }) { Text("每次询问") }
                    }
                }
            }

            Text("待接收与共享报告", style = MaterialTheme.typography.titleMedium)
            if (incoming.isEmpty()) Text("暂无文件", style = MaterialTheme.typography.bodyMedium)
            incoming.forEach { v ->
                val report = v.getString("to").isEmpty()
                val supportsLan2 = v.optInt("lan2", 0) == 1
                SettingsCard {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(v.safeName(), style = MaterialTheme.typography.titleMedium)
                        Text(
                            v.getString("device") + " · " + Formatter.formatFileSize(context, v.getLong("size")) +
                                if (!report && v.has("host")) (if (supportsLan2) " · 支持局域网加密直连" else " · 支持局域网兼容接收") else ""
                        )
                        if (!report && v.has("host")) {
                            Button(onClick = { receive(v, true) }, enabled = working == null) {
                                Text(if (supportsLan2) "局域网接收（加密直连）" else "局域网接收")
                            }
                        }
                        Row {
                            TextButton(onClick = { receive(v, false) }, enabled = working == null) {
                                Text(if (report) "下载报告" else "通过公网中转接收")
                            }
                            if (!report || v.getString("from") == exchange.me) {
                                TextButton(onClick = {
                                    task { exchange.cancel(v.getString("id")); "已处理" }
                                }, enabled = working == null) {
                                    Text(if (report) "删除" else "拒绝")
                                }
                            }
                        }
                    }
                }
            }
            OutlinedButton(onClick = { prompt = true }, enabled = working == null) { Text("共享诊断报告") }
        }
    }

    if (prompt) AlertDialog(
        onDismissRequest = { prompt = false },
        title = { Text("共享给当前房间成员？") },
        text = { Text("报告包含最近的运行时间、状态和故障代码，不包含剪贴板内容。加密报告最多保留七天。") },
        confirmButton = {
            TextButton(onClick = {
                prompt = false
                task { exchange.shareReport(); "已共享诊断报告" }
            }) { Text("共享") }
        },
        dismissButton = { TextButton(onClick = { prompt = false }) { Text("取消") } }
    )
}
