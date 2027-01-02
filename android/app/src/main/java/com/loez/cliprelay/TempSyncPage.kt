package com.loez.cliprelay

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.MediaStore
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * M3-2 / M3-3 / M3-4: Native Android temporary-room sync page.
 *
 * Strictly isolated from persistent RelayService rooms. Every manual copy
 * marks its hash in [TempClipGuard] BEFORE writing to the OS clipboard so
 * persistent watchers (listener, USB, Shizuku, overlay) never re-broadcast it.
 */
@Composable
fun TempSyncDialogContent(
    configuredServer: String?,
    configuredV2Bearer: String?,
    deviceName: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val client = remember(deviceName) { TempSessionClient(deviceName) }
    val ui by client.state.collectAsState()

    val accent = MaterialTheme.colorScheme.primary
    val accentSoft = MaterialTheme.colorScheme.primaryContainer
    val pageBg = MaterialTheme.colorScheme.background
    val cardBg = MaterialTheme.colorScheme.surfaceContainerLow
    val cardBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
    val cardBorder = BorderStroke(1.dp, cardBorderColor)
    val wheelHighlight = MaterialTheme.colorScheme.surfaceContainerHighest
    val primaryBtnColors = ButtonDefaults.buttonColors(
        containerColor = accent,
        contentColor = MaterialTheme.colorScheme.onPrimary,
    )

    var selectedMinutes by remember { mutableIntStateOf(30) }
    var shortCodeInput by remember { mutableStateOf("") }
    var serverInput by remember { mutableStateOf(configuredServer.orEmpty()) }
    var showServerField by remember { mutableStateOf(configuredServer.isNullOrBlank()) }
    var draftText by remember { mutableStateOf("") }
    var tickNow by remember { mutableLongStateOf(System.currentTimeMillis()) }

    BackHandler {
        client.endSession("page_closed")
        onDismiss()
    }

    DisposableEffect(Unit) {
        onDispose { client.endSession("page_closed") }
    }

    LaunchedEffect(ui.phase) {
        while (ui.phase == TempUiPhase.CONNECTED || ui.phase == TempUiPhase.HOST_CODE_WAITING || ui.phase == TempUiPhase.FROZEN) {
            tickNow = client.nowMs()
            delay(1000)
        }
    }

    val qrLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val raw = res.data?.getStringExtra(QrScannerActivity.EXTRA_QR_TEXT).orEmpty()
            if (raw.isNotBlank()) {
                client.reviewQr(raw, configuredServer)
            }
        }
    }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            runCatching {
                val mime = context.contentResolver.getType(uri)
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (bytes != null) client.sendImage(bytes, mime)
            }.onFailure {
                Toast.makeText(context, "读取图片失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun copyIsolated(text: String) {
        TempClipGuard.markTempCopy(ClipboardIO.hashText(text))
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("cliprelay-temp", text))
        Toast.makeText(context, "已复制（已隔离，不会发往常驻房间）", Toast.LENGTH_SHORT).show()
    }

    fun copyIsolatedImage(bytes: ByteArray, mime: String, id: String) {
        runCatching {
            val ext = when (mime) {
                "image/jpeg" -> "jpg"
                "image/webp" -> "webp"
                else -> "png"
            }
            val dir = File(context.cacheDir, "temp-copy").apply { mkdirs() }
            val file = File(dir, "cliprelay-temp-${id.take(8)}.$ext")
            file.writeBytes(bytes)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            TempClipGuard.markTempCopy(ClipCrypto.hex(ClipCrypto.sha256(bytes)))
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newUri(context.contentResolver, "cliprelay-temp-image", uri))
            Toast.makeText(context, "已复制图片（已隔离）", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(context, "复制图片失败：${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    fun saveImageToGallery(bytes: ByteArray, mime: String, id: String) {
        runCatching {
            val ext = when (mime) {
                "image/jpeg" -> "jpg"
                "image/webp" -> "webp"
                else -> "png"
            }
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "ClipRelay-${id.take(8)}.$ext")
                put(MediaStore.Images.Media.MIME_TYPE, mime)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ClipRelay")
                }
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("无法创建相册条目")
            resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("无法写入相册")
            Toast.makeText(context, "已保存到相册 Pictures/ClipRelay", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(context, "保存失败：${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(pageBg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = cardBorder,
                    modifier = Modifier.size(34.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(id = R.drawable.relay_mark),
                            contentDescription = "剪贴桥",
                            tint = Color.Unspecified,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                Column {
                    Text("临时互传", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "手动收发 · 与常驻房间隔离",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (ui.notice.isNotBlank()) {
            Surface(
                color = accentSoft,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, accent.copy(alpha = 0.25f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    ui.notice,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        when (ui.phase) {
            TempUiPhase.IDLE -> {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Button(
                        onClick = { qrLauncher.launch(Intent(context, QrScannerActivity::class.java)) },
                        modifier = Modifier.fillMaxWidth().height(66.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = primaryBtnColors,
                    ) {
                        Text("扫一扫连接电脑", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    }

                    TempOrDivider(cardBorderColor)

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = cardBg),
                        border = cardBorder,
                    ) {
                        Column(
                            Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("发起连接码", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text(
                                    formatTempDuration(selectedMinutes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = accent,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            IosDurationWheelPicker(
                                totalMinutes = selectedMinutes,
                                onMinutesChange = { selectedMinutes = it },
                                surfaceColor = cardBg,
                                highlightColor = wheelHighlight,
                                textColor = MaterialTheme.colorScheme.onSurface,
                                accentColor = accent,
                            )
                            if (showServerField) {
                                OutlinedTextField(
                                    value = serverInput,
                                    onValueChange = { serverInput = it },
                                    label = { Text("中转服务器地址") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "服务器：${TempProtocol.normalizeOrigin(serverInput).ifBlank { "未设置" }.removePrefix("https://").removePrefix("http://")}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    TextButton(
                                        onClick = { showServerField = true },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    ) { Text("修改", color = accent, style = MaterialTheme.typography.bodySmall) }
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    client.startHostCode(
                                        serverInput,
                                        TempProtocol.Preset.CUSTOM,
                                        selectedMinutes * 60_000L,
                                        null,
                                        configuredServer,
                                        configuredV2Bearer,
                                    )
                                },
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, accent.copy(alpha = 0.5f)),
                                modifier = Modifier.fillMaxWidth().height(40.dp),
                            ) { Text("生成六位连接码", color = accent, fontWeight = FontWeight.Medium) }
                        }
                    }

                    TempOrDivider(cardBorderColor)

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = cardBg),
                        border = cardBorder,
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("输入六位连接码加入", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "不便扫码的设备，可输入对端六位码",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedTextField(
                                value = shortCodeInput,
                                onValueChange = { shortCodeInput = TempProtocol.normalizeShortCode(it).filter(Char::isDigit).take(6) },
                                placeholder = {
                                    Text(
                                        "例如 004291",
                                        modifier = Modifier.fillMaxWidth(),
                                        textAlign = TextAlign.Center,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f),
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Normal,
                                        letterSpacing = 2.sp,
                                    )
                                },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                textStyle = MaterialTheme.typography.titleLarge.copy(
                                    fontFamily = FontFamily.Monospace,
                                    letterSpacing = 6.sp,
                                    textAlign = TextAlign.Center,
                                    fontWeight = FontWeight.Bold,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button(
                                onClick = { client.joinShortCode(serverInput, shortCodeInput) },
                                enabled = shortCodeInput.length == 6 && serverInput.isNotBlank(),
                                shape = RoundedCornerShape(12.dp),
                                colors = primaryBtnColors,
                                modifier = Modifier.fillMaxWidth().height(44.dp),
                            ) { Text("连接") }
                        }
                    }

                    Text(
                        "仅内存暂存，关闭即清空",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 8.dp),
                    )
                }
            }

            TempUiPhase.QR_REVIEW -> {
                val invite = ui.pendingQr
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = cardBg),
                    border = cardBorder,
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("确认授权目标网页", style = MaterialTheme.typography.titleMedium)
                        Text("服务器：${ui.serverOrigin}", fontFamily = FontFamily.Monospace)
                        if (ui.foreignServerWarning) {
                            Surface(
                                color = MaterialTheme.colorScheme.errorContainer,
                                shape = RoundedCornerShape(8.dp),
                            ) {
                                Text(
                                    "注意：此二维码指向陌生服务器，不会发送你的常驻房间凭据。",
                                    modifier = Modifier.padding(10.dp),
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        IosDurationWheelPicker(
                            totalMinutes = selectedMinutes,
                            onMinutesChange = { selectedMinutes = it },
                            surfaceColor = cardBg,
                            highlightColor = wheelHighlight,
                            textColor = MaterialTheme.colorScheme.onSurface,
                            accentColor = accent,
                        )
                        Text(
                            "有效时长：${formatTempDuration(selectedMinutes)}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = accent,
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Center,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { client.resetToIdle() }, modifier = Modifier.weight(1f)) {
                                Text("取消")
                            }
                            Button(
                                onClick = {
                                    if (invite != null) {
                                        client.approveQr(
                                            invite,
                                            TempProtocol.Preset.CUSTOM,
                                            selectedMinutes * 60_000L,
                                            null,
                                            configuredServer,
                                            configuredV2Bearer,
                                        )
                                    }
                                },
                                colors = primaryBtnColors,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f),
                            ) { Text("批准并核对") }
                        }
                    }
                }
            }

            TempUiPhase.HOST_CODE_WAITING -> {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(16.dp).fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("六位连接码", style = MaterialTheme.typography.titleSmall)
                        Text(
                            ui.shortCode ?: "生成中",
                            fontSize = 36.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 6.sp,
                        )
                        if (ui.pendingJoins.isEmpty()) {
                            Text("请在电脑网页 /t 输入以上 6 位数字", style = MaterialTheme.typography.bodySmall)
                        } else {
                            ui.pendingJoins.forEach { j ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(j.deviceHint, style = MaterialTheme.typography.bodyMedium)
                                    Button(onClick = {
                                        client.approveHostJoin(
                                            j,
                                            TempProtocol.Preset.CUSTOM,
                                            selectedMinutes * 60_000L,
                                            null,
                                            configuredServer,
                                            configuredV2Bearer,
                                        )
                                    }) { Text("批准") }
                                }
                            }
                        }
                        OutlinedButton(onClick = { client.resetToIdle() }) { Text("取消") }
                    }
                }
            }

            TempUiPhase.JOINING -> {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("等待房主批准…", style = MaterialTheme.typography.titleMedium)
                        OutlinedButton(onClick = { client.resetToIdle() }) { Text("取消") }
                    }
                }
            }

            TempUiPhase.CONFIRMING -> {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = cardBg),
                    border = cardBorder,
                ) {
                    Column(
                        Modifier.padding(20.dp).fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text("请确认两端显示相同的四位核对码", style = MaterialTheme.typography.titleSmall)
                        Surface(
                            color = accentSoft,
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, accent.copy(alpha = 0.25f)),
                        ) {
                            Text(
                                ui.sas ?: "----",
                                fontSize = 38.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                color = accent,
                                letterSpacing = 8.sp,
                                modifier = Modifier.padding(horizontal = 24.dp, vertical = 10.dp),
                            )
                        }
                        Text("预设：${ui.preset.label}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { client.rejectSasMismatch() },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            ) { Text("不一致取消") }
                            if (!ui.userConfirmedSas) {
                                Button(
                                    onClick = { client.confirmSasMatch() },
                                    colors = primaryBtnColors,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f),
                                ) { Text("一致，继续") }
                            }
                        }
                    }
                }
            }

            TempUiPhase.CONNECTED -> {
                val remSec = ui.sessionExpiresAt?.let { ((it - tickNow) / 1000L).coerceAtLeast(0L) } ?: 0L
                val minPart = remSec / 60
                val secPart = remSec % 60
                Surface(
                    color = if (remSec in 1..300) MaterialTheme.colorScheme.tertiaryContainer else cardBg,
                    border = cardBorder,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("${ui.peerDevice} · 剩余 %02d:%02d".format(minPart, secPart), style = MaterialTheme.typography.labelLarge)
                            Text("${ui.messages.size}/20", style = MaterialTheme.typography.labelSmall)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val compact = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            OutlinedButton(onClick = { client.lockSession() }, contentPadding = compact) {
                                Text("锁定", maxLines = 1, softWrap = false)
                            }
                            if (ui.canUnlock) {
                                OutlinedButton(onClick = { client.extendSession(15 * 60_000L) }, contentPadding = compact) {
                                    Text("+15分钟", maxLines = 1, softWrap = false)
                                }
                            }
                            OutlinedButton(onClick = { client.clearMessages() }, contentPadding = compact) {
                                Text("清空", maxLines = 1, softWrap = false)
                            }
                            Button(
                                onClick = { client.endSession("host_end") },
                                contentPadding = compact,
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                            ) { Text("结束", maxLines = 1, softWrap = false) }
                        }
                    }
                }

                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(ui.messages, key = { it.id }) { m ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(containerColor = cardBg),
                            border = cardBorder,
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(m.senderLabel, style = MaterialTheme.typography.labelMedium)
                                    val st = when (m.status) {
                                        TempDeliveryStatus.DELIVERED -> "对端已收到"
                                        TempDeliveryStatus.SENT -> "已发送"
                                        TempDeliveryStatus.FAILED -> "失败"
                                        else -> ""
                                    }
                                    if (st.isNotEmpty()) Text(st, style = MaterialTheme.typography.labelSmall)
                                }
                                if (m.text != null) {
                                    Text(m.text, fontFamily = FontFamily.Monospace)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Button(
                                            onClick = { copyIsolated(m.text) },
                                            colors = primaryBtnColors,
                                            shape = RoundedCornerShape(10.dp),
                                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                        ) { Text("复制", maxLines = 1, softWrap = false) }
                                        TextButton(onClick = { client.deleteMessage(m.id) }) { Text("移除") }
                                    }
                                } else if (m.imageBytes != null) {
                                    val bmp = remember(m.id) {
                                        BitmapFactory.decodeByteArray(m.imageBytes, 0, m.imageBytes.size)
                                    }
                                    if (bmp != null) {
                                        Image(
                                            bitmap = bmp.asImageBitmap(),
                                            contentDescription = "临时图片",
                                            modifier = Modifier.fillMaxWidth().heightIn(max = 200.dp),
                                            contentScale = ContentScale.Fit,
                                        )
                                    }
                                    Text("${m.imageWidth}×${m.imageHeight} · ${(m.imageBytes.size / 1024).coerceAtLeast(1)} KiB", style = MaterialTheme.typography.labelSmall)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        val compact = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                        Button(
                                            onClick = { copyIsolatedImage(m.imageBytes, m.imageMime ?: "image/png", m.id) },
                                            colors = primaryBtnColors,
                                            shape = RoundedCornerShape(10.dp),
                                            contentPadding = compact,
                                        ) { Text("复制", maxLines = 1, softWrap = false) }
                                        OutlinedButton(
                                            onClick = { saveImageToGallery(m.imageBytes, m.imageMime ?: "image/png", m.id) },
                                            contentPadding = compact,
                                        ) { Text("保存到相册", maxLines = 1, softWrap = false) }
                                        TextButton(onClick = { client.deleteMessage(m.id) }) {
                                            Text("移除", maxLines = 1, softWrap = false)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = draftText,
                        onValueChange = { draftText = it },
                        label = { Text("输入要发送到临时房间的文字") },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 3,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { imagePicker.launch("image/*") }) { Text("图片") }
                        Spacer(Modifier.weight(1f))
                        Button(
                            onClick = {
                                if (draftText.isNotBlank()) {
                                    client.sendText(draftText)
                                    draftText = ""
                                }
                            },
                            enabled = draftText.isNotBlank(),
                            colors = primaryBtnColors,
                            shape = RoundedCornerShape(12.dp),
                        ) { Text("发送") }
                    }
                }
            }

            TempUiPhase.LOCKED -> {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("会话已锁定", style = MaterialTheme.typography.titleMedium)
                        Text("原文已隐藏，访客无法自行解锁。")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { client.endSession() }, modifier = Modifier.weight(1f)) {
                                Text("结束并清空")
                            }
                            if (ui.canUnlock) {
                                Button(onClick = { client.unlockSession() }, modifier = Modifier.weight(1f)) {
                                    Text("房主解锁")
                                }
                            }
                        }
                    }
                }
            }

            TempUiPhase.FROZEN -> {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("连接暂时中断", style = MaterialTheme.typography.titleMedium)
                        Text("正在等待网络恢复（最多 30 秒，不延长到期时间）。")
                        OutlinedButton(onClick = { client.endSession() }) { Text("立即结束") }
                    }
                }
            }

            TempUiPhase.EXPIRED, TempUiPhase.ENDED, TempUiPhase.ERROR -> {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            when (ui.phase) {
                                TempUiPhase.EXPIRED -> "会话已到期"
                                TempUiPhase.ENDED -> "会话已结束"
                                else -> "出错（${ui.errorCode}）"
                            },
                            style = MaterialTheme.typography.titleMedium,
                        )
                        if (ui.errorMessage.isNotBlank()) Text(ui.errorMessage)
                        Text(
                            "已复制到系统剪贴板或保存到相册的内容不会自动清除。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(onClick = { client.resetToIdle() }, modifier = Modifier.fillMaxWidth()) {
                            Text("重新配对")
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(4.dp))
    }
}

