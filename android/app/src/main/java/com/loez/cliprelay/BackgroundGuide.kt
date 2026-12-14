package com.loez.cliprelay

import android.app.ActivityManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

internal const val GUARD_COMMAND = "adb shell pm grant com.loez.cliprelay android.permission.WRITE_SECURE_SETTINGS"

internal fun MainActivity.updateRecents(hidden: Boolean) {
    try {
        getSystemService(ActivityManager::class.java).appTasks
            .firstOrNull { it.taskInfo.baseIntent.component == componentName }
            ?.setExcludeFromRecents(hidden)
    } catch (e: RuntimeException) {
        LogBus.log("更新最近任务显示失败：" + e.javaClass.simpleName)
    }
}

internal fun backgroundHint(lost: Boolean, guardPermission: Boolean, bound: Boolean,
                            notifications: Boolean, batteryIgnored: Boolean): String = when {
    lost && !guardPermission -> "无障碍已断开，点此查看守护授权"
    lost -> "无障碍已断开，点此检查或修复"
    !notifications -> "建议允许通知，方便保持连接和查看状态"
    !bound -> "需要自动发送？开启无障碍以识别复制动作"
    !batteryIgnored -> "后台常断开？检查电池优化和自启动"
    else -> "无障碍已连接 · 查看后台运行设置"
}

@Composable
internal fun GuardOptions(store: ConfigStore, granted: Boolean, bound: Boolean, onRefresh: () -> Unit,
                          onCopy: (String) -> Unit) {
    val activity = LocalActivity.current ?: return
    val scope = rememberCoroutineScope()
    var explain by rememberSaveable { mutableStateOf(false) }
    var computer by rememberSaveable { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var enabled by remember { mutableStateOf(store.guardEnabled) }
    Text(
        if (granted) "无障碍守护（已授权可用）" else "无障碍守护（未授权）",
        style = MaterialTheme.typography.titleMedium
    )
    Text(
        if (granted) "授权重启后依然有效，系统回收无障碍时会自动拉起。" else "授权一次后重启仍有效，可自动恢复被系统关闭的无障碍服务。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    if (!granted) {
        Button(onClick = { explain = true }, enabled = !working) {
            Text(if (working) "正在检查授权…" else "用 Shizuku 授权")
        }
        TextButton(onClick = { computer = !computer }) { Text(if (computer) "收起电脑授权" else "用电脑 USB 授权") }
        if (computer) {
            Text("开启 USB 调试并连接已安装 adb 的电脑，确认手机调试提示，在电脑终端执行以下命令，再点检查授权。")
            Text(GUARD_COMMAND, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            Row {
                TextButton(onClick = { onCopy(GUARD_COMMAND) }) { Text("复制命令") }
                TextButton(onClick = {
                    onRefresh()
                    note = if (AccessibilityHealer.hasPermission(activity)) "已授权" else "尚未检测到授权"
                }) { Text("检查授权") }
            }
        }
    } else {
        SwitchRow("自动守护", "仅在同步开启且曾连接过无障碍时生效", enabled) {
            enabled = it
            store.guardEnabled = it
        }
        if (!bound && store.wasBound) {
            OutlinedButton(onClick = { AccessibilityHealer.checkAndHeal(activity, "manual", force = true) }) {
                Text("立即修复无障碍")
            }
        }
        Text(AccessibilityHealer.statusDetail(activity).ifBlank { AccessibilityHealer.statusLabel(activity) },
            style = MaterialTheme.typography.bodySmall)
    }
    if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodyMedium)
    if (explain) AlertDialog(
        onDismissRequest = { explain = false },
        title = { Text("允许修改系统安全设置？") },
        text = { Text("请先启动 Shizuku。剪贴桥会请求 Shizuku 权限，为本应用授予 WRITE_SECURE_SETTINGS。该权限范围较大，关闭守护或停止 Shizuku 不会撤销它。仅在信任本应用时继续。") },
        dismissButton = { TextButton(onClick = { explain = false }) { Text("取消") } },
        confirmButton = { TextButton(onClick = {
            explain = false
            working = true
            scope.launch {
                try {
                    note = grantWithShizuku(activity)
                    onRefresh()
                } finally { working = false }
            }
        }) { Text("继续授权") } }
    )
}
