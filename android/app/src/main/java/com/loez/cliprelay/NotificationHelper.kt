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

object NotificationHelper {
    /** Fixed channel id, matching the GKD-style setup the keep-alive notes describe. */
    const val CHANNEL_ID = "0"
    const val NOTIFICATION_ID = 100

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

    fun update(context: Context, text: String, paused: Boolean) {
        try {
            NotificationManagerCompat.from(context)
                .notify(NOTIFICATION_ID, build(context, text, paused))
        } catch (t: Throwable) {
            // POST_NOTIFICATIONS revoked while running; the FGS itself stays alive.
        }
    }
}
