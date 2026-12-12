package com.loez.cliprelay

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Self-healing for the accessibility service, with the safeguards needed on
 * OEMs that periodically detach sideloaded services:
 *
 *  - wait 2 s after onUnbind and only write if the system did not rebind itself;
 *  - exponential backoff 5 s / 15 s / 60 s between automatic writes;
 *  - a 300 ms quiet window around our own writes, so the unbind they cause is
 *    not mistaken for another failure;
 *  - at most 3 automatic writes per 10 minutes, then a 10 minute pause;
 *  - manual "repair now" always bypasses all of the above.
 */
object AccessibilityHealer {
    private const val TAG = "ClipRelay"
    const val COMPONENT = "com.loez.cliprelay/com.loez.cliprelay.RelayA11yService"
    private const val SHORT_COMPONENT = "com.loez.cliprelay/.RelayA11yService"
    private const val SELF_QUIET_MS = 300L
    private const val UNBIND_RECHECK_MS = 2000L
    private const val WINDOW_MS = 10 * 60 * 1000L
    private const val MAX_AUTO_HEALS = 3
    private const val SUSPEND_MS = 10 * 60 * 1000L
    private val BACKOFF_MS = longArrayOf(5000L, 15000L, 60000L)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val healTimes = ArrayDeque<Long>()

    @Volatile
    private var quietUntil = 0L

    @Volatile
    private var quietLogged = false

    @Volatile
    private var nextHealAt = 0L

    @Volatile
    private var backoffIndex = 0

    @Volatile
    private var suspendedUntil = 0L

    @Volatile
    private var lastUnbindAt = 0L

    @Volatile
    private var lastUnbindScheduleAt = 0L

    @Volatile
    private var serviceConnected = false

    @Volatile
    private var lastPermissionLogAt = 0L

    @Volatile
    var lastResult: String = "未运行"
        private set

    @Volatile
    private var lastDetail: String = ""
        private set

    fun hasPermission(context: Context): Boolean {
        return try {
            context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
                PackageManager.PERMISSION_GRANTED
        } catch (t: Throwable) {
            false
        }
    }

    fun isEnabledInSettings(context: Context): Boolean {
        return try {
            val enabled = Settings.Secure.getInt(
                context.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0
            ) == 1
            if (!enabled) return false
            val flat = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            flat.split(':').any { isOurEntry(it) }
        } catch (t: Throwable) {
            false
        }
    }

    fun statusLabel(context: Context): String {
        val remaining = suspendedUntil - SystemClock.elapsedRealtime()
        return when {
            !hasPermission(context) -> "需要授权"
            remaining > 0 -> "自动修复暂停（" + minutes(remaining) + " 分钟）"
            isEnabledInSettings(context) -> "可用"
            else -> "可用（当前未启用）"
        }
    }

    fun statusDetail(context: Context): String {
        val remaining = suspendedUntil - SystemClock.elapsedRealtime()
        if (remaining > 0) {
            return "系统在持续移除无障碍，已暂停自动修复。请确认 设置→应用→剪贴桥→允许受限制的设置，并关闭系统省电/安全类优化。"
        }
        return lastDetail
    }

    fun onServiceConnected() {
        serviceConnected = true
        quietLogged = false
    }

    /** Called from onUnbind/onDestroy. Never writes immediately. */
    fun onServiceUnbound(context: Context, source: String) {
        serviceConnected = false
        val now = SystemClock.elapsedRealtime()
        lastUnbindAt = now
        if (now < quietUntil) {
            if (!quietLogged) {
                quietLogged = true
                log("自身写入引发的解绑，忽略（来源=" + source + "）")
            }
            return
        }
        if (now - lastUnbindScheduleAt < 1000L) return
        lastUnbindScheduleAt = now
        val app = context.applicationContext
        scope.launch {
            delay(UNBIND_RECHECK_MS)
            val stillEnabled = isEnabledInSettings(app)
            if (stillEnabled && serviceConnected) {
                lastResult = "已自行恢复"
                lastDetail = ""
                log("2s 内已自行恢复，不介入（来源=" + source + "）")
                return@launch
            }
            if (!serviceConnected) NotificationHelper.remindGuard(app)
            if (!stillEnabled) {
                log("2s 复查：仍不在无障碍列表，准备修复（来源=" + source + "）")
                checkAndHeal(app, source + "_2s", force = false)
            } else {
                lastResult = "等待系统重绑"
                lastDetail = "无障碍条目仍在，但服务尚未连接；先等待系统重绑。"
                log("2s 复查：条目仍在但服务未连接，等待系统重绑")
            }
        }
    }

    /** force=true is used by the Settings button; it bypasses all limits. */
    fun checkAndHeal(context: Context, source: String, force: Boolean = false) {
        val app = context.applicationContext
        val store = ConfigStore(app)
        if (source == "service_30s" && !serviceConnected) NotificationHelper.remindGuard(app)
        if (!force && !(store.lastEnabled && store.wasBound && store.guardEnabled)) return
        scope.launch {
            val now = SystemClock.elapsedRealtime()
            if (!force) {
                if (now < quietUntil) {
                    if (!quietLogged) {
                        quietLogged = true
                        log("自身写入静默期内，忽略触发（来源=" + source + "）")
                    }
                    return@launch
                }
                if (now < suspendedUntil) {
                    log("自动修复暂停中，忽略触发（来源=" + source + "）")
                    return@launch
                }
                if (now < nextHealAt) {
                    log(
                        "退避中，剩余 " + ((nextHealAt - now + 999) / 1000) +
                            "s，忽略触发（来源=" + source + "）"
                    )
                    return@launch
                }
            }
            mutex.withLock {
                val current = SystemClock.elapsedRealtime()
                if (!force) {
                    if (current < quietUntil || current < suspendedUntil || current < nextHealAt) {
                        return@withLock
                    }
                    if (isEnabledInSettings(app) && serviceConnected) {
                        lastResult = "已启用"
                        if (source == "manual" || source == "app_oncreate") {
                            log("检查（" + source + "）：无障碍已启用，无需修复")
                        }
                        return@withLock
                    }
                    pruneHealTimes(current)
                    if (healTimes.size >= MAX_AUTO_HEALS) {
                        suspendedUntil = current + SUSPEND_MS
                        lastResult = "自动修复暂停"
                        lastDetail = "系统在持续移除无障碍，已暂停自动修复 10 分钟。请确认受限制设置，并关闭省电/安全优化。"
                        log("10 分钟内已修复 " + healTimes.size + " 次，进入 10 分钟暂停")
                        return@withLock
                    }
                }
                doHeal(app, source, force)
            }
        }
    }

