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
        UsbSync.restore(this)
        AccessibilityHealer.checkAndHeal(this, "app_oncreate")
        val store = ConfigStore(this)
        if (store.lastEnabled && !RelayService.running.value) {
            val started = RelayService.start(this)
            LogBus.log(if (started) "前台自检：进程重建后恢复服务" else "前台自检：未恢复（缺少通知权限或特殊用途 FGS 权限）")
        }
    }
}
