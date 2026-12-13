package com.loez.cliprelay

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.channels.Channel
import androidx.core.app.NotificationCompat
import java.io.DataInputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

/** A session needs both an explicit phone opt-in and a local Shell peer. */
internal object UsbSync {
    const val STOP = "com.loez.cliprelay.STOP_USB"
    private const val NOTICE = 103
    private const val WAIT = "等待 Mac 激活，请在两分钟内连接 USB"
    private const val ACTIVE = "增强已启用 · 正在监听新复制的文字"
    val status = MutableStateFlow("")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var session: Job? = null
    @Volatile private var peer: ParcelFileDescriptor? = null
    @Volatile private var waiting: Channel<ParcelFileDescriptor>? = null
    val enabled get() = session != null
    val active get() = enabled && status.value == ACTIVE

    private fun preferences(context: Context) =
        context.getSharedPreferences("usb_sync", Context.MODE_PRIVATE)

    fun restore(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(NOTICE)
        if (preferences(context).getBoolean("previous", false))
            status.value = "当前为普通模式，打开后可用 Mac 重新激活"
    }

    @Synchronized fun start(context: Context) {
        if (enabled) return
        val app = context.applicationContext
        if (!RelayService.running.value) { status.value = "请先启动同步服务"; return }
        if (!visible(app)) { status.value = "请先允许剪贴桥发送通知"; return }
        val connections = Channel<ParcelFileDescriptor>(Channel.RENDEZVOUS, onUndeliveredElement = { it.close() })
        waiting = connections
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var reason = "激活超时，请重新开启"
            try {
                val socket = withTimeoutOrNull(120000) { connections.receive() } ?: return@launch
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
                    if (session == coroutineContext.job) finish(app, reason)
                }
            }
        }
        session = job
        status.value = WAIT
        job.start()
    }

    fun connect(remote: IBinder) {
        val connections = waiting ?: return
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
        check(input.readInt() == 0x43524231)
        val manager = context.getSystemService(NotificationManager::class.java)
        val stop = PendingIntent.getService(context, 103, Intent(context, RelayService::class.java)
            .setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(context, 103, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val notice = NotificationCompat.Builder(context, NotificationHelper.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat).setContentTitle("剪贴桥 · 文字增强")
            .setContentText("解锁时监听新复制的文字，供当前房间同步")
            .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true).addAction(0, "关闭增强", stop).build()
        synchronized(this) {
            check(peer === socket && visible(context))
            manager.notify(NOTICE, notice)
        }
        output.write(1)
        check(input.readInt() == -2)
        synchronized(this) {
            check(peer === socket)
            preferences(context).edit().putBoolean("previous", true).apply()
            status.value = ACTIVE
            deadline.cancel()
            LogBus.log("USB 文字增强已启用")
        }
        val store = ConfigStore(context)
        val lock = context.getSystemService(android.app.KeyguardManager::class.java)
        val power = context.getSystemService(android.os.PowerManager::class.java)
        fun allowed() = active && !RelayState.state.value.paused && power.isInteractive && !lock.isDeviceLocked
        while (currentCoroutineContext().isActive) {
            val size = input.readInt()
            if (!active || !visible(context)) break
            when (size) {
                0 -> output.write(if (allowed()) 1 else 0)
                -1 -> if (allowed() && store.imagesEnabled()) ClipboardWatcher.usbImage()
                in 1..ClipboardIO.MAX_PAYLOAD_BYTES -> {
                    val data = ByteArray(size)
                    input.readFully(data)
                    if (allowed() && size <= store.maxPayloadBytes())
                        ClipboardWatcher.usbText(data.decodeToString(throwOnInvalidSequence = true))
                }
                else -> error("Unexpected USB frame")
            }
        }
    }

    @Synchronized fun stop(context: Context) {
        preferences(context).edit().putBoolean("previous", false).apply()
        session?.cancel()
        finish(context, "")
    }

    private fun finish(context: Context, message: String) {
        session = null
        status.value = message
        waiting = null
        peer?.let { runCatching { Os.shutdown(it.fileDescriptor, OsConstants.SHUT_RDWR) } }
        peer = null
        context.getSystemService(NotificationManager::class.java).cancel(NOTICE)
        LogBus.log(message.ifEmpty { "USB 文字增强已关闭" })
    }
}

class UsbReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.loez.cliprelay.USB") return
        val remote = intent.extras?.getBinder("handshake") ?: return
        UsbSync.connect(remote)
    }
}
