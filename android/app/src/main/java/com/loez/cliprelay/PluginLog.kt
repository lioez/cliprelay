package com.loez.cliprelay

import android.content.Context
import java.io.EOFException
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Local lifecycle events only. Never pass exception messages, stack traces or socket details. */
internal object PluginLog {
    private val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private fun prefs(c: Context) = c.getSharedPreferences("plugin_health",Context.MODE_PRIVATE)
    private const val ACTIVE = "_session"
    fun read(c: Context, id: String) = prefs(c).getString(id,"").orEmpty()
    fun append(before: String, entry: String) =
        (entry.take(240) + "\n" + before).lineSequence().filter { it.isNotBlank() }.take(200).joinToString("\n")

    @Synchronized fun event(c: Context, id: String, message: String) {
        if (id.isBlank()) return
        val line = "${LocalDateTime.now().format(stamp)}  $message"
        prefs(c).edit().putString(id,append(read(c,id),line)).apply()
    }

    fun begin(c: Context,p: Plugin) {
        prefs(c).edit().putString(ACTIVE,p.id).apply()
        event(c,p.id,"等待 USB 激活（120 秒） · 宿主 ${BuildConfig.VERSION_NAME} · 插件 v${p.version} · Android ${android.os.Build.VERSION.SDK_INT}")
    }
    fun end(c: Context,id: String,reason: String) {
        event(c,id,reason)
        prefs(c).edit().remove(ACTIVE).apply()
    }
    fun restore(c: Context) {
        val id = prefs(c).getString(ACTIVE,null) ?: return
        end(c,id,"上次会话未正常结束，可能因进程退出、更新或重启。请重新激活")
    }
    @Synchronized fun clear(c: Context,id: String) {
        prefs(c).edit().remove(id).apply()
    }
    fun explain(e: Exception,phase: String): String {
        val hint = when {
            e is SecurityException -> "请检查通知和系统权限"
            phase == "写入记录" -> "请检查剩余存储空间"
            e is EOFException || e is IOException -> "辅助进程通信中断，请重新激活"
            phase == "解析快照" -> "请检查系统与采集组件的兼容性"
            else -> "请重新激活，若复现请导出运行日志"
        }
        return "$phase 失败（${e.javaClass.simpleName}）· $hint"
    }
}
