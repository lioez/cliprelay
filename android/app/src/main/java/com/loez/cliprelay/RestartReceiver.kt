package com.loez.cliprelay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock

/** Fires ~2 s after the task is swiped, and retries every 30 s if the vendor blocks FGS start. */
class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != KeepAlive.ACTION_RESTART) return
        if (!ConfigStore(context).lastEnabled) return
        AppContext.install(context)
        keepAliveLog("[保活] RestartReceiver 收到广播")
        if (RelayService.running.value) {
            keepAliveLog("[保活] 恢复广播：服务已在运行，忽略")
            return
        }
        keepAliveLog("[保活] 恢复广播触发（" + SystemClock.elapsedRealtime() + "），尝试启动前台服务")
        val ok = RelayService.restoreIfEnabled(context)
        if (ok) {
            keepAliveLog("[保活] 恢复广播：前台服务启动成功")
        } else {
            keepAliveLog("[保活] 恢复广播：启动失败，30 秒后再试")
            KeepAlive.scheduleRestart(context, 30_000)
        }
        KeepAlive.scheduleWatchdog(context)
    }
}
