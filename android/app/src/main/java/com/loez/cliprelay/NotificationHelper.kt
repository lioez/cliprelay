package com.loez.cliprelay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import android.os.Build

enum class ActiveNotificationAction {
    NONE,
    UPDATE,
    REMOVE
}

object NotificationHelper {
    /** Fixed channel id, matching the GKD-style setup the keep-alive notes describe. */
    const val CHANNEL_ID = "0"
    const val NOTIFICATION_ID = 100

    private const val GUARD_HINT = 101
    private var warned = false

    @Synchronized
    fun clearGuardHint(context: Context) {
        warned = false
        NotificationManagerCompat.from(context).cancel(GUARD_HINT)
    }

    @Synchronized
    fun remindGuard(context: Context) {
        val store = ConfigStore(context)
        if (warned || RelayA11yService.connected || !store.wasBound || !store.lastEnabled ||
            !store.notifyEnabled() || !Permissions.hasNotifications(context) ||
            AccessibilityHealer.hasPermission(context)) return
        val open = PendingIntent.getActivity(context, 1,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {
            createChannel(context)
            NotificationManagerCompat.from(context).notify(GUARD_HINT,
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle("剪贴桥无障碍服务已断开")
                    .setContentText("自动发送可能受影响，可在「后台权限」重新开启或设置守护。")
                    .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true).build())
            warned = true
        } catch (_: SecurityException) {
            // Permission may have changed while posting.
        }
    }

    fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            channel.description = context.getString(R.string.channel_desc)
            channel.setShowBadge(false)
            manager.createNotificationChannel(channel)
        }
    }

    fun build(context: Context, text: String, paused: Boolean): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openIntent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(context, 0, openIntent, flags)
        val stopIntent = Intent(context, RelayService::class.java)
            .setAction(RelayService.ACTION_STOP)
        val stop = PendingIntent.getService(context, 2, stopIntent, flags)

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "停止", stop)
            .build()
    }

    fun decideActiveNotification(
        foregroundMode: Boolean,
        notifyEnabled: Boolean,
        hasExplicitNotifyPref: Boolean,
        status: ConnStatus
    ): ActiveNotificationAction {
        if (!foregroundMode) return ActiveNotificationAction.NONE
        if (notifyEnabled) return ActiveNotificationAction.UPDATE
        if (hasExplicitNotifyPref || status == ConnStatus.CONNECTED) {
            return ActiveNotificationAction.REMOVE
        }
        return ActiveNotificationAction.UPDATE
    }

    fun update(context: Context, text: String, paused: Boolean) {
        try {
            NotificationManagerCompat.from(context)
                .notify(NOTIFICATION_ID, build(context, text, paused))
        } catch (t: Throwable) {
            // POST_NOTIFICATIONS revoked while running; the FGS itself stays alive.
        }
    }
}