    private suspend fun doHeal(context: Context, source: String, force: Boolean) {
        if (!hasPermission(context)) {
            lastResult = "缺少 WRITE_SECURE_SETTINGS"
            val now = System.currentTimeMillis()
            if (now - lastPermissionLogAt > 300_000) {
                lastPermissionLogAt = now
                log("缺少 WRITE_SECURE_SETTINGS，无法自我修复（来源=" + source + "）")
                log("请执行：adb shell pm grant com.loez.cliprelay android.permission.WRITE_SECURE_SETTINGS")
            }
            return
        }
        if (isEnabledInSettings(context) && serviceConnected) {
            lastResult = "已启用"
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (!force) {
            pruneHealTimes(now)
            if (healTimes.size >= MAX_AUTO_HEALS) {
                suspendedUntil = now + SUSPEND_MS
                lastResult = "自动修复暂停"
                lastDetail = "系统在持续移除无障碍，已暂停自动修复 10 分钟。"
                log("达到 10 分钟内 " + MAX_AUTO_HEALS + " 次上限，进入 10 分钟暂停")
                return
            }
            healTimes.addLast(now)
        }
        quietUntil = SystemClock.elapsedRealtime() + SELF_QUIET_MS
        quietLogged = false
        log("进入自身写入静默 300ms（来源=" + source + "）")

        val resolver = context.contentResolver
        val current = Settings.Secure.getString(
            resolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: ""
        log("检查（" + source + "）：未启用，开始两步写入" + if (force) "（手动）" else "")
        try {
            val without = current.split(':')
                .map { it.trim() }
                .filter { it.isNotEmpty() && !isOurEntry(it) }
                .joinToString(":")
            if (current != without) {
                Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, without)
                delay(1000)
            }
            val latest = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            val withOurs = (latest.split(':').filter { it.isNotBlank() && !isOurEntry(it) } + COMPONENT).joinToString(":")
            Settings.Secure.putString(
                resolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                withOurs
            )
            Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            log("步骤 2/2：已写回条目并设置 accessibility_enabled=1")
            quietUntil = SystemClock.elapsedRealtime() + SELF_QUIET_MS

            delay(2000)
            if (serviceConnected && isEnabledInSettings(context)) {
                lastResult = "已恢复"
                lastDetail = ""
                log("已恢复（来源=" + source + "）")
                backoffIndex = (backoffIndex + 1).coerceAtMost(BACKOFF_MS.size - 1)
                nextHealAt = SystemClock.elapsedRealtime() + BACKOFF_MS[backoffIndex]
                log("下次自动修复最早在 " + (BACKOFF_MS[backoffIndex] / 1000) + "s 后")
                scheduleBackoffReset()
            } else {
                lastResult = "写入后校验失败"
                lastDetail = "写入后系统立即回滚，可能被安全/省电策略拦截。"
                log("写入后校验失败（来源=" + source + "）：系统可能立即回滚")
                backoffIndex = (backoffIndex + 1).coerceAtMost(BACKOFF_MS.size - 1)
                nextHealAt = SystemClock.elapsedRealtime() + BACKOFF_MS[backoffIndex]
            }
        } catch (t: Throwable) {
            lastResult = "写入异常 " + t.javaClass.simpleName
            lastDetail = "写入异常：" + (t.message ?: t.javaClass.simpleName)
            log(
                "写入失败（来源=" + source + "）：" +
                    t.javaClass.name + " " + (t.message ?: "")
            )
            backoffIndex = (backoffIndex + 1).coerceAtMost(BACKOFF_MS.size - 1)
            nextHealAt = SystemClock.elapsedRealtime() + BACKOFF_MS[backoffIndex]
        } finally {
            quietUntil = SystemClock.elapsedRealtime() + SELF_QUIET_MS
        }
    }

    private fun scheduleBackoffReset() {
        scope.launch {
            delay(60_000)
            if (SystemClock.elapsedRealtime() - lastUnbindAt > 55_000) {
                backoffIndex = 0
                nextHealAt = 0
                log("60s 内无新的解绑，退避重置")
            }
        }
    }

    private fun pruneHealTimes(now: Long) {
        while (healTimes.isNotEmpty() && now - healTimes.first > WINDOW_MS) {
            healTimes.removeFirst()
        }
        if (suspendedUntil > 0 && now > suspendedUntil) {
            suspendedUntil = 0
        }
    }

    private fun minutes(ms: Long): Long = ((ms + 59_999) / 60_000).coerceAtLeast(1)

    private fun isOurEntry(entry: String): Boolean {
        val value = entry.trim()
        return value.equals(COMPONENT, ignoreCase = true) ||
            value.equals(SHORT_COMPONENT, ignoreCase = true)
    }

    private fun log(message: String) {
        Log.i(TAG, "[无障碍守护] " + message)
        LogBus.log("[无障碍守护] " + message)
    }
}
