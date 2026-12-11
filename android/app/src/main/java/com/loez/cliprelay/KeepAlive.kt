package com.loez.cliprelay

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log

/** Logs both in-app and to logcat so adb can follow the recovery path. */
internal fun keepAliveLog(message: String) {
    Log.i("ClipRelay", message)
    LogBus.log(message)
}

/** Alarm plumbing used when the vendor kills the process after a recents swipe. */
object KeepAlive {
    const val ACTION_RESTART = "com.loez.cliprelay.action.RESTART"
    const val ACTION_WATCHDOG = "com.loez.cliprelay.action.WATCHDOG"

    private const val RC_RESTART = 2001
    private const val RC_WATCHDOG = 2002
    private const val WATCHDOG_INTERVAL_MS = 15 * 60 * 1000L

    private var overlay: KeepAliveOverlay? = null

    /** Picks TYPE_ACCESSIBILITY_OVERLAY when the a11y service is bound, else the app overlay. */
    @Synchronized
    fun ensureOverlay(context: Context) {
        val service = RelayA11yService.instance
        val wantA11y = service != null
        val current = overlay
        if (current != null && current.accessibilityType == wantA11y && current.isShowing()) return
        current?.hide()
        val next = KeepAliveOverlay(service ?: context.applicationContext, wantA11y)
        overlay = next
        next.show()
    }

    @Synchronized
    fun hideOverlay() {
        overlay?.hide()
        overlay = null
    }

    fun scheduleRestart(context: Context, delayMs: Long) {
        try {
            val alarm = context.getSystemService(AlarmManager::class.java)
            val pending = PendingIntent.getBroadcast(
                context,
                RC_RESTART,
                Intent(context, RestartReceiver::class.java).setAction(ACTION_RESTART),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            alarm.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + delayMs,
                pending
            )
            keepAliveLog("[保活] 已排 " + (delayMs / 1000) + " 秒后的恢复广播")
        } catch (t: Throwable) {
            keepAliveLog("[保活] 排恢复广播失败：" + t.javaClass.simpleName)
        }
    }

    fun scheduleWatchdog(context: Context) {
        try {
            val alarm = context.getSystemService(AlarmManager::class.java)
            val pending = PendingIntent.getBroadcast(
                context,
                RC_WATCHDOG,
                Intent(context, WatchdogReceiver::class.java).setAction(ACTION_WATCHDOG),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            alarm.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + WATCHDOG_INTERVAL_MS,
                pending
            )
            keepAliveLog("[保活] 看门狗已排 15 分钟后")
        } catch (t: Throwable) {
            keepAliveLog("[保活] 排看门狗失败：" + t.javaClass.simpleName)
        }
    }
}
