package com.loez.cliprelay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock

/** Restores the relay on boot only if it was enabled when the phone shut down. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        AppContext.install(context)
        val store = ConfigStore(context)
        if (!store.lastEnabled) {
            LogBus.log("开机：上次未开启，不恢复")
            return
        }
        if (!store.bootEnabled()) {
            LogBus.log("开机：已关闭开机自启，不恢复")
            return
        }
        KeepAlive.scheduleWatchdog(context)
        AccessibilityHealer.checkAndHeal(context, "boot")
        val now = SystemClock.elapsedRealtime()
        if (now - lastStartAt < 1000) {
            LogBus.log("开机：1 秒内重复广播，忽略")
            return
        }
        lastStartAt = now
        try {
            val started = RelayService.start(context)
            LogBus.log("开机：启动结果=" + started)
            if (!started) KeepAlive.scheduleRestart(context, 30_000)
        } catch (t: Throwable) {
            LogBus.log("开机启动失败：" + t.javaClass.simpleName)
            KeepAlive.scheduleRestart(context, 30_000)
        }
    }

    companion object {
        @Volatile
        private var lastStartAt = 0L
    }
}
