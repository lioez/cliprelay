package com.loez.cliprelay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Debug-only: schedules a recovery alarm with a chosen delay so device tests are deterministic. */
class DebugKeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_SCHEDULE) return
        AppContext.install(context)
        val delay = intent.getLongExtra("delay_ms", 10_000L)
        keepAliveLog("[调试] 排定 " + delay + " ms 后的恢复闹钟")
        KeepAlive.scheduleRestart(context, delay)
    }

    companion object {
        const val ACTION_SCHEDULE = "com.loez.cliprelay.debug.SCHEDULE_RESTART"
    }
}