@Composable
private fun TempOrDivider(lineColor: Color) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(modifier = Modifier.weight(1f).height(1.dp).background(lineColor))
        Text(
            text = "或者",
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
        )
        Box(modifier = Modifier.weight(1f).height(1.dp).background(lineColor))
    }
}

private fun formatTempDuration(totalMinutes: Int): String {
    val clamped = totalMinutes.coerceIn(1, 720)
    val h = clamped / 60
    val m = clamped % 60
    return when {
        h == 0 -> "$m 分钟"
        m == 0 -> "$h 小时"
        else -> "$h 小时 $m 分钟"
    }
}

/**
 * iOS Clock / Alarm-inspired circular dual-column drum wheel picker (0–12 小时, 00–59 分钟).
 * Both columns loop seamlessly (59 → 00, 12 → 0); total duration clamps to 1–720 minutes.
 */
@Composable
private fun IosDurationWheelPicker(
    totalMinutes: Int,
    onMinutesChange: (Int) -> Unit,
    surfaceColor: Color,
    highlightColor: Color,
    textColor: Color,
    accentColor: Color,
) {
    val clamped = totalMinutes.coerceIn(1, 720)
    var hours by remember { mutableIntStateOf(clamped / 60) }
    var minutes by remember { mutableIntStateOf(clamped % 60) }

    LaunchedEffect(clamped) {
        if (hours * 60 + minutes != clamped) {
            hours = clamped / 60
            minutes = clamped % 60
        }
    }

    fun emitClamped(newH: Int, newM: Int) {
        var h = newH.coerceIn(0, 12)
        var m = newM.coerceIn(0, 59)
        if (h == 12 && m > 0) m = 0
        if (h == 0 && m == 0) m = 1
        hours = h
        minutes = m
        onMinutesChange(h * 60 + m)
    }

    val itemHeight = 32.dp
    val visibleCount = 3
    val wheelHeight = itemHeight * visibleCount

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(wheelHeight)
            .clip(RoundedCornerShape(14.dp)),
        contentAlignment = Alignment.Center,
    ) {
        // Centered iOS-style selection pill bar spanning both columns.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(itemHeight + 4.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(highlightColor),
        )

        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            IosWheelColumn(
                items = (0..12).toList(),
                selectedIndex = hours,
                onSelectedIndex = { emitClamped(it, minutes) },
                format = { it.toString() },
                unitLabel = "小时",
                textColor = textColor,
                accentColor = accentColor,
                itemHeight = itemHeight,
                visibleCount = visibleCount,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            IosWheelColumn(
                items = (0..59).toList(),
                selectedIndex = minutes,
                onSelectedIndex = { emitClamped(hours, it) },
                format = { "%02d".format(it) },
                unitLabel = "分钟",
                textColor = textColor,
                accentColor = accentColor,
                itemHeight = itemHeight,
                visibleCount = visibleCount,
                modifier = Modifier.weight(1f),
            )
        }

        // Top and bottom smooth fade masks mimicking the iOS curved drum.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(itemHeight * 1.65f)
                .align(Alignment.TopCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(surfaceColor, surfaceColor.copy(alpha = 0f)),
                    ),
                ),
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(itemHeight * 1.65f)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(surfaceColor.copy(alpha = 0f), surfaceColor),
                    ),
                ),
        )
    }
}

