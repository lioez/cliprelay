package com.loez.cliprelay

import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.system.Os
import android.system.OsConstants
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.DataInputStream
import java.io.FileInputStream
import java.io.FileOutputStream

/** A session needs both an explicit phone opt-in and a local Shell peer. */
internal object UsbSync {
    const val STOP = "com.loez.cliprelay.STOP_USB"
    private const val NOTICE = 103
    private const val KEY_PREVIOUS = "previous"
    private const val KEY_BOOT = "boot"
    private const val WAIT = "等待 Mac 激活，请在两分钟内连接 USB"
    private const val WAIT_RECONNECT = "等待增强守护自动重连…"
    private const val ACTIVE = "增强已启用 · 正在监听新复制的文字"

    val status = MutableStateFlow("")
    private val _enabledFlow = MutableStateFlow(false)
    val enabledFlow: StateFlow<Boolean> = _enabledFlow

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var session: Job? = null
    @Volatile private var peer: ParcelFileDescriptor? = null
    @Volatile private var waiting: Channel<ParcelFileDescriptor>? = null
    val enabled get() = session != null
    val active get() = enabled && status.value == ACTIVE && RelayService.running.value

    private fun preferences(context: Context) =
        context.getSharedPreferences("usb_sync", Context.MODE_PRIVATE)

    fun hasPendingOptIn(context: Context): Boolean =
        preferences(context).getBoolean(KEY_PREVIOUS, false)

    fun restore(context: Context) {
        val app = context.applicationContext
        app.getSystemService(NotificationManager::class.java).cancel(NOTICE)
        val prefs = preferences(app)
        if (!prefs.getBoolean(KEY_PREVIOUS, false)) return
        val savedBoot = prefs.getInt(KEY_BOOT, -2)
        val currentBoot = ConfigStore(app).currentBootCount()
        if (UsbProtocol.isSameBoot(savedBoot, currentBoot) && RelayService.running.value && visible(app)) {
            start(app, reconnecting = true)
        } else if (UsbProtocol.isSameBoot(savedBoot, currentBoot)) {
            status.value = "应用已更新，启动同步服务后自动重连增强守护"
        } else {
            status.value = "重启后已恢复普通模式，打开后可用 Mac 重新激活"
        }
    }

    fun start(context: Context, reconnecting: Boolean = false) {
        val app = context.applicationContext
        if (enabled) return
        if (!RelayService.running.value) { status.value = "请先启动同步服务"; return }
        if (!visible(app)) { status.value = "请先允许剪贴桥发送通知"; return }
        // Stop ShizukuSync outside UsbSync monitor to prevent AB-BA lock inversion deadlock.
        if (ShizukuSync.isEnabled(app)) {
            ShizukuSync.stop(app)
        }
        synchronized(this) {
            if (enabled) return
            val connections = Channel<ParcelFileDescriptor>(Channel.RENDEZVOUS, onUndeliveredElement = { it.close() })
            waiting = connections
            val job = scope.launch(start = CoroutineStart.LAZY) {
                var reason = if (reconnecting) "未检测到存活的增强守护，已恢复普通模式" else "激活超时，请重新开启"
                try {
                    val timeoutMs = if (reconnecting) 45_000L else 120_000L
                    val socket = withTimeoutOrNull(timeoutMs) { connections.receive() } ?: return@launch
                    socket.use {
                        synchronized(this@UsbSync) {
                            ensureActive()
                            waiting = null
                            peer = socket
                        }
                        reason = "增强已断开，已恢复普通模式"
                        serve(app, socket)
                    }
                } catch (_: Exception) {
                    reason = "增强已断开，已恢复普通模式"
                } finally {
                    synchronized(this@UsbSync) {
                        if (session == coroutineContext.job) finish(app, reason, explicitStop = false)
                    }
                }
            }
            session = job
            _enabledFlow.value = true
            status.value = if (reconnecting) WAIT_RECONNECT else WAIT
            job.start()
        }
    }

