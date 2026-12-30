package com.loez.cliprelay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restores the relay after a same-signature APK update without requiring a manual launch. */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        AppContext.install(context)
        val store = ConfigStore(context)
        if (!store.lastEnabled) {
            LogBus.log("应用更新：上次未开启同步，不自动恢复")
            return
        }
        KeepAlive.scheduleWatchdog(context)
        AccessibilityHealer.checkAndHeal(context, "package_replaced")
        val started = RelayService.restoreFromSystemBroadcast(context, "package_replaced")
        LogBus.log("应用更新：恢复结果=" + started)
        if (!started) KeepAlive.scheduleRestart(context, 15_000)
    }
}
