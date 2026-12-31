package com.loez.cliprelay

import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.io.DataInputStream
import java.io.FileInputStream

/**
 * Manages the optional persistent Shizuku UserService clipboard enhancer.
 * Mutually exclusive with UsbSync. Rebinds automatically across same-signature APK updates
 * once the user has explicitly enabled it and granted Shizuku permission.
 */
internal object ShizukuSync {
    const val STOP = "com.loez.cliprelay.STOP_SHIZUKU"
    private const val NOTICE = 104
    private const val REQUEST_CODE = 418
    private const val PREFS = "shizuku_sync"
    private const val KEY_ENABLED = "enabled"
    private const val ACTIVE = "增强已启用 · 正在监听新复制的文字"

    val status = MutableStateFlow("")
    private val _enabledFlow = MutableStateFlow(false)
    val enabledFlow: StateFlow<Boolean> = _enabledFlow

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var listenersInstalled = false
    @Volatile private var appContext: Context? = null
    @Volatile private var monitor: IShizukuClipMonitor? = null
    @Volatile private var bound = false
    @Volatile private var binding = false
    @Volatile private var bindGen = 0L
    @Volatile private var retryJob: Job? = null
    @Volatile private var bindTimeoutJob: Job? = null
    @Volatile private var retryAttempt = 0
    @Volatile private var userArgs: Shizuku.UserServiceArgs? = null

