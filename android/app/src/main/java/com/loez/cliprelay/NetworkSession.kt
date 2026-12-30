package com.loez.cliprelay

import android.app.*
import android.content.*
import android.os.*
import android.system.Os
import android.system.OsConstants
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.*

internal data class ProbeState(val id: String = "", val message: String = "", val samples: Int = 0,
    val sockets: Int = 0, val tunnels: Int = 0, val vpn: Boolean = false, val seconds: Int = 0)

internal object NetworkSession {
    val state = MutableStateFlow(ProbeState())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val NOTICE = 197
    const val HIDE = "com.loez.cliprelay.HIDE_NETWORK_NOTICE"
    val hidden = MutableStateFlow(false)
    private var activeNotice: Notification? = null

    @Synchronized fun showNotice(c: Context, show: Boolean) {
        val notice = activeNotice ?: return
        val manager = c.getSystemService(NotificationManager::class.java)
        if (show) manager.notify(NOTICE, notice) else manager.cancel(NOTICE)
        hidden.value = !show
        PluginLog.event(c,state.value.id, if(show) "采集通知已显示" else "已隐藏通知，采集继续")
    }
    @Volatile private var waiting: Channel<ParcelFileDescriptor>? = null
    private var job: Job? = null
    private var peer: ParcelFileDescriptor? = null
    fun file(c: Context, p: Plugin) = File(c.noBackupFilesDir, "network-${p.id}.csv")
    fun visible(c: Context) = Permissions.hasNotifications(c) &&
        c.getSystemService(NotificationManager::class.java).getNotificationChannel(NotificationHelper.CHANNEL_ID)
            ?.importance != NotificationManager.IMPORTANCE_NONE

    @Synchronized fun start(c: Context, p: Plugin) {
        if (job != null) return
        val app = c.applicationContext
        if (!RelayService.running.value || !visible(app)) {
            PluginLog.event(app,p.id,"启动失败 · 同步服务未运行或通知不可用")
            state.value = ProbeState(message = "请先启动剪贴桥同步并允许通知")
            return
        }
        check(p in Plugins(app).installed())
        val connections = Channel<ParcelFileDescriptor>(Channel.RENDEZVOUS, onUndeliveredElement = { it.close() })
        PluginLog.begin(app,p)
        waiting = connections
        state.value = ProbeState(p.id,"等待电脑激活 · 请在两分钟内运行激活脚本")
        val task = scope.launch(start = CoroutineStart.LAZY) {
            var phase = "USB 握手"
            var reason = "激活超时，请重新开启"
            try {
                val socket = withTimeoutOrNull(120000) { connections.receive() } ?: return@launch
                socket.use {
                    synchronized(this@NetworkSession) {
                        ensureActive()
                        waiting = null
                        peer = socket
                    }
                    PluginLog.event(app,p.id,"USB 握手成功，已接入辅助进程")
                    phase = "初始化"
                    reason = collect(app,p,socket) { phase = it }
                }
            } catch (e: Exception) {
                if (!isActive) reason = "已停止采集"
                else {
                    reason = PluginLog.explain(e,phase)
                }
            } finally {
                connections.cancel()
                synchronized(this@NetworkSession) {
                    if (job == coroutineContext.job) {
                        waiting = null
                        peer = null
                        PluginLog.end(app,p.id,reason)
                        job = null
                        activeNotice = null
                        hidden.value = false
                        state.value = ProbeState(message = reason)
                        app.getSystemService(NotificationManager::class.java).cancel(NOTICE)
                    }
                }
            }
        }
        job = task
        task.start()
    }

