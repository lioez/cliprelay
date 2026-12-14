package com.loez.cliprelay

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import java.util.concurrent.TimeUnit

data class PermissionStatus(
    val readLogs: Boolean,
    val overlay: Boolean,
    val notifications: Boolean,
    val batteryIgnored: Boolean,
    val notificationListener: Boolean,
    val accessibility: Boolean,
    val writeSecureSettings: Boolean,
    val readClipboardAppOp: Boolean
)

object Permissions {
    const val READ_LOGS = "android.permission.READ_LOGS"

    val ADB_COMMANDS = listOf(
        "adb shell pm grant com.loez.cliprelay android.permission.READ_LOGS",
        "adb shell appops set com.loez.cliprelay SYSTEM_ALERT_WINDOW allow",
        "adb shell am force-stop com.loez.cliprelay"
    )

    @Volatile
    private var probeAt = 0L

    @Volatile
    private var probeValue = false

    fun status(context: Context): PermissionStatus {
        return PermissionStatus(
            readLogs = hasReadLogs(context),
            overlay = hasOverlay(context),
            notifications = hasNotifications(context),
            batteryIgnored = isIgnoringBattery(context),
            notificationListener = hasNotificationListener(context),
            accessibility = hasAccessibilityService(context),
            writeSecureSettings = hasWriteSecureSettings(context),
            readClipboardAppOp = readClipboardAppOpAllowed(context)
        )
    }

    fun hasReadLogs(context: Context): Boolean {
        if (context.checkSelfPermission(READ_LOGS) == PackageManager.PERMISSION_GRANTED) return true
        val now = System.currentTimeMillis()
        if (now - probeAt < 3000) return probeValue
        val probed = probeLogcat()
        probeAt = now
        probeValue = probed
        return probed
    }

    private fun probeLogcat(): Boolean {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "1", "-v", "brief"))
            val finished = process.waitFor(1200, TimeUnit.MILLISECONDS)
            val ok = finished && process.exitValue() == 0
            process.destroy()
            ok
        } catch (t: Throwable) {
            false
        }
    }

    fun hasOverlay(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun hasNotifications(context: Context): Boolean {
        if (!androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun readClipboardAppOpAllowed(context: Context): Boolean {
        return try {
            val ops = context.getSystemService(AppOpsManager::class.java)
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ops.unsafeCheckOpNoThrow(
                    "android:read_clipboard",
                    Process.myUid(),
                    context.packageName
                )
            } else {
                @Suppress("DEPRECATION")
                ops.checkOpNoThrow(
                    "android:read_clipboard",
                    Process.myUid(),
                    context.packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (t: Throwable) {
            false
        }
    }

    fun hasWriteSecureSettings(context: Context): Boolean {
        return try {
            context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
                PackageManager.PERMISSION_GRANTED
        } catch (t: Throwable) {
            false
        }
    }

    fun hasAccessibilityService(context: Context): Boolean {
        if (RelayA11yService.connected) return true
        return try {
            val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
            val enabled = manager.getEnabledAccessibilityServiceList(
                AccessibilityServiceInfo.FEEDBACK_ALL_MASK
            )
            enabled.any { info ->
                val serviceInfo = info.resolveInfo?.serviceInfo
                serviceInfo != null &&
                    serviceInfo.packageName == context.packageName &&
                    serviceInfo.name.endsWith("RelayA11yService")
            }
        } catch (t: Throwable) {
            false
        }
    }

    fun hasNotificationListener(context: Context): Boolean {
        return try {
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            flat.split(':').any { entry ->
                ComponentName.unflattenFromString(entry)?.packageName == context.packageName
            }
        } catch (t: Throwable) {
            false
        }
    }

    fun isIgnoringBattery(context: Context): Boolean {
        return try {
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            power.isIgnoringBatteryOptimizations(context.packageName)
        } catch (t: Throwable) {
            false
        }
    }
}
