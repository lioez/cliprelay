package com.loez.cliprelay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** In-memory ring of the last 200 log lines, shared by the service and the UI. */
object LogBus {
    private const val MAX_LINES = 200
    private val format = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val lines = ArrayDeque<String>()
    private val lock = Any()
    private val _flow = MutableStateFlow<List<String>>(emptyList())

    val flow: StateFlow<List<String>> = _flow

    fun log(message: String) {
        synchronized(lock) {
            lines.addLast(format.format(Date()) + "  " + message)
            while (lines.size > MAX_LINES) lines.removeFirst()
            _flow.value = lines.toList()
        }
    }

    fun clear() {
        synchronized(lock) {
            lines.clear()
            _flow.value = emptyList()
        }
    }

    fun snapshot(): String = synchronized(lock) { lines.joinToString("\n") }
}
