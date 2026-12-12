package com.loez.cliprelay

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.File
import java.util.concurrent.Executors

/** Only fixed event codes and numeric measurements. Never capture payloads or exception messages. */
internal object Trace {
    private const val DAY = 86400000L
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var dir: File
    fun install(context: Context) {
        dir = File(context.noBackupFilesDir, "trace")
        record("start", Build.VERSION.SDK_INT.toLong(), BuildConfig.VERSION_CODE.toLong())
        if (Build.VERSION.SDK_INT >= 30) io.execute {
            runCatching {
                context.getSystemService(ActivityManager::class.java)
                    .getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()?.let {
                        record("previous_exit", it.reason.toLong(), it.timestamp)
                    }
            }
        }
    }
    fun record(code: String, value: Long = 0, extra: Long = 0) {
        if (!::dir.isInitialized) return
        val now = System.currentTimeMillis()
        io.execute {
            runCatching {
                dir.mkdirs()
                val file = File(dir, (now / DAY).toString())
                if (file.length() < 96000) file.appendText("$now $code $value $extra\n")
                if (code == "start") files()
            }
        }
    }
    private fun files(): List<File> {
        val today = System.currentTimeMillis()/DAY
        return dir.listFiles().orEmpty().filter {
            val keep = (it.name.toLongOrNull() ?: 0) in (today-6)..today
            if (!keep) it.delete()
            keep
        }.sortedBy { it.name }
    }
    fun report(): String = files().joinToString("") { it.readText() }.takeLast(72000)
}
