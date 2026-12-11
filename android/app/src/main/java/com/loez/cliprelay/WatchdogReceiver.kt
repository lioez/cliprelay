package com.loez.cliprelay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 15-minute heartbeat: restarts the service if it is not running, then re-arms itself. */
class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != KeepAlive.ACTION_WATCHDOG) return
        if (!ConfigStore(context).lastEnabled) return
        AppContext.install(context)
        keepAliveLog("[保活] 看门狗触发，服务运行=" + RelayService.running.value)
        if (!RelayService.running.value) {
            val ok = RelayService.restoreIfEnabled(context)
            keepAliveLog("[保活] 看门狗重启服务：" + ok)
        }
        KeepAlive.scheduleWatchdog(context)
    }
}
