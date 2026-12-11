package com.loez.cliprelay

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat

/** Read/request the Quick Settings tile without leaving the app. */
object QsTileHelper {
    enum class Status { ADDED, NOT_ADDED, UNKNOWN }

    val component = ComponentName(
        "com.loez.cliprelay",
        "com.loez.cliprelay.ClipRelayTileService"
    )

    fun record(context: Context, status: Status) {
        context.getSharedPreferences("quick_settings", Context.MODE_PRIVATE)
            .edit().putString("tile_status", status.name).apply()
    }

    fun status(context: Context): Status {
        val raw = try {
            Settings.Secure.getString(context.contentResolver, "sysui_qs_tiles")
        } catch (t: Throwable) {
            null
        }
        if (raw.isNullOrBlank()) {
            val last = context.getSharedPreferences("quick_settings", Context.MODE_PRIVATE)
                .getString("tile_status", null)
            return Status.entries.firstOrNull { it.name == last } ?: Status.UNKNOWN
        }
        val added = raw.split(',').any { entry ->
            entry.contains("com.loez.cliprelay") && entry.contains("ClipRelayTileService")
        }
        return if (added) Status.ADDED else Status.NOT_ADDED
    }

    fun canRequest(context: Context): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    }

    fun requestAdd(context: Context, callback: (Int) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            callback(-1)
            return
        }
        try {
            val manager = context.getSystemService(StatusBarManager::class.java)
            manager.requestAddTileService(
                component,
                "剪贴桥",
                Icon.createWithResource(context, R.drawable.ic_stat),
                ContextCompat.getMainExecutor(context)
            ) { result ->
                when (result) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> record(context, Status.ADDED)
                }
                callback(result)
            }
        } catch (t: Throwable) {
            keepAliveLog("[磁贴] 请求添加失败：" + t.javaClass.simpleName)
            callback(-2)
        }
    }

    fun resultLabel(result: Int): String = when (result) {
        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "已添加"
        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> "未添加"
        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "已经在控制中心"
        -1 -> "Android 13 以下请手动添加"
        -2 -> "请求失败（系统不支持或异常）"
        else -> "系统拒绝或失败（" + result + "）"
    }

    fun statusLabel(status: Status): String = when (status) {
        Status.ADDED -> "已添加"
        Status.NOT_ADDED -> "未添加"
        Status.UNKNOWN -> "待确认（打开控制中心后刷新）"
    }
}
