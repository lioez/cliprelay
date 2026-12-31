package com.loez.cliprelay

import android.app.AppOpsManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Foreground service that owns the WebSocket, clipboard watcher, key and keep-alive overlay. */
class RelayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var store: ConfigStore
    private lateinit var clipboard: ClipboardIO
    private lateinit var overlay: OverlayReader
    private var watcher: ClipboardWatcher? = null
    private var client: RelayClient? = null
    private var cryptoKey: ByteArray? = null
    private var healerJob: Job? = null
    private var startupJob: Job? = null
    private var idleSleepJob: Job? = null
    private var config: AppConfig = AppConfig()

    @Volatile
    private var paused = false

    @Volatile
    private var foregroundMode = false

    @Volatile
    private var lastNotificationText = "正在启动…"

    @Volatile
    private var pendingOutbound: Pair<ClipSnapshot, String>? = null

    @Volatile
    private var inFlightOutbound: Triple<ClipSnapshot, String, Long>? = null

    @Volatile
    private var screenOffAtElapsed: Long = 0L

    @Volatile
    private var screenOff = false

    private var wakeSignalsRegistered = false
    private var connectivityCallback: ConnectivityManager.NetworkCallback? = null

    private fun scheduleIdleSleep() {
        idleSleepJob?.cancel()
        idleSleepJob = scope.launch {
            delay(IDLE_SLEEP_DELAY_MS)
            if (screenOff && running.value) {
                client?.enterIdleSleep("screen_off_2m")
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOff = true
                    screenOffAtElapsed = SystemClock.elapsedRealtime()
                    scheduleIdleSleep()
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    val sleptMs = if (screenOffAtElapsed > 0L) {
                        SystemClock.elapsedRealtime() - screenOffAtElapsed
                    } else {
                        0L
                    }
                    screenOff = false
                    idleSleepJob?.cancel()
                    idleSleepJob = null
                    if (intent.action == Intent.ACTION_SCREEN_ON) {
                        screenOffAtElapsed = 0L
                    }
                    watcher?.ensureLogcatAlive()
                    client?.wakeFromIdleSleep("screen_wake", forceCycle = sleptMs >= 10 * 60_000L)
                    scope.launch {
                        AccessibilityHealer.checkAndHeal(this@RelayService, "screen_wake")
                        checkIncoming()
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        AppContext.install(this)
        activeInstance = this
        store = ConfigStore(this)
        NotificationHelper.createChannel(this)
        paused = store.paused
        RelayState.setPaused(paused)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            if (store.lastEnabled) startSync(tempForeground = false) else stopSelf()
            return if (running.value) START_STICKY else START_NOT_STICKY
        }
        val tempFg = intent.getBooleanExtra(EXTRA_TEMP_FOREGROUND, false)
        when (intent.action) {
            UsbSync.STOP -> {
                UsbSync.stop(this)
                if (!running.value) stopSelf()
            }
            ShizukuSync.STOP -> {
                ShizukuSync.stop(this)
                if (!running.value) stopSelf()
            }
            ACTION_STOP -> {
                shutdown()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> if (running.value) setPaused(true) else stopSelf()
            ACTION_RESUME -> if (running.value) setPaused(false) else stopSelf()
            ACTION_RELOAD -> if (running.value) restart() else stopSelf()
            ACTION_NOTIFICATION_MODE -> if (running.value) applyNotificationMode() else stopSelf()
            ACTION_LOG_ACCESS_GRANTED -> {
                if (running.value) {
                    LogBus.log("[授权向导] 服务收到 READ_LOGS 就绪通知，重启日志订阅")
                    watcher?.restartLogcat()
                } else {
                    stopSelf()
                }
            }
            ACTION_KEEPALIVE -> {
                if (running.value) {
                    KeepAlive.ensureOverlay(this)
                    LogBus.log("[保活] 已按磁贴/指令挂载常驻悬浮窗")
                } else {
                    startSync(tempForeground = tempFg)
                }
            }
            else -> startSync(tempForeground = tempFg)
        }
        return if (running.value) START_STICKY else START_NOT_STICKY
    }

    private fun startSync(tempForeground: Boolean = false) {
        if (running.value) return
        running.value = true
        store.lastEnabled = true
        paused = store.paused
        RelayState.setPaused(paused)

        val notify = store.notifyEnabled() || tempForeground
        if (notify) {
            if (!Permissions.hasNotifications(this)) {
                FaultJournal.record("notification_permission_denied")
                LogBus.log("通知权限未授予，按约定不启用前台服务")
                running.value = false
                stopSelf()
                return
            }
            if (!canUseSpecialUse(this)) {
                LogBus.log("specialUse 前台服务被系统拒绝（appops），停止")
                running.value = false
                stopSelf()
                return
            }
            if (!startForegroundSafely("正在启动…")) {
                running.value = false
                stopSelf()
                return
            }
            if (tempForeground && !store.notifyEnabled()) {
                stopForegroundNotification("[通知] 临时前台唤醒已完成，按设置撤掉常驻通知")
            }
        } else {
            LogBus.log("[通知] 无通知模式：本次启动不调用 startForeground")
            cancelNotification()
        }

        config = store.load()
        RelayState.setConfig(config)
        RelayState.status(ConnStatus.CONNECTING)

        val errors = ConfigParser.validate(config)
        if (errors.isNotEmpty()) {
            LogBus.log("配置不完整，未启动连接：" + errors.joinToString("；"))
            running.value = false
            store.lastEnabled = false
            NotificationHelper.clearGuardHint(this)
            RelayState.status(ConnStatus.STOPPED)
            updateNotification("配置不完整，请在应用内填写", false)
            if (foregroundMode) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                foregroundMode = false
            }
            cancelNotification()
            stopSelf()
            return
        }
        KeepAlive.ensureOverlay(this)
        KeepAlive.scheduleWatchdog(this)
        registerWakeSignals()
        startHealerLoop()
        ShizukuSync.onServiceStarted(this)
        if (!UsbSync.enabled) UsbSync.restore(this)
        launchBoot(config)
    }

    private fun launchBoot(config: AppConfig) {
        startupJob?.cancel()
        startupJob = scope.launch(Dispatchers.Main.immediate) { boot(config) }
    }

    private suspend fun boot(config: AppConfig) {
        try {
            LogBus.log("派生密钥（Argon2id, 64 MiB, t=3）…")
            cryptoKey = kotlinx.coroutines.withContext(Dispatchers.IO) { ClipCrypto.deriveKey(config.passphrase, config.managedRoomId ?: config.token) }
            LogBus.log("密钥就绪")

            clipboard = ClipboardIO(this)
            overlay = OverlayReader(this, clipboard)
            val w = ClipboardWatcher(this, clipboard, overlay) { snapshot, source ->
                onLocalClipboard(snapshot, source)
            }
            watcher = w
            w.start()

            val c = RelayClient(
                scope,
                { status, reason -> onConnection(status, reason) },
                { blob, id -> onRemoteBlob(blob, id) },
                { message -> onServerError(message) },
                { scope.launch(Dispatchers.Main.immediate) {
                    if (this@RelayService.config.token == config.token) {
                        shutdown()
                        FaultJournal.record("membership_revoked")
                        LogBus.log("房间成员身份已失效，请向管理员获取新邀请。")
                    }
                } },
                { id, ev, ts ->
                    if (store.transfersEnabled) {
                        TransferEvents.emit(id, ev, ts)
                        if (ev == "offer" || ev == "cancelled" || ev == "rejected" || ev == "done") {
                            scope.launch(Dispatchers.IO) { checkIncoming() }
                        }
                    }
                }
            )
            client = c
            c.connect(config.wsUrl(), config.token)
            updateNotification("连接中…", paused)
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            FaultJournal.record("service_start_failed")
            LogBus.log("启动失败：" + t.javaClass.simpleName)
            shutdown()
        }
    }

    private fun onConnection(status: ConnStatus, reason: String) {
        RelayState.status(status)
        when (status) {
            ConnStatus.CONNECTED -> {
                inFlightOutbound = null
                updateNotification("已连接 · 设备 " + config.device, paused)
                flushPendingShare()
                flushPendingOutbound()
            }
            ConnStatus.RECONNECTING -> {
                val recent = inFlightOutbound
                if (recent != null && !paused && SystemClock.elapsedRealtime() - recent.third <= 8_000L) {
                    inFlightOutbound = null
                    if (pendingOutbound == null) {
                        pendingOutbound = recent.first to recent.second
                        LogBus.log("发送后连接中断，已转入待发队列等待重连补发")
                    }
                }
                updateNotification("重连中…", paused)
            }
            ConnStatus.CONNECTING -> updateNotification("连接中…", paused)
            ConnStatus.STOPPED -> Unit
        }
    }

    private fun flushPendingOutbound() {
        val pending = pendingOutbound ?: return
        pendingOutbound = null
        if (paused) return
        scope.launch {
            LogBus.log("连接已恢复，自动补发暂存的剪贴板内容")
            onLocalClipboard(pending.first, pending.second)
        }
    }

    private fun flushPendingShare() {
        val pending = takePendingShare() ?: return
        scope.launch {
            onLocalClipboard(pending, "share")
        }
    }

    private fun onServerError(message: String) {
        FaultJournal.record("relay_rejected_frame")
        LogBus.log("服务端错误：" + message)
    }

    private fun onLocalClipboard(snapshot: ClipSnapshot, source: String) {
        if (paused) {
            LogBus.log("暂停中，不发送本地内容")
            return
        }
        val forced = source == "tile" || source == "manual" || source == "share"
        val copyAction = source == "复制动作"
        val forceLabel = when (source) {
            "tile" -> "[磁贴] 强制同步"
            "share" -> "[系统分享]"
            else -> "[立即同步]"
        }
        if (snapshot.kind == ClipSnapshot.Kind.IMAGE && !store.imagesEnabled()) {
            LogBus.log("图片同步已关闭，跳过：" + snapshot.kind.name)
            if (forced) keepAliveLog(forceLabel + "：图片同步已关闭")
            if (copyAction) keepAliveLog("[触发] 复制动作：图片同步已关闭")
            return
        }
        val key = cryptoKey
        if (key == null) {
            pendingOutbound = snapshot to source
            LogBus.log("密钥初始化中，已暂存最新剪贴板等待就绪补发")
            return
        }
        try {
            val payload = when (snapshot.kind) {
                ClipSnapshot.Kind.TEXT -> ClipPayload.Text(snapshot.text ?: return)
                ClipSnapshot.Kind.IMAGE -> ClipPayload.Image(
                    snapshot.mime,
                    snapshot.width,
                    snapshot.height,
                    ClipCrypto.b64(snapshot.png ?: return)
                )
            }
            val plain = PayloadCodec.encode(payload)
            val limit = store.maxPayloadBytes()
            if (plain.size > limit) {
                LogBus.log("明文 " + plain.size + " 字节超过上限 " + (limit / 1024 / 1024) + " MiB，未发送")
                if (forced) keepAliveLog(forceLabel + "：内容超过上限，未发送")
                return
            }
            val blob = ClipCrypto.seal(key, plain)
            if (blob.n.length + blob.c.length > 8 * 1024 * 1024) {
                LogBus.log("密文超过 8 MiB，未发送")
                return
            }
            val frame = Wire.pushFrame(config.device, blob)
            if (client?.send(frame) == true) {
                Trace.record("queued",frame.length.toLong())
                inFlightOutbound = Triple(snapshot, source, SystemClock.elapsedRealtime())
                RelayState.sync("发送", snapshot.preview())
                val kindLabel = if (snapshot.kind == ClipSnapshot.Kind.IMAGE) "图片 " else "文本 "
                if (forced) {
                    keepAliveLog(forceLabel + "：已发送（" + frame.length + " 字节）")
                    if (source == "share") {
                        ClipboardIO.toast(
                            if (snapshot.kind == ClipSnapshot.Kind.IMAGE) "图片已发送到剪贴桥" else "已发送到剪贴桥"
                        )
                    }
                } else if (copyAction) {
                    keepAliveLog("[触发] 复制动作：已发送（" + frame.length + " 字节）")
                } else {
                    LogBus.log("已发送" + kindLabel + "（帧 " + frame.length + " 字节）")
                }
                updateNotification("已连接 · 最近发送 " + snapshot.kind.name, paused)
            } else {
                pendingOutbound = snapshot to source
                client?.wakeFromIdleSleep("pending_outbound")
                if (forced) {
                    keepAliveLog(forceLabel + "：当前未连接，已暂存等待重连自动补发")
                } else {
                    LogBus.log("当前未连接，已暂存最新内容等待重连补发：" + snapshot.kind.name)
                }
            }
        } catch (t: Throwable) {
            FaultJournal.record("encrypt_failed")
            LogBus.log("加密或发送失败：" + t.javaClass.simpleName + " " + (t.message ?: ""))
            if (forced) keepAliveLog(forceLabel + "：失败（" + t.javaClass.simpleName + "）")
        }
    }

    private fun onRemoteBlob(blob: WireBlob, id: String?): Boolean {
        val key = cryptoKey ?: return false
        if (blob.n.length.toLong() + blob.c.length > 8 * 1024 * 1024) {
            LogBus.log("收到超限密文，已丢弃")
            return false
        }
        val plain = ClipCrypto.open(key, Blob(blob.n, blob.c))
        if (plain == null) {
            FaultJournal.record("decrypt_failed")
            LogBus.log("解密失败：口令不一致或密文损坏（id=" + (id ?: "?").take(8) + "）")
            return false
        }
        if (plain.size > store.maxPayloadBytes()) {
            LogBus.log("收到超限明文，已丢弃")
            return false
        }
        val payload = PayloadCodec.decode(plain)
        if (payload == null) {
            LogBus.log("明文不是合法的剪贴板 JSON")
            return false
        }
        if (paused) {
            LogBus.log("暂停中，忽略接收：")
            return false
        }
        when (payload) {
            is ClipPayload.Text -> {
                val bytes = payload.t.toByteArray(Charsets.UTF_8)
                val limit = store.maxPayloadBytes()
                if (bytes.size > limit) {
                    LogBus.log("接收文本超过上限 " + (limit / 1024 / 1024) + " MiB，丢弃")
                    return false
                }
                if (clipboard.writeText(payload.t)) {
                    watcher?.noteRemoteApplied(ClipboardIO.hashText(payload.t))
                    RelayState.sync("接收", payload.preview())
                    LogBus.log("已写入剪贴板（接收）")
                    updateNotification("已连接 · 已接收", paused)
                    return true
                }
            }
            is ClipPayload.Image -> {
                if (!store.imagesEnabled()) {
                    LogBus.log("图片同步已关闭，丢弃接收图片")
                    return false
                }
                val png = ClipCrypto.unb64(payload.b64)
                if (png == null) {
                    LogBus.log("接收图片的 base64 解码失败")
                    return false
                }
                val limit = store.maxPayloadBytes()
                if (png.size > limit) {
                    LogBus.log("接收图片 " + png.size + " 字节超过上限 " + (limit / 1024 / 1024) + " MiB，丢弃")
                    return false
                }
                if (clipboard.writeImage(png, payload.mime)) {
                    watcher?.noteRemoteApplied(ClipboardIO.hashBytes("image", png))
                    RelayState.sync("接收", payload.preview())
                    LogBus.log("已写入剪贴板（接收）")
                    updateNotification("已连接 · 已接收", paused)
                    return true
                }
            }
        }
        return false
    }

    private fun setPaused(value: Boolean) {
        paused = value
        store.paused = value
        if (value) {
            pendingOutbound = null
            inFlightOutbound = null
        }
        RelayState.setPaused(value)
        LogBus.log(if (value) "已暂停：不推送也不写入（连接保持）" else "已恢复同步")
        val text = if (value) "已暂停 · 连接保持" else "已连接 · 设备 " + config.device
        updateNotification(text, value)
    }

    private fun restart() {
        LogBus.log("配置已更新，重建连接")
        client?.close()
        client = null
        watcher?.stop(stopEnhancements = false)
        watcher = null
        cryptoKey = null
        config = store.load()
        RelayState.setConfig(config)
        val errors = ConfigParser.validate(config)
        if (errors.isNotEmpty()) {
            LogBus.log("新配置不完整：" + errors.joinToString("；"))
            updateNotification("配置不完整，请在应用内填写", paused)
            return
        }
        launchBoot(config)
    }

    private fun shutdown() {
        startupJob?.cancel()
        unregisterWakeSignals()
        pendingOutbound = null
        inFlightOutbound = null
        store.lastEnabled = false
        store.paused = false
        NotificationHelper.clearGuardHint(this)
        NetworkSession.stop()
        ShizukuSync.pauseSession(this)
        running.value = false
        healerJob?.cancel()
        healerJob = null
        if (foregroundMode) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foregroundMode = false
        }
        cancelNotification()
        KeepAlive.hideOverlay()
        watcher?.stop(stopEnhancements = true)
        watcher = null
        client?.close()
        client = null
        cryptoKey = null
        paused = false
        RelayState.reset()
        LogBus.log("服务已停止（前台通知与常驻悬浮窗已移除）")
        if (foregroundMode) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foregroundMode = false
        }
        cancelNotification()
        stopSelf()
    }

    private fun registerWakeSignals() {
        if (!wakeSignalsRegistered) {
            try {
                val pm = getSystemService(PowerManager::class.java)
                screenOff = pm != null && !pm.isInteractive
                if (screenOff) {
                    screenOffAtElapsed = SystemClock.elapsedRealtime()
                    scheduleIdleSleep()
                }
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_USER_PRESENT)
                }
                ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                wakeSignalsRegistered = true
            } catch (t: Throwable) {
                LogBus.log("注册屏幕唤醒监听失败：" + t.javaClass.simpleName)
            }
        }
        if (connectivityCallback == null) {
            try {
                val cm = getSystemService(ConnectivityManager::class.java)
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onLost(network: Network) { Trace.record("network_lost") }
                    override fun onAvailable(network: Network) {
                        Trace.record("network_available")
                        client?.nudgeReconnect("network_available")
                    }
                }
                cm.registerDefaultNetworkCallback(cb)
                connectivityCallback = cb
            } catch (t: Throwable) {
                LogBus.log("注册网络状态监听失败：" + t.javaClass.simpleName)
            }
        }
    }

    private fun unregisterWakeSignals() {
        if (wakeSignalsRegistered) {
            wakeSignalsRegistered = false
            try {
                unregisterReceiver(screenReceiver)
            } catch (_: Throwable) {
            }
        }
        connectivityCallback?.let { cb ->
            connectivityCallback = null
            try {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb)
            } catch (_: Throwable) {
            }
        }
    }

    private var pendingFiles = emptySet<String>()
    private fun checkIncoming() {
        if (!store.transfersEnabled) { pendingFiles=emptySet(); return }
        if (config.managedRoomId == null || !Permissions.hasNotifications(this)) return
        try {
            val ids = FileExchange(applicationContext,config).pending()
            val manager = getSystemService(android.app.NotificationManager::class.java)
            if (ids.isEmpty() || !store.transfersEnabled) manager.cancel(102)
            else if (ids != pendingFiles) {
                val open = android.app.PendingIntent.getActivity(this, 102,
                    Intent(this, MainActivity::class.java).putExtra("open_files", true),
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
                NotificationHelper.createChannel(this)
                manager.notify(102, androidx.core.app.NotificationCompat.Builder(this, NotificationHelper.CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat).setContentTitle("有 ${ids.size} 个文件等待接收")
                    .setContentText("打开剪贴桥选择传输方式和保存位置").setAutoCancel(true).setContentIntent(open).build())
            }
            pendingFiles = ids
        } catch (_:Exception) { /* Older relays do not offer file transfer. */ }
    }

    private fun startHealerLoop() {
        if (healerJob?.isActive == true) return
        healerJob = scope.launch {
            var screenOffTicks = 0
            while (isActive) {
                delay(30_000)
                if (screenOff) {
                    screenOffTicks++
                    if (screenOffTicks >= 10) {
                        screenOffTicks = 0
                        AccessibilityHealer.checkAndHeal(this@RelayService, "service_5m_idle")
                    }
                } else {
                    screenOffTicks = 0
                    AccessibilityHealer.checkAndHeal(this@RelayService, "service_30s")
                    checkIncoming()
                }
            }
        }
    }

    private fun stopForegroundNotification(reason: String) {
        if (foregroundMode) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foregroundMode = false
        }
        cancelNotification()
        LogBus.log(reason)
    }

    private fun updateNotification(text: String, paused: Boolean) {
        lastNotificationText = text
        when (
            NotificationHelper.decideActiveNotification(
                foregroundMode = foregroundMode,
                notifyEnabled = store.notifyEnabled(),
                hasExplicitNotifyPref = store.hasExplicitNotifyPref(),
                status = RelayState.state.value.status
            )
        ) {
            ActiveNotificationAction.NONE -> Unit
            ActiveNotificationAction.UPDATE -> NotificationHelper.update(this, text, paused)
            ActiveNotificationAction.REMOVE -> stopForegroundNotification(
                "[通知] 无障碍已绑定且同步已连接，自动撤掉常驻通知"
            )
        }
    }

    private fun applyNotificationMode() {
        if (!running.value) return
        if (store.notifyEnabled()) {
            if (!Permissions.hasNotifications(this)) {
                LogBus.log("[通知] 未授予通知权限，无法开启常驻通知")
                return
            }
            if (!canUseSpecialUse(this)) {
                LogBus.log("[通知] specialUse 被系统拒绝，无法开启常驻通知")
                return
            }
            if (foregroundMode) {
                NotificationHelper.update(this, lastNotificationText, paused)
                LogBus.log("[通知] 常驻通知已开启，仅刷新内容")
            } else if (startForegroundSafely(lastNotificationText)) {
                LogBus.log("[通知] 常驻通知已开启（startForeground specialUse）")
            } else {
                LogBus.log("[通知] 开启常驻通知失败")
            }
        } else {
            val explicit = store.hasExplicitNotifyPref()
            if (explicit || RelayState.state.value.status == ConnStatus.CONNECTED) {
                stopForegroundNotification(
                    if (explicit) {
                        "[通知] 常驻通知已关闭，不再调用 startForeground"
                    } else {
                        "[通知] 无障碍已绑定且同步已连接，自动撤掉常驻通知"
                    }
                )
            } else if (foregroundMode) {
                NotificationHelper.update(this, lastNotificationText, paused)
            }
        }
    }

    private fun cancelNotification() {
        try {
            NotificationManagerCompat.from(this).cancel(NotificationHelper.NOTIFICATION_ID)
        } catch (t: Throwable) {
            // no notification posted
        }
    }

    private fun startForegroundSafely(text: String): Boolean {
        return try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
            } else {
                0
            }
            ServiceCompat.startForeground(
                this,
                NotificationHelper.NOTIFICATION_ID,
                NotificationHelper.build(this, text, paused),
                type
            )
            foregroundMode = true
            lastNotificationText = text
            true
        } catch (security: SecurityException) {
            LogBus.log("startForeground 被拒绝：" + (security.message ?: ""))
            false
        } catch (t: Throwable) {
            LogBus.log("startForeground 失败：" + t.javaClass.simpleName + " " + (t.message ?: ""))
            false
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        keepAliveLog("[保活] 最近任务被划掉（onTaskRemoved），排 2 秒恢复广播")
        KeepAlive.scheduleRestart(this, 2000)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        unregisterWakeSignals()
        pendingOutbound = null
        inFlightOutbound = null
        healerJob?.cancel()
        healerJob = null
        idleSleepJob?.cancel()
        idleSleepJob = null
        KeepAlive.hideOverlay()
        watcher?.stop(stopEnhancements = false)
        watcher = null
        client?.close()
        client = null
        NetworkSession.stop()
        ShizukuSync.pauseSession(this)
        if (UsbSync.enabled) UsbSync.detachForRestart(this)
        running.value = false
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val IDLE_SLEEP_DELAY_MS = 2 * 60_000L
        const val EXTRA_TEMP_FOREGROUND = "temp_foreground"
        const val ACTION_START = "com.loez.cliprelay.action.START"
        const val ACTION_STOP = "com.loez.cliprelay.action.STOP"
        const val ACTION_PAUSE = "com.loez.cliprelay.action.PAUSE"
        const val ACTION_RESUME = "com.loez.cliprelay.action.RESUME"
        const val ACTION_RELOAD = "com.loez.cliprelay.action.RELOAD"
        const val ACTION_LOG_ACCESS_GRANTED = "com.loez.cliprelay.action.LOG_ACCESS_GRANTED"
        const val ACTION_KEEPALIVE = "com.loez.cliprelay.action.KEEPALIVE"
        const val ACTION_NOTIFICATION_MODE = "com.loez.cliprelay.action.NOTIFICATION_MODE"

        @Volatile
        private var startInFlight = false

        val running = MutableStateFlow(false)

        @Volatile
        private var activeInstance: RelayService? = null

        @Volatile
        private var pendingShareSnapshot: ClipSnapshot? = null

        @Volatile
        private var pendingShareAt: Long = 0L

        @Synchronized
        private fun setPendingShare(snapshot: ClipSnapshot) {
            pendingShareSnapshot = snapshot
            pendingShareAt = System.currentTimeMillis()
        }

        @Synchronized
        private fun takePendingShare(): ClipSnapshot? {
            val snap = pendingShareSnapshot ?: return null
            pendingShareSnapshot = null
            return if (System.currentTimeMillis() - pendingShareAt <= 15_000) snap else null
        }

        /** Sends a user-shared image or text snapshot directly to peers, starting the relay if needed. */
        fun sendShared(context: Context, snapshot: ClipSnapshot): String? {
            val store = ConfigStore(context)
            if (ConfigParser.validate(store.load()).isNotEmpty()) {
                return "请先在剪贴桥内配置连接"
            }
            if (snapshot.kind == ClipSnapshot.Kind.IMAGE && !store.imagesEnabled()) {
                return "图片同步已关闭，请在同步设置中开启"
            }
            val service = activeInstance
            if (service != null && running.value) {
                if (service.paused) return "同步已暂停，请先恢复"
                if (RelayState.state.value.status == ConnStatus.CONNECTED && service.cryptoKey != null) {
                    service.scope.launch { service.onLocalClipboard(snapshot, "share") }
                    return null
                }
                setPendingShare(snapshot)
                return "正在连接中转，连上后自动发送"
            }
            setPendingShare(snapshot)
            val started = start(context)
            return if (started) "正在启动剪贴桥并发送…" else "无法启动同步服务，请打开剪贴桥检查权限"
        }

        /** Idempotent: the notification listener, tile, alarm receiver and watchdog all call this. */
        @Synchronized
        fun ensureRunning(context: Context): Boolean {
            if (running.value) return true
            keepAliveLog("[保活] ensureRunning：服务未运行，准备启动")
            return start(context)
        }

        /** System callbacks may restore a previously enabled relay. */
        fun restoreIfEnabled(context: Context): Boolean {
            if (!ConfigStore(context).lastEnabled) return false
            return ensureRunning(context)
        }

        /**
         * Safe entry point for BOOT_COMPLETED / MY_PACKAGE_REPLACED / Shizuku binder wakeups.
         * Guards against Direct Boot locked storage and Android 8+ background startService restrictions.
         */
        fun restoreFromSystemBroadcast(context: Context, reason: String): Boolean {
            val um = context.getSystemService(android.os.UserManager::class.java)
            if (um != null && !um.isUserUnlocked) {
                LogBus.log("恢复延后（$reason）：用户尚未首次解锁")
                return false
            }
            val store = ConfigStore(context)
            if (!store.lastEnabled) return false
            if (running.value || startInFlight) return true
            return start(context, allowTempForegroundFallback = true)
        }

        fun showKeepAlive(context: Context) {
            if (!running.value) return
            send(context, ACTION_KEEPALIVE)
        }

        fun start(context: Context, allowTempForegroundFallback: Boolean = false): Boolean {
            val store = ConfigStore(context)
            val notify = store.notifyEnabled()
            if (notify && !Permissions.hasNotifications(context)) {
                LogBus.log("未授予通知权限，不启动前台服务")
                return false
            }
            if (notify && !canUseSpecialUse(context)) {
                LogBus.log("specialUse 前台服务权限被拒绝（appops），不启动")
                return false
            }
            val intent = Intent(context, RelayService::class.java).setAction(ACTION_START)
            startInFlight = true
            return try {
                if (notify) {
                    ContextCompat.startForegroundService(context, intent)
                    LogBus.log("[通知] 以 startForegroundService 启动")
                } else {
                    context.startService(intent)
                    LogBus.log("[通知] 以 startService 启动（无通知模式）")
                }
                true
            } catch (t: IllegalStateException) {
                if (!notify && allowTempForegroundFallback &&
                    Permissions.hasNotifications(context) && canUseSpecialUse(context)
                ) {
                    return try {
                        intent.putExtra(EXTRA_TEMP_FOREGROUND, true)
                        ContextCompat.startForegroundService(context, intent)
                        LogBus.log("[通知] 后台限制下改用临时 startForegroundService 唤醒")
                        true
                    } catch (inner: Throwable) {
                        LogBus.log("临时前台唤醒失败：" + inner.javaClass.simpleName)
                        false
                    }
                }
                LogBus.log("启动服务失败（notify=$notify）：${t.javaClass.name} ${t.message ?: ""}")
                false
            } catch (t: Throwable) {
                LogBus.log(
                    "启动服务失败（notify=" + notify + "）：" +
                        t.javaClass.name + " " + (t.message ?: "")
                )
                false
            } finally {
                startInFlight = false
            }
        }

        fun stop(context: Context) {
            send(context, ACTION_STOP)
        }

        fun pause(context: Context) {
            send(context, ACTION_PAUSE)
        }

        fun resume(context: Context) {
            send(context, ACTION_RESUME)
        }

        fun reload(context: Context) {
            send(context, ACTION_RELOAD)
        }

        fun onLogAccessGranted(context: Context) {
            if (!running.value) return
            send(context, ACTION_LOG_ACCESS_GRANTED)
        }

        fun applyNotificationMode(context: Context) {
            if (!running.value) return
            send(context, ACTION_NOTIFICATION_MODE)
        }

        private fun send(context: Context, action: String) {
            try {
                context.startService(Intent(context, RelayService::class.java).setAction(action))
            } catch (t: Throwable) {
                LogBus.log("服务指令发送失败（" + action + "）：" + t.javaClass.simpleName)
            }
        }

        /** Android 14+ gates special-use FGS through appops; deny means we must not run. */
        fun canUseSpecialUse(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
            return try {
                val ops = context.getSystemService(AppOpsManager::class.java)
                val mode = ops.unsafeCheckOpNoThrow(
                    "android:foreground_service_special_use",
                    Process.myUid(),
                    context.packageName
                )
                mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_DEFAULT
            } catch (t: Throwable) {
                LogBus.log("specialUse appops 检查异常，按允许处理：" + t.javaClass.simpleName)
                true
            }
        }
    }
}