    @Synchronized fun stop() {
        job?.cancel()
        peer?.let { runCatching { Os.shutdown(it.fileDescriptor,OsConstants.SHUT_RDWR) } }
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

    private suspend fun collect(c: Context, p: Plugin, fd: ParcelFileDescriptor, phase: (String) -> Unit): String {
        val stop = PendingIntent.getBroadcast(c, NOTICE,
            Intent(c, StopNetworkReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(c, NOTICE, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val hide = PendingIntent.getBroadcast(c, NOTICE,
            Intent(c, StopNetworkReceiver::class.java).setAction(HIDE), PendingIntent.FLAG_IMMUTABLE)
        val notice = NotificationCompat.Builder(c,NotificationHelper.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat).setContentTitle("剪贴桥 · ${p.title}")
            .setContentText("正在本机采集连接信息 · 最长 ${p.days} 天")
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(0,"隐藏通知",hide).addAction(0,"停止采集",stop).build()
        synchronized(this) {
            activeNotice = notice
            showNotice(c,true)
        }
        val power = c.getSystemService(PowerManager::class.java)
        val battery = c.getSystemService(BatteryManager::class.java)
        val net = c.getSystemService(android.net.ConnectivityManager::class.java)
        val input = DataInputStream(BufferedInputStream(FileInputStream(fd.fileDescriptor)))
        val output = FileOutputStream(fd.fileDescriptor)
        val deadline = SystemClock.elapsedRealtime() + p.days * 86400000L
        val path = file(c,p)
        var last = emptySet<NetSample>()
        var lastMode = ""
        var count = 0
        var lastWrite = 0L
        var policy = ""
        while (currentCoroutineContext().isActive && RelayService.running.value && visible(c)) {
            val now = SystemClock.elapsedRealtime()
            if (now >= deadline) return "本次采集已到期"
            if (path.length() >= 64L * 1024 * 1024) return "已达到 64 MiB，请导出并清空"
            val low = power.isPowerSaveMode || (!battery.isCharging &&
                battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) in 0..15)
            val interval = p.interval(power.isInteractive,low)
            val idle = power.isDeviceIdleMode
            val currentPolicy = when {
                idle -> "深度休眠，暂停采集"
                low -> "低电量或省电模式 · 每 $interval 秒"
                power.isInteractive -> "亮屏 · 每 $interval 秒"
                else -> "熄屏 · 每 $interval 秒"
            }
            if (currentPolicy != policy) {
                PluginLog.event(c,p.id,currentPolicy)
                policy = currentPolicy
            }
            if (!idle) {
                phase("读取快照")
                val watchdog = scope.launch {
                    delay(15000)
                    synchronized(this@NetworkSession) {
                        if (peer === fd) {
                            PluginLog.event(c,p.id,"读取快照超过 15 秒，断开无响应的辅助进程")
                            runCatching { Os.shutdown(fd.fileDescriptor,OsConstants.SHUT_RDWR) }
                        }
                    }
                }
                output.write(1)
                val vpn = input.readBoolean()
                val rows = mutableSetOf<NetSample>()
                while (true) {
                    val row = input.readUTF()
                    if (row.isEmpty()) break
                    phase("解析快照")
                    val sample = NetSample.parse(row)
                    phase("读取快照")
                    if (sample == null) continue
                    if (p.accepts(sample.protocol,sample.port)) rows.add(sample)
                }
                watchdog.cancel()
                phase("读取网络状态")
                val caps = net.getNetworkCapabilities(net.activeNetwork)
                val link = when {
                    caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
                    caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cell"
                    else -> "other"
                }
                val mode = "$vpn,$link"
                val stamp = System.currentTimeMillis()
                val full = mode != lastMode || now - lastWrite >= 300000
                if (full || last != rows) {
                    val delta = buildString {
                        if (path.length()==0L) appendLine("epoch_ms,tun0,network,event,uid,protocol,ip,port,state,retries,inode,tunnel_source")
                        fun record(event: String, r: NetSample) {
                            appendLine("$stamp,$mode,$event,${r.uid},${r.protocol},${r.ip},${r.port},${r.state},${r.retries},${r.socket},${r.tunnel}")
                        }
                        if (full) {
                            appendLine("$stamp,$mode,reset,,,,,,,,")
                            rows.forEach { record("snapshot",it) }
                        } else {
                            (last - rows).forEach { record("remove",it) }
                            (rows - last).forEach { record("add",it) }
                        }
                    }
                    phase("写入记录")
                    path.appendText(delta)
                    if (full) PluginLog.event(c,p.id,"采样 #${count+1} · ${rows.size} 条连接 · $link · tun0 ${if(vpn) "开" else "关"} · ${path.length()/1024} KiB")
                    if (full) lastWrite = now
                    last = rows
                    lastMode = mode
                }
                state.value = ProbeState(p.id,"采集中",++count,rows.size,rows.count { it.tunnel },vpn,interval)
            }
            delay(minOf(interval * 1000L,deadline-SystemClock.elapsedRealtime()))
        }
        return "同步或通知已关闭，采集结束"
    }
}

class NetworkReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "com.loez.cliprelay.NETWORK")
            intent.extras?.getBinder("handshake")?.let(NetworkSession::connect)
    }
}

class StopNetworkReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == NetworkSession.HIDE) NetworkSession.showNotice(context,false)
        else NetworkSession.stop()
    }
}
