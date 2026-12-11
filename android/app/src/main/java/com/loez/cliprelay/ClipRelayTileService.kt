package com.loez.cliprelay

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** GKD-style tile: state mirrors the relay service; tap forces one clipboard sync. */
class ClipRelayTileService : TileService() {
    private var listeningJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        QsTileHelper.record(this, QsTileHelper.Status.ADDED)
        listeningJob?.cancel()
        listeningJob = CoroutineScope(Dispatchers.Main.immediate).launch {
            combine(RelayService.running, RelayState.state) { running, state ->
                when {
                    !running -> "已停止"
                    state.paused -> "已暂停"
                    state.status == ConnStatus.CONNECTED -> "已连接"
                    state.status == ConnStatus.CONNECTING -> "连接中"
                    state.status == ConnStatus.RECONNECTING -> "重连中"
                    else -> "未连接"
                }
            }.distinctUntilChanged().collect { status -> updateTile(status) }
        }
    }

    override fun onStopListening() {
        listeningJob?.cancel()
        listeningJob = null
        super.onStopListening()
    }

    override fun onDestroy() {
        listeningJob?.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        RelayService.ensureRunning(this)
        ClipboardWatcher.tryTileSync { syncWithFocus() }
    }

    override fun onTileAdded() {
        super.onTileAdded()
        QsTileHelper.record(this, QsTileHelper.Status.ADDED)
    }

    override fun onTileRemoved() {
        super.onTileRemoved()
        QsTileHelper.record(this, QsTileHelper.Status.NOT_ADDED)
    }

    private fun syncWithFocus() {
        // The QS shade owns clipboard focus. Collapse it into an invisible
        // activity, which reads the clipboard and finishes immediately.
        val intent = Intent(this, SyncNowActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pending = PendingIntent.getActivity(
                    this,
                    42,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pending)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (t: Throwable) {
            keepAliveLog("[磁贴] 无法启动同步 Activity：" + t.javaClass.simpleName)
            ClipboardWatcher.forceSync("tile")
        }
    }

    private fun updateTile(status: String) {
        val tile = qsTile ?: return
        tile.label = "剪贴桥"
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = status
        tile.state = if (status == "已连接") Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }
}
