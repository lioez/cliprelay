package com.loez.cliprelay

import android.os.Looper

import android.os.Handler

import android.content.ClipboardManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Watches for clipboard changes without root.
 *
 * Primary channel: READ_LOGS + a filtered logcat subscription. When the
 * system clipboard service logs an access/copy event we try the normal
 * ClipboardManager read; on Android 10+ that often returns null in the
 * background, so the overlay fallback grabs focus for a moment.
 *
 * Polling is kept as a slow heartbeat (and is the only channel that works
 * before Android 10 / while our activity is foreground).
 */
class ClipboardWatcher(
    private val context: Context,
    private val clipboard: ClipboardIO,
    private val overlay: OverlayReader,
    private val onLocalChange: (ClipSnapshot, String) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val store = ConfigStore(context)
    private var logcat: Process? = null
    private var fallbackPoller: Job? = null

    @Volatile
    private var running = false

    private val changeFilter = ClipChangeFilter()

    @Volatile
    private var lastTriggerAt = 0L

    @Volatile
    private var lastOverlayAt = 0L

    private var lastCopyActionAt = 0L

    private val stats = WatchStats()

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (clipboard.wroteRecently(300)) return@OnPrimaryClipChangedListener
        trigger("listener")
    }

    /** Updates baseline hash after applying a remote payload so re-copying earlier local content still syncs. */
    fun noteRemoteApplied(hash: String) {
        changeFilter.noteRemoteApplied(hash)
    }

    fun start() {
        running = true
        active = this
        LogBus.log("剪贴板监听启动（READ_LOGS=" + Permissions.hasReadLogs(context) +
            "，悬浮窗=" + overlay.available() + "）")
        prime()
        clipboard.addPrimaryClipListener(clipListener)
        startLogcat()
        startBackgroundPoller()
    }

    fun stop(stopEnhancements: Boolean = true) {
        if (active === this) active = null
        running = false
        if (stopEnhancements) {
            if (UsbSync.enabled) UsbSync.stop(context)
            if (ShizukuSync.active) ShizukuSync.pauseSession(context)
        }
        clipboard.removePrimaryClipListener(clipListener)
        fallbackPoller?.cancel()
        logcat?.destroy()
        logcat = null
        scope.cancel()
        LogBus.log("剪贴板监听停止：logcat " + stats.logcatLines + " 行 / 触发 " +
            stats.triggers + " 次 / 悬浮窗 " + stats.overlays + " 次")
    }

    /** Baseline read so the clipboard content that existed before start is not pushed. */
    private fun prime() {
        scope.launch {
            val snapshot = clipboard.read()
            if (snapshot != null) {
                changeFilter.prime(snapshot.hash)
                LogBus.log("启动基线：" + describe(snapshot))
            }
        }
    }

    fun ensureLogcatAlive() {
        if (!running) return
        val proc = logcat
        if (proc != null && proc.isAlive) return
        if (Permissions.hasReadLogs(context)) {
            LogBus.log("检测到 logcat 未运行，重新挂载日志订阅")
            startLogcat(announce = false)
        }
    }

    fun restartLogcat() {
        if (!running) return
        logcat?.destroy()
        logcat = null
        LogBus.log("READ_LOGS 已就绪，重启 logcat 订阅")
        startLogcat()
    }

    private fun startLogcat(announce: Boolean = true) {
        val command = arrayOf(
            "logcat", "-v", "brief",
            "-s", "ClipboardService:V", "ClipboardManager:V", "ClipboardService_P:V"
        )
        val process = try {
            Runtime.getRuntime().exec(command)
        } catch (t: Throwable) {
            LogBus.log("logcat 启动失败：" + t.javaClass.simpleName)
            null
        }
        if (process == null) {
            LogBus.log("日志通道不可用，退化为轮询 + 悬浮窗")
            return
        }
        logcat = process
        scope.launch {
            try {
                process.errorStream.bufferedReader().forEachLine { line ->
                    LogBus.log("[logcat:err] " + line.take(160))
                }
            } catch (t: Throwable) {
                // process died
            }
        }
        scope.launch {
            try {
                process.inputStream.bufferedReader().use { reader ->
                    while (running) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        stats.logcatLines++
                        if (looksLikeClipboardEvent(line)) trigger("logcat")
                    }
                }
            } catch (t: Throwable) {
                LogBus.log("logcat 读取结束：" + t.javaClass.simpleName)
            }
            if (running) {
                LogBus.log("logcat 进程结束（共 " + stats.logcatLines + " 行），3 秒后尝试自动恢复")
                delay(3000)
                if (running && Permissions.hasReadLogs(context) && logcat === process) {
                    logcat = null
                    startLogcat(announce = false)
                }
            }
        }
        if (!announce) return
        scope.launch {
            delay(3000)
            if (!running) return@launch
            if (stats.logcatLines == 0) {
                LogBus.log("logcat 3 秒内没有剪贴板日志（空闲时正常）；" +
                    "已挂载 OnPrimaryClipChangedListener 作为事件兜底")
            } else {
                LogBus.log("logcat 通道 3 秒内收到 " + stats.logcatLines + " 行")
            }
        }
        scope.launch {
            delay(10_000)
            if (!running) return@launch
            if (stats.triggers == 0) {
                LogBus.log("10 秒内没有剪贴板事件；后台读取依赖系统事件触发，空闲时属于正常")
            }
        }
    }

    private fun looksLikeClipboardEvent(line: String): Boolean {
        val lower = line.lowercase()
        // The clipboard service logs one of these for every *denied* read, and
        // our own poller causes them. Treating them as copy events would make
        // the watcher feed itself and grab focus in a loop.
        if (lower.contains("denying clipboard access")) return false
        if (lower.contains("clipboard access denied")) return false
        if (lower.contains("not in focus")) return false
        return lower.contains("clip") || lower.contains("primary")
    }

    private fun trigger(source: String) {
        if (enhancedActive()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastTriggerAt < 250) return
        lastTriggerAt = now
        stats.triggers++
        scope.launch {
            try {
                mutex.withLock { readOnce(source) }
            } catch (t: Throwable) {
                LogBus.log("剪贴板读取异常：" + t.javaClass.simpleName)
            }
        }
    }

    private fun readOnce(source: String) {
        when (val captured = clipboard.captureFocused()) {
            is FocusedClip.Ready -> { handle(captured.snapshot, source); return }
            is FocusedClip.PendingImage -> {
                clipboard.finishImageCapture(captured.stream, captured.mime)?.let { handle(it, source) }
                return
            }
            FocusedClip.SkippedSensitive, FocusedClip.OwnWrite -> return
            null -> Unit
        }
        if (source != "logcat" && source != "listener") return
        val now = SystemClock.elapsedRealtime()
        if (!overlay.available()) {
            LogBus.log("剪贴板被系统拦截，且没有悬浮窗权限，无法读取")
            return
        }
        val cooldown = if (source == "listener") 300L else 1500L
        if (now - lastOverlayAt < cooldown) return
        lastOverlayAt = now
        stats.overlays++
        LogBus.log("后台读不到剪贴板，用 1x1 悬浮窗抢焦点")
        overlay.read { snapshotFromOverlay ->
            if (snapshotFromOverlay == null) {
                LogBus.log("悬浮窗兜底仍未读到内容")
            } else {
                scope.launch { mutex.withLock { handle(snapshotFromOverlay, "overlay") } }
            }
        }
    }

    private fun handle(snapshot: ClipSnapshot, source: String) {
        val isOwn = clipboard.isOwnWrite(snapshot.hash)
        if (!changeFilter.acceptLocal(snapshot.hash, isOwn)) {
            if (isOwn) LogBus.log("忽略自己写入的回声（" + source + "）")
            return
        }
        if (TempClipGuard.isSuppressed(snapshot.hash)) {
            LogBus.log("已隔离临时房间复制内容，不转发至常驻房间（来源=" + source + "）")
            return
        }
        LogBus.log("检测到新内容（来源=" + source + "）：" + describe(snapshot))
        onLocalChange(snapshot, source)
    }

    /**
     * Continuous background detection for OEMs that deliver no clipboard event
     * and deny reads to background/a11y contexts. Every 2 s while the screen is
     * on and our UI is not in front, grab focus for <300 ms and read. The
     * preference "后台剪贴板轮询" disables this entirely.
     */
    private fun startBackgroundPoller() {
        fallbackPoller = scope.launch {
            while (running && isActive) {
                delay(3000)
                if (!running) break
                if (enhancedActive() || !store.backgroundPollEnabled()) continue
                if (AppVisibility.foreground) continue
                if (!screenInteractive()) continue
                if (!overlay.available()) continue
                if (RelayState.state.value.paused) continue
                if (clipboard.wroteRecently(2000)) continue

                // Direct read first: with READ_CLIPBOARD appop this works in
                // background without stealing focus.
                when (val captured = clipboard.captureFocused()) {
                    is FocusedClip.Ready -> {
                        if (captured.snapshot.hash != changeFilter.lastSeenHash) {
                            mutex.withLock { handle(captured.snapshot, "直读") }
                        }
                        continue
                    }
                    is FocusedClip.PendingImage -> {
                        clipboard.finishImageCapture(captured.stream, captured.mime)?.let { snap ->
                            if (snap.hash != changeFilter.lastSeenHash) mutex.withLock { handle(snap, "直读") }
                        }
                        continue
                    }
                    FocusedClip.SkippedSensitive, FocusedClip.OwnWrite -> continue
                    null -> Unit
                }
                if (!PollingGate.canPoll()) continue
                if (RelayA11yService.isEditingActive()) continue
                overlay.read { snapshot ->
                    if (snapshot != null && snapshot.hash != changeFilter.lastSeenHash) {
                        scope.launch { mutex.withLock { handle(snapshot, "轮询") } }
                    }
                }
            }
        }
    }

    private fun screenInteractive(): Boolean {
        return try {
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            power.isInteractive
        } catch (t: Throwable) {
            true
        }
    }

    /** Called from RelayA11yService when a Copy/Cut click is observed. */
    fun onCopyAction(label: String) {
        if (enhancedActive()) return
        if (!running) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastCopyActionAt < 1200) return
        lastCopyActionAt = now
        Trace.record("copy_detected")
        keepAliveLog("[触发] 检测到复制动作，尝试读取")
        val baseline = changeFilter.lastSeenHash
        scope.launch {
            delay(250)
            if (tryCopyActionRead(baseline, allowRetry = true)) return@launch
        }
    }

    private suspend fun tryCopyActionRead(baseline: String?, allowRetry: Boolean): Boolean {
        when (val captured = clipboard.captureFocused()) {
            is FocusedClip.Ready -> {
                if (allowRetry && captured.snapshot.hash == baseline) {
                    delay(450)
                    return tryCopyActionRead(baseline, allowRetry = false)
                }
                keepAliveLog("[触发] 复制动作 → 读取=" + describe(captured.snapshot))
                mutex.withLock { handle(captured.snapshot, "复制动作") }
                return true
            }
            is FocusedClip.PendingImage -> {
                val snap = clipboard.finishImageCapture(captured.stream, captured.mime)
                if (snap != null) {
                    if (allowRetry && snap.hash == baseline) {
                        delay(450)
                        return tryCopyActionRead(baseline, allowRetry = false)
                    }
                    keepAliveLog("[触发] 复制动作 → 读取=" + describe(snap))
                    mutex.withLock { handle(snap, "复制动作") }
                    return true
                }
                return true
            }
            FocusedClip.SkippedSensitive -> return true
            FocusedClip.OwnWrite -> {
                if (allowRetry) {
                    delay(450)
                    return tryCopyActionRead(baseline, allowRetry = false)
                }
                return true
            }
            null -> Unit
        }
        if (!overlay.available()) {
            keepAliveLog("[触发] 抢读失败：没有悬浮窗权限")
            return true
        }
        overlay.read { snapshot ->
            if (snapshot == null || (allowRetry && snapshot.hash == baseline)) {
                if (allowRetry) {
                    scope.launch {
                        delay(450)
                        tryCopyActionRead(baseline, allowRetry = false)
                    }
                } else if (snapshot == null) {
                    Trace.record("copy_empty")
                    keepAliveLog("[触发] 复制后未读到内容，可点磁贴重试或到应用内点立即同步")
                }
            } else {
                keepAliveLog("[触发] 复制动作 → 读取=" + describe(snapshot))
                scope.launch { mutex.withLock { handle(snapshot, "复制动作") } }
            }
        }
        return true
    }

    fun tryFocusedTileSync(onDone: (TileSyncResult) -> Unit) {
        if (RelayState.state.value.paused) {
            Handler(Looper.getMainLooper()).post { onDone(TileSyncResult.Paused) }
            return
        }
        scope.launch {
            val result = when (val captured = clipboard.captureFocused()) {
                is FocusedClip.Ready -> {
                    mutex.withLock { deliverForce(captured.snapshot, "tile") }
                    TileSyncResult.Sent
                }
                is FocusedClip.PendingImage -> {
                    val snap = clipboard.finishImageCapture(captured.stream, captured.mime)
                    if (snap != null) {
                        mutex.withLock { deliverForce(snap, "tile") }
                        TileSyncResult.Sent
                    } else {
                        TileSyncResult.Unavailable
                    }
                }
                FocusedClip.SkippedSensitive -> TileSyncResult.SensitiveSkipped
                FocusedClip.OwnWrite -> TileSyncResult.AlreadySynced
                null -> TileSyncResult.Unavailable
            }
            Handler(Looper.getMainLooper()).post { onDone(result) }
        }
    }

    fun tryTileSync(onUnavailable: () -> Unit) {
        if (RelayState.state.value.paused) return
        scope.launch {
            when (val captured = clipboard.captureFocused()) {
                is FocusedClip.Ready -> mutex.withLock { deliverForce(captured.snapshot, "tile") }
                is FocusedClip.PendingImage -> clipboard.finishImageCapture(captured.stream, captured.mime)
                    ?.let { mutex.withLock { deliverForce(it, "tile") } }
                FocusedClip.SkippedSensitive, FocusedClip.OwnWrite -> Unit
                null -> Handler(Looper.getMainLooper()).post { onUnavailable() }
            }
        }
    }

    /** Force-send the current clipboard even if it equals the last seen value. */
    fun forceSync(source: String) {
        if (!running) {
            keepAliveLog(tagFor(source) + "：读取失败（服务未运行）")
            return
        }
        val label = tagFor(source)
        scope.launch {
            when (val captured = clipboard.captureFocused()) {
                is FocusedClip.Ready -> {
                    keepAliveLog(label + "：已读取 " + describe(captured.snapshot))
                    deliverForce(captured.snapshot, source)
                    return@launch
                }
                is FocusedClip.PendingImage -> {
                    val snap = clipboard.finishImageCapture(captured.stream, captured.mime)
                    if (snap != null) {
                        keepAliveLog(label + "：已读取 " + describe(snap))
                        deliverForce(snap, source)
                    }
                    return@launch
                }
                FocusedClip.SkippedSensitive -> {
                    keepAliveLog(label + "：已跳过系统标记为敏感的内容")
                    return@launch
                }
                FocusedClip.OwnWrite -> {
                    keepAliveLog(label + "：剪贴板中是本机刚接收的图片，无需回传")
                    return@launch
                }
                null -> Unit
            }
            if (!overlay.available()) {
                keepAliveLog(label + "：读取失败（没有悬浮窗权限）")
                return@launch
            }
            overlay.read { snapshot ->
                if (snapshot == null) {
                    keepAliveLog(label + "：读取失败（悬浮窗读取 null）")
                } else {
                    keepAliveLog(label + "：已读取 " + describe(snapshot))
                    scope.launch { mutex.withLock { deliverForce(snapshot, source) } }
                }
            }
        }
    }

    private fun deliverForce(snapshot: ClipSnapshot, source: String) {
        changeFilter.prime(snapshot.hash)
        onLocalChange(snapshot, source)
    }

    private fun tagFor(source: String): String =
        if (source == "tile") "[磁贴] 强制同步" else "[立即同步]"

    private fun describe(snapshot: ClipSnapshot?): String {
        if (snapshot == null) return "null"
        return when (snapshot.kind) {
            ClipSnapshot.Kind.TEXT -> "text len=" + (snapshot.text?.length ?: 0)
            ClipSnapshot.Kind.IMAGE -> "image " + snapshot.width + "x" + snapshot.height +
                " bytes=" + (snapshot.png?.size ?: 0)
        }
    }

    companion object {
        @Volatile
        private var active: ClipboardWatcher? = null

        fun enhancedActive(): Boolean = UsbSync.active || ShizukuSync.active

        suspend fun enhancedText(text: String, source: String) {
            val watcher = active ?: return
            val snapshot = ClipSnapshot(ClipSnapshot.Kind.TEXT, text, null, 0, 0, ClipboardIO.hashText(text))
            watcher.mutex.withLock {
                if (watcher.running && enhancedActive() && !RelayState.state.value.paused)
                    watcher.handle(snapshot, source)
            }
        }

        fun enhancedImage(source: String) {
            val watcher = active ?: return
            if (RelayState.state.value.paused) return
            watcher.scope.launch {
                when (val captured = watcher.clipboard.captureFocused()) {
                    is FocusedClip.PendingImage -> {
                        val snap = watcher.clipboard.finishImageCapture(captured.stream, captured.mime)
                        if (snap != null) {
                            watcher.mutex.withLock { watcher.handle(snap, source) }
                        }
                        return@launch
                    }
                    is FocusedClip.Ready -> {
                        if (captured.snapshot.kind == ClipSnapshot.Kind.IMAGE) {
                            watcher.mutex.withLock { watcher.handle(captured.snapshot, source) }
                        }
                        return@launch
                    }
                    FocusedClip.OwnWrite, FocusedClip.SkippedSensitive -> return@launch
                    null -> Unit
                }
                if (!watcher.overlay.available()) {
                    LogBus.log("[$source] 检测到图片复制，但无悬浮窗权限，可用系统“分享→剪贴桥”发送")
                    return@launch
                }
                watcher.overlay.read { snapshot ->
                    if (snapshot?.kind == ClipSnapshot.Kind.IMAGE) {
                        watcher.scope.launch {
                            watcher.mutex.withLock { watcher.handle(snapshot, source) }
                        }
                    } else if (!watcher.clipboard.wroteRecently(1500)) {
                        LogBus.log("[$source] 未能读取剪贴板图片（部分应用限制后台读取，可用系统“分享→剪贴桥”发送）")
                    }
                }
            }
        }

        suspend fun usbText(text: String) = enhancedText(text, "USB 文字增强")

        fun usbImage() = enhancedImage("USB 图片")

        fun triggerCopyAction(label: String) {
            active?.onCopyAction(label)
        }

        fun tryFocusedTileSync(onDone: (TileSyncResult) -> Unit) {
            val watcher = active
            if (watcher == null) {
                onDone(if (RelayService.running.value) TileSyncResult.Initializing else TileSyncResult.Unavailable)
            } else {
                watcher.tryFocusedTileSync(onDone)
            }
        }

        fun tryTileSync(onUnavailable: () -> Unit) {
            val watcher = active
            if (watcher == null) onUnavailable() else watcher.tryTileSync(onUnavailable)
        }

        fun forceSync(source: String) {
            active?.forceSync(source)
        }
    }

    private class WatchStats {
        @Volatile
        var logcatLines = 0

        @Volatile
        var triggers = 0

        @Volatile
        var overlays = 0
    }
}

internal class ClipChangeFilter {
    @Volatile
    var lastSeenHash: String? = null
        private set

    fun prime(hash: String) {
        lastSeenHash = hash
    }

    fun noteRemoteApplied(hash: String) {
        lastSeenHash = hash
    }

    fun acceptLocal(hash: String, isOwnWrite: Boolean): Boolean {
        if (hash == lastSeenHash) return false
        lastSeenHash = hash
        return !isOwnWrite
    }
}
