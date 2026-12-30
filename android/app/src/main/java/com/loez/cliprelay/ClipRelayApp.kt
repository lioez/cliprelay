package com.loez.cliprelay

import android.app.Application

/** Installs process-wide helpers and re-arms the foreground service after a process restart. */
class ClipRelayApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppContext.install(this)
        Trace.install(this)
        FaultJournal.install(this)
        NotificationHelper.createChannel(this)
        PluginLog.restore(this)
        ShizukuSync.installListeners(this)
        UsbSync.restore(this)
        AccessibilityHealer.checkAndHeal(this, "app_oncreate")
        val store = ConfigStore(this)
        if (store.lastEnabled && !RelayService.running.value) {
            val started = RelayService.restoreFromSystemBroadcast(this, "app_oncreate")
            LogBus.log(if (started) "前台自检：进程重建后恢复服务" else "前台自检：未恢复（缺少通知权限、未解锁或特殊用途 FGS 权限）")
        }
    }
}