    val active: Boolean
        get() = bound && monitor != null && status.value == ACTIVE && RelayService.running.value

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    private fun setEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, value).apply()
        _enabledFlow.value = value
    }

    private fun visible(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        return Permissions.hasNotifications(context) &&
            manager.getNotificationChannel(NotificationHelper.CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun allowed(context: Context): Boolean {
        if (!active || RelayState.state.value.paused || !visible(context)) return false
        val power = context.getSystemService(PowerManager::class.java)
        val lock = context.getSystemService(KeyguardManager::class.java)
        return power.isInteractive && !lock.isDeviceLocked
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener {
        val ctx = appContext ?: return@OnBinderReceivedListener
        retryAttempt = 0
        if (!isEnabled(ctx)) return@OnBinderReceivedListener
        LogBus.log("[Shizuku 增强] 收到 Shizuku 服务连接，准备自动恢复监听")
        if (!RelayService.running.value && ConfigStore(ctx).lastEnabled) {
            RelayService.restoreFromSystemBroadcast(ctx, "shizuku_binder")
        }
        tryBind(ctx)
    }

    private val binderDead = Shizuku.OnBinderDeadListener {
        val ctx = appContext ?: return@OnBinderDeadListener
        clearConnection(ctx)
        if (isEnabled(ctx)) {
            status.value = "Shizuku 未运行，已回退普通模式（启动 Shizuku 后自动恢复）"
            LogBus.log("[Shizuku 增强] Shizuku 服务已断开，已回退普通模式")
        }
    }

    private val sink = object : IShizukuClipSink.Stub() {
        override fun onReady(uid: Int) {
            val ctx = appContext ?: return
            if (!isEnabled(ctx) || !RelayService.running.value) {
                unbind(ctx)
                return
            }
            retryAttempt = 0
            status.value = ACTIVE
            // Push the latest switch state after start() to close any toggle race during bind.
            scope.launch {
                runCatching { monitor?.setSkipSensitive(ConfigStore(ctx).skipSensitiveEnabled()) }
            }
            postNotification(ctx)
            LogBus.log("[Shizuku 增强] 监听已就绪（uid=$uid）")
        }

        override fun onText(text: String) {
            val ctx = appContext ?: return
            if (!allowed(ctx)) return
            val store = ConfigStore(ctx)
            if (text.toByteArray(Charsets.UTF_8).size > store.maxPayloadBytes()) return
            scope.launch {
                if (allowed(ctx)) ClipboardWatcher.enhancedText(text, "Shizuku 文字增强")
            }
        }

        override fun onLargeText(fd: ParcelFileDescriptor?, byteLen: Int) {
            if (fd == null) return
            val ctx = appContext ?: run { runCatching { fd.close() }; return }
            if (byteLen <= 0 || byteLen > ClipboardIO.MAX_PAYLOAD_BYTES || !allowed(ctx)) {
                runCatching { fd.close() }
                return
            }
            scope.launch {
                try {
                    fd.use { pfd ->
                        val data = ByteArray(byteLen)
                        DataInputStream(FileInputStream(pfd.fileDescriptor)).use { it.readFully(data) }
                        if (allowed(ctx) && byteLen <= ConfigStore(ctx).maxPayloadBytes()) {
                            val text = data.decodeToString(throwOnInvalidSequence = true)
                            ClipboardWatcher.enhancedText(text, "Shizuku 文字增强")
                        }
                    }
                } catch (t: Throwable) {
                    LogBus.log("[Shizuku 增强] 读取大文本失败：" + t.javaClass.simpleName)
                }
            }
        }

        override fun onImageCopied() {
            val ctx = appContext ?: return
            if (!allowed(ctx) || !ConfigStore(ctx).imagesEnabled()) return
            ClipboardWatcher.enhancedImage("Shizuku 图片")
        }

        override fun onError(reason: String) {
            LogBus.log("[Shizuku 增强] 监听异常：$reason")
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val ctx = appContext ?: return
            val accepted = synchronized(this@ShizukuSync) {
                if (!binding || userArgs == null || !isEnabled(ctx) || !RelayService.running.value) {
                    false
                } else {
                    bindTimeoutJob?.cancel()
                    bindTimeoutJob = null
                    binding = false
                    bound = true
                    monitor = IShizukuClipMonitor.Stub.asInterface(binder)
                    true
                }
            }
            if (!accepted) {
                runCatching { IShizukuClipMonitor.Stub.asInterface(binder)?.destroy() }
                return
            }
            scope.launch {
                try {
                    val skip = ConfigStore(ctx).skipSensitiveEnabled()
                    monitor?.start(sink, skip)
                } catch (t: Throwable) {
                    LogBus.log("[Shizuku 增强] 启动监听失败：" + t.javaClass.simpleName)
                    clearConnection(ctx)
                    scheduleRetry(ctx)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            val ctx = appContext ?: return
            clearConnection(ctx)
            if (isEnabled(ctx) && RelayService.running.value) {
                status.value = "Shizuku 监听断开，正在尝试重连…"
                scheduleRetry(ctx)
            }
        }
    }

    @Synchronized
    fun installListeners(context: Context) {
        val app = context.applicationContext
        appContext = app
        _enabledFlow.value = isEnabled(app)
        if (listenersInstalled) return
        listenersInstalled = true
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceived)
            Shizuku.addBinderDeadListener(binderDead)
        } catch (t: Throwable) {
            LogBus.log("[Shizuku 增强] 注册 Binder 监听失败：" + t.javaClass.simpleName)
        }
        if (isEnabled(app) && !active) {
            status.value = "等待同步服务与 Shizuku 就绪…"
        }
    }

    fun onServiceStarted(context: Context) {
        installListeners(context)
        if (isEnabled(context)) {
            tryBind(context.applicationContext)
        }
    }

    /** Caller should invoke from Dispatchers.IO so Binder checks never block the UI thread. */
    fun enable(context: Context): String {
        val app = context.applicationContext
        installListeners(app)
        if (!RelayService.running.value) {
            status.value = "请先启动同步服务"
            return "请先启动同步服务"
        }
        if (!visible(app)) {
            status.value = "请先允许剪贴桥发送通知"
            return "请先允许剪贴桥发送通知"
        }
        if (!Shizuku.pingBinder()) {
            status.value = "Shizuku 未运行，请先启动 Shizuku"
            return "Shizuku 未运行，请先启动 Shizuku"
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            status.value = "等待授予 Shizuku 权限"
            return "NEED_PERMISSION"
        }
        // Stop UsbSync outside ShizukuSync monitor to avoid AB-BA lock inversion deadlock.
        if (UsbSync.enabled || UsbSync.hasPendingOptIn(app)) {
            UsbSync.stop(app)
        }
        synchronized(this) {
            setEnabled(app, true)
            retryAttempt = 0
        }
        tryBind(app)
        return "已开启，正在连接 Shizuku 监听…"
    }

    suspend fun requestPermission(context: Context): Boolean {
        val app = context.applicationContext
        installListeners(app)
        if (!Shizuku.pingBinder()) return false
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
        val result = CompletableDeferred<Boolean>()
        val listener = Shizuku.OnRequestPermissionResultListener { code, grant ->
            if (code == REQUEST_CODE) result.complete(grant == PackageManager.PERMISSION_GRANTED)
        }
        Shizuku.addRequestPermissionResultListener(listener)
        return try {
            Shizuku.requestPermission(REQUEST_CODE)
            withTimeoutOrNull(60_000) { result.await() } == true
        } finally {
            Shizuku.removeRequestPermissionResultListener(listener)
        }
    }

    fun onSkipSensitiveChanged(skipSensitive: Boolean) {
        val remote = monitor ?: return
        scope.launch {
            runCatching { remote.setSkipSensitive(skipSensitive) }
                .onFailure { LogBus.log("[Shizuku 增强] 同步敏感内容开关失败：" + it.javaClass.simpleName) }
        }
    }

    fun stop(context: Context) {
        val app = context.applicationContext
        synchronized(this) {
            setEnabled(app, false)
            retryJob?.cancel()
            retryJob = null
            bindTimeoutJob?.cancel()
            bindTimeoutJob = null
            retryAttempt = 0
        }
        unbind(app)
        status.value = ""
        LogBus.log("[Shizuku 增强] 已关闭")
    }

    /** Stops the UserService while preserving the user's opt-in across relay service restarts. */
    fun pauseSession(context: Context) {
        val app = context.applicationContext
        synchronized(this) {
            retryJob?.cancel()
            retryJob = null
            bindTimeoutJob?.cancel()
            bindTimeoutJob = null
        }
        unbind(app)
        if (isEnabled(app)) {
            status.value = "同步服务已停止，启动后自动恢复"
        }
    }

    @Synchronized
    private fun tryBind(context: Context) {
        if (!isEnabled(context)) return
        if (!RelayService.running.value) {
            status.value = "同步服务已停止，启动后自动恢复"
            return
        }
        if (!visible(context)) {
            status.value = "请先允许剪贴桥发送通知"
            return
        }
        if (!Shizuku.pingBinder()) {
            status.value = "Shizuku 未运行，已回退普通模式（启动 Shizuku 后自动恢复）"
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            status.value = "Shizuku 授权已失效，请重新授权"
            return
        }
        if (bound || binding) return
        binding = true
        val gen = ++bindGen
        status.value = "正在连接 Shizuku 监听…"
        val args = Shizuku.UserServiceArgs(ComponentName(context, ShizukuClipService::class.java))
            .daemon(false)
            .processNameSuffix("clip_enhancer")
            .version(BuildConfig.VERSION_CODE)
        userArgs = args
        try {
            Shizuku.bindUserService(args, connection)
            bindTimeoutJob?.cancel()
            bindTimeoutJob = scope.launch {
                delay(10_000L)
                val staleArgs = synchronized(this@ShizukuSync) {
                    if (binding && !bound && bindGen == gen && userArgs === args) {
                        bindGen++
                        binding = false
                        userArgs = null
                        bindTimeoutJob = null
                        args
                    } else {
                        null
                    }
                }
                if (staleArgs != null && isEnabled(context) && RelayService.running.value) {
                    LogBus.log("[Shizuku 增强] 绑定超时，准备重试")
                    runCatching { Shizuku.unbindUserService(staleArgs, connection, true) }
                    scheduleRetry(context)
                }
            }
        } catch (t: Throwable) {
            binding = false
            userArgs = null
            LogBus.log("[Shizuku 增强] bindUserService 失败：" + t.javaClass.simpleName)
            scheduleRetry(context)
        }
    }

    @Synchronized
    private fun scheduleRetry(context: Context) {
        if (!isEnabled(context) || !RelayService.running.value) return
        val delayMs = EnhancementBackoff.delayForAttempt(retryAttempt)
        if (delayMs == null) {
            status.value = "Shizuku 监听连接失败，已回退普通模式"
            LogBus.log("[Shizuku 增强] 已达到最大重试次数，回退普通模式")
            return
        }
        retryAttempt++
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(delayMs)
            tryBind(context)
        }
    }

    private fun unbind(context: Context) {
        val args = synchronized(this) {
            bindGen++
            val saved = userArgs
            userArgs = null
            saved
        }
        clearConnection(context)
        if (args != null) {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
        }
    }

    private fun clearConnection(context: Context) {
        synchronized(this) {
            bindGen++
            bindTimeoutJob?.cancel()
            bindTimeoutJob = null
            bound = false
            binding = false
            monitor = null
        }
        context.getSystemService(NotificationManager::class.java).cancel(NOTICE)
    }

    private fun postNotification(context: Context) {
        if (!visible(context)) return
        val manager = context.getSystemService(NotificationManager::class.java)
        val stop = PendingIntent.getService(
            context,
            NOTICE,
            Intent(context, RelayService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            context,
            NOTICE,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notice = NotificationCompat.Builder(context, NotificationHelper.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("剪贴桥 · Shizuku 增强")
            .setContentText("解锁时监听新复制的文字，应用更新后自动恢复")
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .addAction(0, "关闭增强", stop)
            .build()
        runCatching { manager.notify(NOTICE, notice) }
    }
}
