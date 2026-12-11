package com.loez.cliprelay

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class LogAccessStatus { UNKNOWN, NOT_GRANTED, PENDING_CONSENT, GRANTED }

data class LogAccessState(
    val status: LogAccessStatus = LogAccessStatus.UNKNOWN,
    val checking: Boolean = false,
    val waitedSeconds: Int = 0,
    val message: String = "尚未检测"
)

/**
 * Guides the user through Android 16/17's one-time "access all device logs"
 * consent. Spawning the same logcat subscription the watcher uses makes the
 * system show its dialog; we then poll a harmless `logcat -d` probe for 60 s.
 */
object LogAccessWizard {
    private const val TAG = "ClipRelay"
    private const val TIMEOUT_SECONDS = 60
    private const val READ_LOGS = "android.permission.READ_LOGS"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(LogAccessState())
    val state: StateFlow<LogAccessState> = _state

    private var job: Job? = null
    private var lastLoggedStatus: LogAccessStatus? = null
    private val subscriptionLines = AtomicInteger(0)

    /** probe=false only checks the manifest grant, so opening the app cannot pop the dialog. */
    fun refresh(context: Context, probe: Boolean = false) {
        val app = context.applicationContext
        scope.launch {
            if (!checkSelfPermission(app)) {
                setStatus(LogAccessStatus.NOT_GRANTED, "未授权：先执行下方 adb pm grant，再点触发")
                return@launch
            }
            if (!probe) {
                setStatus(LogAccessStatus.UNKNOWN, "已 pm grant；点「触发系统授权」确认系统允许")
                return@launch
            }
            _state.update { it.copy(checking = true, message = "正在试探 logcat…") }
            val ok = probeLogcat()
            setStatus(
                if (ok) LogAccessStatus.GRANTED else LogAccessStatus.PENDING_CONSENT,
                if (ok) "已授权（可以读取日志）" else "未确定：系统尚未允许读日志"
            )
        }
    }

    fun start(context: Context) {
        val app = context.applicationContext
        if (job?.isActive == true) {
            diag("[授权向导] 已有检测在运行，忽略重复点击")
            return
        }
        if (!checkSelfPermission(app)) {
            setStatus(LogAccessStatus.NOT_GRANTED, "未授权：先执行下方 adb pm grant，再点触发")
            diag("[授权向导] adb pm grant 未执行，无法触发系统弹窗")
            return
        }

        val triggerAt = System.currentTimeMillis()
        subscriptionLines.set(0)
        _state.value = LogAccessState(
            status = LogAccessStatus.PENDING_CONSENT,
            checking = true,
            waitedSeconds = 0,
            message = "已启动 logcat 订阅，等待系统弹窗"
        )
        diag("[授权向导] 触发系统日志授权，时刻 " + stamp(triggerAt) + "，已启动 logcat 订阅")

        job = scope.launch {
            val process = spawnSubscription()
            val drain = process?.let { startDrain(it) }
            var granted = false
            var waited = 0
            for (second in 1..TIMEOUT_SECONDS) {
                delay(1000)
                waited = second
                _state.update { it.copy(waitedSeconds = waited) }
                if (second == 1 || second % 2 == 0) {
                    granted = probeLogcat()
                    if (granted) break
                }
            }
            try {
                process?.destroy()
            } catch (t: Throwable) {
                // already gone
            }
            drain?.cancel()
            if (granted) {
                diag(
                    "[授权向导] READ_LOGS 已可读（触发后 " + waited + " 秒），状态=已授权；" +
                        "这是一次性授权，进程重启或应用更新后可能再次询问"
                )
                _state.value = LogAccessState(
                    status = LogAccessStatus.GRANTED,
                    checking = false,
                    waitedSeconds = waited,
                    message = "已授权（可以读取日志）"
                )
                findDialogEvidence()
                RelayService.onLogAccessGranted(app)
            } else {
                diag("[授权向导] 60 秒内仍未读到日志，状态=未确定；请在系统弹窗点 Allow one-time access")
                _state.value = LogAccessState(
                    status = LogAccessStatus.PENDING_CONSENT,
                    checking = false,
                    waitedSeconds = TIMEOUT_SECONDS,
                    message = "未确定：没点 Allow，或系统没有弹窗"
                )
            }
            job = null
        }
    }

    private fun checkSelfPermission(context: Context): Boolean {
        return context.checkSelfPermission(READ_LOGS) == PackageManager.PERMISSION_GRANTED
    }

    private fun probeLogcat(): Boolean {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "1", "-v", "brief"))
            val finished = process.waitFor(1500, TimeUnit.MILLISECONDS)
            val ok = finished && process.exitValue() == 0
            process.destroy()
            ok
        } catch (t: Throwable) {
            false
        }
    }

    private fun spawnSubscription(): Process? {
        return try {
            Runtime.getRuntime().exec(
                arrayOf(
                    "logcat", "-v", "brief",
                    "-s", "ClipboardService:V", "ClipboardManager:V", "ClipboardService_P:V"
                )
            )
        } catch (t: Throwable) {
            diag("[授权向导] logcat 订阅启动失败：" + t.javaClass.simpleName)
            null
        }
    }

    private fun startDrain(process: Process): Job {
        scope.launch {
            try {
                process.inputStream.bufferedReader().forEachLine { line ->
                    if (line.isNotBlank()) noteSubscriptionLine(line)
                }
            } catch (t: Throwable) {
                // process closed
            }
        }
        return scope.launch {
            try {
                process.errorStream.bufferedReader().forEachLine { line ->
                    if (line.isNotBlank()) noteSubscriptionLine("[stderr] " + line)
                }
            } catch (t: Throwable) {
                // process closed
            }
        }
    }

    private fun noteSubscriptionLine(line: String) {
        val count = subscriptionLines.incrementAndGet()
        if (count <= 6) {
            diag("[授权向导][logcat] " + line.take(160))
        } else if (count == 7) {
            diag("[授权向导][logcat] 后续输出省略（订阅已工作）")
        }
    }

    /** After consent, look for the system dialog's own log lines (best effort). */
    private fun findDialogEvidence() {
        try {
            val process = Runtime.getRuntime().exec(
                arrayOf("logcat", "-d", "-b", "all", "-v", "time", "-t", "4000")
            )
            val output = process.inputStream.bufferedReader().readText()
            process.waitFor(2, TimeUnit.SECONDS)
            process.destroy()
            val matches = output.lineSequence().filter { line ->
                val lower = line.lowercase(Locale.US)
                lower.contains("log_access") || lower.contains("logaccess") ||
                    lower.contains("access all device logs") || lower.contains("log access")
            }.take(3).toList()
            if (matches.isEmpty()) {
                diag("[授权向导] logcat 历史里没有找到系统弹窗记录（可能未打点）")
            } else {
                matches.forEach { diag("[授权向导] 系统弹窗记录：" + it.take(200)) }
            }
        } catch (t: Throwable) {
            diag("[授权向导] 查找弹窗记录失败：" + t.javaClass.simpleName)
        }
    }

    private fun setStatus(status: LogAccessStatus, message: String) {
        if (lastLoggedStatus != status) {
            lastLoggedStatus = status
            diag("[授权向导] READ_LOGS 状态变为 " + status + "（" + message + "）")
        }
        _state.update { it.copy(status = status, message = message, checking = false) }
    }

    private fun stamp(at: Long): String {
        return SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(at))
    }

    private fun diag(message: String) {
        Log.i(TAG, message)
        LogBus.log(message)
    }
}
