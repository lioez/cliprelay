package com.loez.cliprelay

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/**
 * One WebSocket to the relay. Text frames only; reconnect uses exponential
 * backoff 0.5 s -> 30 s. Frames are applied at most once by id.
 */
class RelayClient(
    private val scope: CoroutineScope,
    private val onStatus: (ConnStatus, String) -> Unit,
    private val onRemoteBlob: (WireBlob, String?) -> Boolean,
    private val onServerError: (String) -> Unit,
    private val onRevoked: () -> Unit = {},
    private val onTransferEvent: (String, String, Long) -> Unit = { _, _, _ -> }
) {
    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .pingInterval(45, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val appliedIds = LinkedHashSet<String>()
    private var socket: WebSocket? = null
    private var url = ""
    private var token = ""
    private var attempts = 0
    private var generation = 0
    private var closed = true
    private var sleeping = false
    private var reconnectJob: Job? = null

    @Synchronized
    fun isSleeping(): Boolean = sleeping

    @Synchronized
    fun connect(url: String, token: String) {
        this.url = url
        this.token = token
        this.closed = false
        this.sleeping = false
        this.attempts = 0
        open()
    }

    @Synchronized
    fun close() {
        closed = true
        sleeping = false
        generation++
        reconnectJob?.cancel()
        reconnectJob = null
        try {
            socket?.close(1000, "client stop")
        } catch (t: Throwable) {
            // ignore
        }
        socket = null
        onStatus(ConnStatus.STOPPED, "")
    }

    /**
     * Gracefully closes the WebSocket while the screen is off so 25s server pings
     * do not repeatedly wake the cellular radio during standby.
     */
    @Synchronized
    fun enterIdleSleep(reason: String) {
        if (closed || sleeping) return
        sleeping = true
        generation++
        reconnectJob?.cancel()
        reconnectJob = null
        val active = socket
        socket = null
        try {
            active?.close(1000, "idle sleep")
        } catch (_: Throwable) {
        }
        Trace.record("idle_sleep")
        LogBus.log("息屏待机休眠连接（$reason），亮屏自动恢复")
    }

    /** Resumes from idle sleep immediately or refreshes an active connection on wake. */
    @Synchronized
    fun wakeFromIdleSleep(reason: String, forceCycle: Boolean = false) {
        if (closed || url.isBlank()) return
        if (sleeping) {
            sleeping = false
            attempts = 0
            Trace.record("idle_wake")
            LogBus.log("唤醒恢复连接（$reason）")
            open()
            return
        }
        nudgeReconnect(reason, forceCycle = forceCycle)
    }

    @Synchronized
    fun send(text: String): Boolean {
        val current = socket ?: return false
        return try {
            current.send(text)
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * Immediately wakes reconnect backoff when network returns or screen turns on.
     * If forceCycle is true (e.g. after long screen-off Doze), replaces a potentially
     * half-open socket with a fresh WebSocket connection.
     */
    @Synchronized
    fun nudgeReconnect(reason: String, forceCycle: Boolean = false) {
        if (closed || sleeping || url.isBlank()) return
        if (socket == null) {
            reconnectJob?.cancel()
            reconnectJob = null
            attempts = 0
            LogBus.log("触发立即重连（$reason）")
            open()
            return
        }
        if (forceCycle) {
            reconnectJob?.cancel()
            reconnectJob = null
            attempts = 0
            val stale = socket
            socket = null
            try {
                stale?.close(1000, "wake refresh")
            } catch (_: Throwable) {
            }
            LogBus.log("唤醒刷新长待机连接（$reason）")
            open()
        } else {
            // Poke the TCP write path so a half-open dead socket fails fast.
            try {
                socket?.send(Wire.pongFrame())
            } catch (_: Throwable) {
            }
        }
    }

    @Synchronized
    private fun open() {
        if (closed) return
        val gen = ++generation
        onStatus(ConnStatus.CONNECTING, "连接中")
        LogBus.log("WebSocket 连接：" + url)
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer " + token)
            .build()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(this@RelayClient) {
                    if (gen != generation) return
                    attempts = 0
                    socket = webSocket
                }
                Trace.record("connected")
                LogBus.log("WebSocket 已连接")
                onStatus(ConnStatus.CONNECTED, "已连接")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen != generation) return
                handleFrame(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                try {
                    webSocket.close(1000, null)
                } catch (t: Throwable) {
                    // ignore
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Trace.record("socket_closed", code.toLong())
                if (code != 1000) FaultJournal.record("relay_closed")
                LogBus.log("WebSocket 关闭 code=" + code + " " + reason)
                if (gen == generation) {
                    if (code == 4003 && token.startsWith("m2.")) onRevoked()
                    else scheduleReconnect("连接关闭")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Trace.record(when (t) {
                    is java.net.UnknownHostException -> "dns_failure"
                    is java.net.SocketTimeoutException -> "socket_timeout"
                    is javax.net.ssl.SSLException -> "tls_failure"
                    is java.io.EOFException -> "socket_eof"
                    else -> "connect_failed"
                }, response?.code?.toLong() ?: 0)
                FaultJournal.record("relay_connect_failed", response?.code)
                LogBus.log("WebSocket 失败：" + t.javaClass.simpleName + " " + (t.message ?: ""))
                if (gen == generation) {
                    if (response?.code == 401 && token.startsWith("m2.")) onRevoked()
                    else scheduleReconnect(t.javaClass.simpleName)
                }
            }
        }
        socket = http.newWebSocket(request, listener)
    }

    private fun handleFrame(text: String) {
        val frame = Wire.parse(text)
        if (frame == null) {
            FaultJournal.record("invalid_clipboard_frame")
            LogBus.log("忽略无法解析的帧")
            return
        }
        when (frame.type) {
            "welcome" -> {
                if (frame.blob == null) {
                    LogBus.log("已同步（房间暂无历史内容）")
                } else {
                    deliver(frame)
                }
            }
            "push" -> deliver(frame)
            "transfer_event" -> {
                val ev = frame.event
                if (!ev.isNullOrEmpty()) {
                    onTransferEvent(frame.id, ev, frame.ts)
                }
            }
            "pong" -> Unit
            "error" -> onServerError(frame.error ?: "unknown error")
            else -> LogBus.log("忽略未知帧类型：" + frame.type)
        }
    }

    private fun deliver(frame: IncomingFrame) {
        val blob = frame.blob ?: return
        if (frame.id.isNotEmpty() && appliedIds.contains(frame.id)) {
            LogBus.log("重复帧，忽略 id=" + frame.id.take(8))
            return
        }
        if (frame.device != null) LogBus.log("收到来自 " + frame.device + " 的加密内容")
        if (onRemoteBlob(blob, frame.id) && frame.id.isNotEmpty()) remember(frame.id)
    }

    private fun remember(id: String): Boolean {
        if (appliedIds.contains(id)) return false
        appliedIds.add(id)
        if (appliedIds.size > 512) {
            val iterator = appliedIds.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
        return true
    }

    @Synchronized
    private fun scheduleReconnect(reason: String) {
        if (closed || sleeping) return
        if (reconnectJob?.isActive == true) return
        val delayMs = minOf(30_000L, 500L * (1L shl minOf(attempts, 6)))
        attempts++
        socket = null
        Trace.record("retry", attempts.toLong(), delayMs)
        onStatus(ConnStatus.RECONNECTING, reason)
        LogBus.log("断线（" + reason + "），" + delayMs + " ms 后重连，第 " + attempts + " 次")
        reconnectJob = scope.launch {
            delay(delayMs)
            synchronized(this@RelayClient) {
                if (!closed && !sleeping) open()
            }
        }
    }
}
