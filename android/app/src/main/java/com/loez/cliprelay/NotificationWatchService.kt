package com.loez.cliprelay

import android.service.notification.NotificationListenerService

/**
 * Holding this listener makes system_server bind our process, so a vendor task
 * swipe that kills the process is followed by a system re-bind. onListenerConnected
 * then idempotently re-arms the relay foreground service.
 */
class NotificationWatchService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        AppContext.install(this)
        keepAliveLog("[保活] 通知监听已连接（系统已绑定进程），确保服务运行")
        val started = RelayService.restoreIfEnabled(this)
        keepAliveLog("[保活] 通知监听 restoreIfEnabled -> " + started)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        LogBus.log("[保活] 通知监听断开，尝试确保服务运行")
        RelayService.restoreIfEnabled(this)
    }
}