    fun connect(context: Context, remote: IBinder) {
        val app = context.applicationContext
        val connections = waiting
        if (connections == null) {
            // If user already turned USB off while a daemon is retrying in backoff, tell it to exit now.
            if (!enabled && !hasPendingOptIn(app)) {
                sendExplicitStopToHandshake(remote)
            }
            return
        }
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != FIRST_CALL_TRANSACTION || getCallingUid() != 2000 || reply == null) return false
                val fd = ParcelFileDescriptor.CREATOR.createFromParcel(data)
                val ok = waiting === connections && connections.trySend(fd).isSuccess
                if (!ok) fd.close()
                reply.writeInt(if (ok) 1 else 0)
                return true
            }
        }
        val request = Parcel.obtain()
        val result = Parcel.obtain()
        try {
            request.writeStrongBinder(callback)
            remote.transact(IBinder.FIRST_CALL_TRANSACTION, request, result, 0)
        } catch (_: android.os.RemoteException) {
            // The activation process exited. The user can retry until the deadline.
        } finally {
            request.recycle()
            result.recycle()
        }
    }

    private fun sendExplicitStopToHandshake(remote: IBinder) {
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != FIRST_CALL_TRANSACTION || getCallingUid() != 2000 || reply == null) return false
                val fd = ParcelFileDescriptor.CREATOR.createFromParcel(data)
                reply.writeInt(1)
                scope.launch {
                    runCatching {
                        fd.use { pfd ->
                            val input = DataInputStream(FileInputStream(pfd.fileDescriptor))
                            val output = FileOutputStream(pfd.fileDescriptor)
                            if (input.readInt() == UsbProtocol.MAGIC) {
                                output.write(UsbProtocol.FLAG_EXPLICIT_STOP)
                                output.flush()
                            }
                        }
                    }
                }
                return true
            }
        }
        val request = Parcel.obtain()
        val result = Parcel.obtain()
        try {
            request.writeStrongBinder(callback)
            remote.transact(IBinder.FIRST_CALL_TRANSACTION, request, result, 0)
        } catch (_: android.os.RemoteException) {
            // already gone
        } finally {
            request.recycle()
            result.recycle()
        }
    }

    private fun visible(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        return Permissions.hasNotifications(context) &&
            manager.getNotificationChannel(NotificationHelper.CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private suspend fun serve(context: Context, socket: ParcelFileDescriptor) {
        val deadline = scope.launch {
            delay(6000)
            synchronized(this@UsbSync) {
                if (peer === socket && !active)
                    runCatching { Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_RDWR) }
            }
        }
        val input = DataInputStream(FileInputStream(socket.fileDescriptor))
        val output = FileOutputStream(socket.fileDescriptor)
        check(input.readInt() == UsbProtocol.MAGIC)
        val manager = context.getSystemService(NotificationManager::class.java)
        val stop = PendingIntent.getService(context, NOTICE, Intent(context, RelayService::class.java)
            .setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(context, NOTICE, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val notice = NotificationCompat.Builder(context, NotificationHelper.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat).setContentTitle("剪贴桥 · 文字增强")
            .setContentText("解锁时监听新复制的文字，应用更新后自动重连（清除通知不影响生效）")
            .setContentIntent(open).setOnlyAlertOnce(true).addAction(0, "关闭增强", stop).build()
        synchronized(this) {
            check(peer === socket && visible(context))
            manager.notify(NOTICE, notice)
        }
        output.write(UsbProtocol.FLAG_ALLOW_SKIP_SENSITIVE)
        output.flush()
        check(input.readInt() == UsbProtocol.HANDSHAKE_READY)
        val store = ConfigStore(context)
        synchronized(this) {
            check(peer === socket)
            preferences(context).edit()
                .putBoolean(KEY_PREVIOUS, true)
                .putInt(KEY_BOOT, store.currentBootCount())
                .apply()
            status.value = ACTIVE
            deadline.cancel()
            LogBus.log("USB 文字增强已启用")
        }
        val lock = context.getSystemService(KeyguardManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        fun allowed() = active && !RelayState.state.value.paused && power.isInteractive && !lock.isDeviceLocked
        while (currentCoroutineContext().isActive) {
            val size = input.readInt()
            if (!active || !visible(context)) break
            when (size) {
                UsbProtocol.EVENT_CHECK -> {
                    val flag = UsbProtocol.replyFlag(allowed(), store.skipSensitiveEnabled())
                    output.write(flag)
                    output.flush()
                }
                UsbProtocol.EVENT_IMAGE -> if (allowed() && store.imagesEnabled()) ClipboardWatcher.enhancedImage("USB 图片")
                in 1..ClipboardIO.MAX_PAYLOAD_BYTES -> {
                    val data = ByteArray(size)
                    input.readFully(data)
                    if (allowed() && size <= store.maxPayloadBytes())
                        ClipboardWatcher.enhancedText(data.decodeToString(throwOnInvalidSequence = true), "USB 文字增强")
                }
                else -> error("Unexpected USB frame")
            }
        }
    }

    @Synchronized fun stop(context: Context) {
        preferences(context).edit()
            .putBoolean(KEY_PREVIOUS, false)
            .remove(KEY_BOOT)
            .apply()
        session?.cancel()
        finish(context, "", explicitStop = true)
    }

    /** Closes only the in-process socket during service restart so the daemon can reconnect. */
    @Synchronized fun detachForRestart(context: Context) {
        session?.cancel()
        finish(context, "", explicitStop = false)
    }

    private fun finish(context: Context, message: String, explicitStop: Boolean) {
        session = null
        _enabledFlow.value = false
        status.value = message
        waiting = null
        val activePeer = peer
        peer = null
        if (activePeer != null) {
            scope.launch {
                if (explicitStop) {
                    runCatching {
                        FileOutputStream(activePeer.fileDescriptor).write(UsbProtocol.FLAG_EXPLICIT_STOP)
                    }
                }
                runCatching { Os.shutdown(activePeer.fileDescriptor, OsConstants.SHUT_RDWR) }
            }
        }
        context.getSystemService(NotificationManager::class.java).cancel(NOTICE)
        LogBus.log(message.ifEmpty { if (explicitStop) "USB 文字增强已关闭" else "USB 增强连接已释放" })
    }
}

class UsbReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.loez.cliprelay.USB") return
        val remote = intent.extras?.getBinder("handshake") ?: return
        UsbSync.connect(context, remote)
    }
}
