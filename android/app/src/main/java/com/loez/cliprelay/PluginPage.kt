package com.loez.cliprelay

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*

@Composable
internal fun PluginPage(
    back: () -> Unit,
    embedded: Boolean = false,
    initialDetailId: String? = null,
    onOpenDetail: ((String) -> Unit)? = null
) {
    val c = LocalContext.current
    val store = remember { Plugins(c) }
    val catalog = remember { store.catalog().associateBy { Plugin.verify(it).id } }
    var installed by remember { mutableStateOf(store.installed()) }
    val hidden by NetworkSession.hidden.collectAsStateWithLifecycle()
    val state by NetworkSession.state.collectAsStateWithLifecycle()
    var market by remember { mutableStateOf(installed.isEmpty()) }
    var detailId by remember(initialDetailId) { mutableStateOf(initialDetailId) }
    var status by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<ByteArray?>(null) }
    var start by remember { mutableStateOf<Plugin?>(null) }
    var remove by remember { mutableStateOf<Plugin?>(null) }
    var clear by remember { mutableStateOf<Plugin?>(null) }
    var export by remember { mutableStateOf<Plugin?>(null) }
    var report by remember { mutableStateOf<String?>(null) }
    var journal by remember { mutableStateOf<Plugin?>(null) }
    var logText by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    val activeDetail = installed.firstOrNull { it.id == detailId }
    BackHandler(enabled = activeDetail != null && initialDetailId == null) { detailId = null }

    val logSaver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val copy = logText
        if (uri != null) scope.launch {
            status = withContext(Dispatchers.IO) {
                runCatching {
                    checkNotNull(c.contentResolver.openOutputStream(uri)).bufferedWriter().use { it.write(copy) }
                    "已导出运行日志"
                }.getOrDefault("日志导出失败")
            }
            journal = null
        }
    }
    journal?.let { item ->
        AlertDialog(
            onDismissRequest = { journal = null },
            title = { Text("运行日志") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("最近 200 条 · 新记录在前", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        logText.ifBlank { "暂无日志" },
                        Modifier.weight(1f, false).verticalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            dismissButton = { TextButton({ journal = null }) { Text("关闭") } },
            confirmButton = {
                Row {
                    TextButton({ logText = PluginLog.read(c, item.id) }) { Text("刷新") }
                    TextButton(
                        { logSaver.launch("${item.id}-log-${System.currentTimeMillis()}.txt") },
                        enabled = logText.isNotBlank()
                    ) { Text("导出日志") }
                }
            }
        )
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            pending = withContext(Dispatchers.IO) {
                runCatching { c.contentResolver.openInputStream(uri)?.use(store::read) }.getOrNull()
            }
            if (pending == null) status = "无法导入，请检查签名、文件大小与接口版本"
        }
    }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val item = export
        if (uri != null && item != null) scope.launch {
            status = withContext(Dispatchers.IO) {
                runCatching {
                    checkNotNull(c.contentResolver.openOutputStream(uri)).use { out ->
                        NetworkSession.file(c, item).inputStream().use { it.copyTo(out) }
                    }
                    "已导出连接记录"
                }.getOrDefault("导出失败，请检查存储空间")
            }
        }
    }
    pending?.let { raw ->
        val p = Plugin.verify(raw)
        ConfirmAction(
            "安装 ${p.title} v${p.version}？",
            "签名已验证。需要连接元数据权限，安装后默认关闭。",
            "安装",
            { pending = null },
            {
                pending = null
                if (state.id == p.id) status = "请先停止运行中的插件"
                else if (runCatching { store.install(raw) }.isSuccess) {
                    PluginLog.event(c, p.id, "签名验证通过，已安装 v${p.version}")
                    installed = store.installed()
                    status = "已安装 · 请单独授权启用"
                    market = false
                } else status = "已安装相同或更高版本，或插件数量已达上限"
            }
        )
    }
    start?.let { p ->
        ConfirmAction(
            "允许${p.title}采集？",
            "使用电脑激活后，记录全机应用 UID、目标 IP、端口、网络和连接状态。仅保存在本机，不读取通信内容。最长 ${p.days} 天，停止同步时结束。",
            "允许并等待激活",
            { start = null },
            {
                start = null
                status = ""
                NetworkSession.start(c, p)
            }
        )
    }
    remove?.let { p ->
        ConfirmAction(
            "卸载${p.title}？",
            "将同时删除这个插件的本地记录。",
            "卸载",
            { remove = null },
            {
                remove = null
                val file = NetworkSession.file(c, p)
                if (!file.exists() || file.delete()) {
                    PluginLog.clear(c, p.id)
                    store.remove(p)
                    installed = store.installed()
                    detailId = null
                    status = "已卸载"
                    if (installed.isEmpty()) market = true
                } else status = "删除记录失败，未卸载"
            }
        )
    }
    clear?.let { p ->
        ConfirmAction(
            "清空本地记录？",
            "已导出的文件不会受影响。",
            "清空",
            { clear = null },
            {
                clear = null
                status = if (NetworkSession.file(c, p).delete()) "已清空" else "清空失败"
            }
        )
    }
    report?.let { body ->
        AlertDialog(
            onDismissRequest = { report = null },
            title = { Text("最近连接 · 最多 50 条") },
            text = { Text(body, Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall) },
            confirmButton = { TextButton({ report = null }) { Text("关闭") } }
        )
    }

    // Independent V2 Plugin Detail view
    if (activeDetail != null) {
        val p = activeDetail
        val selected = state.id == p.id
        val path = NetworkSession.file(c, p)
        val usedBytes = path.length()
        val quotaBytes = 64L * 1024L * 1024L
        val quotaFraction = (usedBytes.toFloat() / quotaBytes.toFloat()).coerceIn(0f, 1f)

        val closeDetail: () -> Unit = {
            if (initialDetailId != null) back() else detailId = null
        }
        PageScaffold(p.title, closeDetail) { modifier ->
            Column(
                modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                TonalSection {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Box(
                            Modifier.size(44.dp).clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            LinearPluginIcon(MaterialTheme.colorScheme.onPrimaryContainer)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(p.title, style = MaterialTheme.typography.titleLarge)
                            Text(
                                "v${p.version} · 官方签名 · 仅本机",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = selected,
                            enabled = selected || state.id.isEmpty(),
                            onCheckedChange = { enable ->
                                if (enable) start = p else NetworkSession.stop()
                            }
                        )
                    }
                }

                if (status.isNotEmpty()) {
                    Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                if (selected && state.message.isNotEmpty()) {
                    TonalSection(color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(state.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                            if (state.samples > 0) {
                                Text(
                                    "采样 ${state.samples} 次 · 当前 ${state.sockets} 条连接 · tun0 ${if (state.vpn) "开" else "关"}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                TextButton({ NetworkSession.showNotice(c, hidden) }) {
                                    Text(if (hidden) "恢复采集通知" else "隐藏通知，继续采集")
                                }
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("存储配额")
                    TonalSection {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            LinearProgressIndicator(
                                progress = { quotaFraction },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                "${(usedBytes + 1023) / 1024} KiB / 64 MiB · 最长保留 ${p.days} 天",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("采集配置")
                    TonalSection {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("亮屏 ${p.active} 秒 · 熄屏 ${p.idle} 秒", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "低电量降频 · 深度休眠暂停",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("运行与数据")
                    TonalSection {
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .clickable { logText = PluginLog.read(c, p.id); journal = p }
                                .heightIn(min = 56.dp)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("运行日志", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                            Text("›", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        HairlineDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilledTonalButton(
                                onClick = {
                                    scope.launch {
                                        report = withContext(Dispatchers.IO) {
                                            runCatching { recentConnections(c, path) }.getOrDefault("读取失败")
                                        }
                                    }
                                },
                                enabled = path.length() > 0,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                            ) { Text("查看连接") }
                            OutlinedButton(
                                onClick = { export = p; saver.launch("${p.id}-${System.currentTimeMillis()}.csv") },
                                enabled = path.length() > 0,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                            ) { Text("导出 CSV") }
                        }
                        if (!selected) {
                            HairlineDivider()
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                TextButton(
                                    onClick = { clear = p },
                                    enabled = path.exists(),
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                ) { Text("清空记录") }
                                TextButton(
                                    onClick = { remove = p },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                ) { Text("卸载插件", color = MaterialTheme.colorScheme.error) }
                            }
                        }
                    }
                }

                Text(
                    "插件不读取剪贴板内容、房间凭据或加密口令。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }
        }
        return
    }

    // Compact V2 Plugin List view
    val listBody: @Composable (Modifier) -> Unit = { modifier ->
        Column(
            modifier = if (embedded) modifier else modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(!market, { market = false }, { Text("已安装 ${installed.size}", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false) })
                    FilterChip(market, { market = true }, { Text("插件市场", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false) })
                }
                TextButton({ picker.launch(arrayOf("*/*")) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("本地导入", style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false)
                }
            }
            if (status.isNotEmpty()) {
                Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            if (state.id.isEmpty() && state.message.isNotEmpty()) {
                Text(state.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val items = if (market) catalog.values.map { Plugin.verify(it) } else installed
            if (items.isEmpty()) {
                TonalSection {
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 36.dp, horizontal = 20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("还没有安装插件", style = MaterialTheme.typography.titleMedium)
                        TextButton({ market = true }) { Text("浏览插件市场") }
                    }
                }
            } else {
                TonalSection {
                    items.forEachIndexed { index, p ->
                        if (index > 0) HairlineDivider()
                        val selected = state.id == p.id
                        val newer = installed.none { it.id == p.id && it.version >= p.version }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !market) {
                                    if (onOpenDetail != null) onOpenDetail(p.id) else detailId = p.id
                                }
                                .heightIn(min = 72.dp)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                Modifier.size(40.dp).clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                LinearPluginIcon(MaterialTheme.colorScheme.onPrimaryContainer, iconSize = 20.dp)
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(p.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "v${p.version} · 官方签名 · 仅本机",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (market) {
                                FilledTonalButton(
                                    onClick = { pending = catalog[p.id] },
                                    enabled = newer,
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) { Text(if (newer) "获取" else "已安装", maxLines = 1, softWrap = false) }
                            } else {
                                Switch(
                                    checked = selected,
                                    enabled = selected || state.id.isEmpty(),
                                    onCheckedChange = { enable ->
                                        if (enable) start = p else NetworkSession.stop()
                                    }
                                )
                            }
                        }
                    }
                }
            }
            Text(
                if (market) "官方离线目录 · 支持导入新版 .crp" else "点按插件行查看配额、日志与导出",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
    }
    if (embedded) {
        listBody(Modifier.fillMaxWidth())
    } else {
        PageScaffold("插件", back, content = listBody)
    }
}

private fun recentConnections(c: android.content.Context, file: java.io.File): String {
    val names = mutableMapOf<Int, String>()
    return java.io.RandomAccessFile(file, "r").use { f ->
        val bytes = ByteArray(f.length().coerceAtMost(65536).toInt())
        f.seek(f.length() - bytes.size)
        f.readFully(bytes)
        bytes.decodeToString().lines().asReversed().asSequence().mapNotNull { line ->
            val a = line.split(',')
            if (a.size != 12 || a[3] !in listOf("snapshot", "add")) return@mapNotNull null
            val uid = a[4].toIntOrNull() ?: return@mapNotNull null
            val name = names.getOrPut(uid) {
                c.packageManager.getPackagesForUid(uid)?.takeIf { it.size == 1 }?.first() ?: "UID $uid"
            }
            "$name\n${a[5]}  ${a[6]}  ·  ${a[7]}  ·  重传 ${a[9]}"
        }.distinct().take(50).joinToString("\n\n").ifEmpty { "暂无可显示的连接" }
    }
}
