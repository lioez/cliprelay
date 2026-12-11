package com.loez.cliprelay

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class ConnStatus { STOPPED, CONNECTING, CONNECTED, RECONNECTING }

data class SyncEvent(val at: Long, val direction: String, val preview: String)

data class UiState(
    val status: ConnStatus = ConnStatus.STOPPED,
    val paused: Boolean = false,
    val device: String = "",
    val server: String = "",
    val lastSync: SyncEvent? = null,
    val recent: List<SyncEvent> = emptyList()
)

/** Tracks whether any ClipRelay Activity is resumed; polling is disabled while true. */
object AppVisibility {
    @Volatile
    var foreground = false
}

/** Cooldown gate fed by accessibility interaction events; blocks focus-grab polling briefly. */
object PollingGate {
    @Volatile
    private var nextAllowedAt = 0L

    fun postpone(durationMs: Long) {
        val target = SystemClock.elapsedRealtime() + durationMs
        if (target > nextAllowedAt) nextAllowedAt = target
    }

    fun canPoll(): Boolean = SystemClock.elapsedRealtime() >= nextAllowedAt
}

/** Process-wide UI state; the service is the only writer. */
object RelayState {
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    fun status(status: ConnStatus) {
        _state.value = _state.value.copy(status = status)
    }

    fun setPaused(paused: Boolean) {
        _state.value = _state.value.copy(paused = paused)
    }

    fun setConfig(config: AppConfig) {
        _state.value = _state.value.copy(device = config.device, server = config.server)
    }

    fun sync(direction: String, preview: String) {
        val event = SyncEvent(System.currentTimeMillis(), direction, preview)
        val recent = (listOf(event) + _state.value.recent).take(3)
        _state.value = _state.value.copy(lastSync = event, recent = recent)
    }

    fun reset() {
        _state.value = UiState()
    }

    fun nextStatusLabel(): String = when (_state.value.status) {
        ConnStatus.STOPPED -> "已停止"
        ConnStatus.CONNECTING -> "连接中"
        ConnStatus.CONNECTED -> "已连接"
        ConnStatus.RECONNECTING -> "重连中"
    }
}