@Composable
private fun IosWheelColumn(
    items: List<Int>,
    selectedIndex: Int,
    onSelectedIndex: (Int) -> Unit,
    format: (Int) -> String,
    unitLabel: String,
    textColor: Color,
    accentColor: Color,
    itemHeight: androidx.compose.ui.unit.Dp,
    visibleCount: Int,
    modifier: Modifier = Modifier,
) {
    val count = items.size
    val halfCount = visibleCount / 2
    val virtualCount = 10_000
    val safeIndex = selectedIndex.coerceIn(0, count - 1)
    val startBase = remember(count) { (virtualCount / 2 / count) * count }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = startBase + safeIndex)
    val flingBehavior = rememberSnapFlingBehavior(lazyListState = listState)
    val view = LocalView.current
    val scope = rememberCoroutineScope()

    val centerVirtualIndex by remember {
        derivedStateOf {
            val layout = listState.layoutInfo
            val viewportCenter = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
            layout.visibleItemsInfo
                .minByOrNull { abs((it.offset + it.size / 2) - viewportCenter) }
                ?.index
                ?: listState.firstVisibleItemIndex
        }
    }

    val centerRealIndex by remember {
        derivedStateOf {
            ((centerVirtualIndex % count) + count) % count
        }
    }

    LaunchedEffect(safeIndex) {
        if (!listState.isScrollInProgress && centerRealIndex != safeIndex) {
            val cur = centerVirtualIndex
            val delta = ((safeIndex - centerRealIndex) + count) % count
            val shortest = if (delta > count / 2) delta - count else delta
            val target = (cur + shortest).coerceIn(0, virtualCount - 1)
            listState.animateScrollToItem(target)
        }
    }

    var lastTick by remember { mutableIntStateOf(safeIndex) }
    LaunchedEffect(listState) {
        snapshotFlow { centerRealIndex }
            .distinctUntilChanged()
            .collect { idx ->
                if (idx != lastTick && listState.isScrollInProgress) {
                    lastTick = idx
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
    }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                if (!scrolling) {
                    val idx = centerRealIndex
                    if (idx != selectedIndex) {
                        onSelectedIndex(idx)
                    }
                }
            }
    }

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        LazyColumn(
            state = listState,
            flingBehavior = flingBehavior,
            contentPadding = PaddingValues(vertical = itemHeight * halfCount),
            modifier = Modifier
                .width(58.dp)
                .height(itemHeight * visibleCount),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            items(virtualCount) { virtualIdx ->
                val realIdx = virtualIdx % count
                val distance = abs(virtualIdx - centerVirtualIndex)
                val isSelected = virtualIdx == centerVirtualIndex
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(itemHeight)
                        .graphicsLayer {
                            alpha = when (distance) {
                                0 -> 1f
                                1 -> 0.55f
                                else -> 0.25f
                            }
                            val scale = when (distance) {
                                0 -> 1f
                                1 -> 0.86f
                                else -> 0.72f
                            }
                            scaleX = scale
                            scaleY = scale
                            rotationX = ((virtualIdx - centerVirtualIndex) * -22f).coerceIn(-48f, 48f)
                        }
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            scope.launch {
                                listState.animateScrollToItem(virtualIdx)
                                onSelectedIndex(realIdx)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = format(items[realIdx]),
                        fontSize = 23.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        color = textColor,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
        Spacer(Modifier.width(2.dp))
        Text(
            text = unitLabel,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = accentColor.copy(alpha = 0.85f),
        )
    }
}
