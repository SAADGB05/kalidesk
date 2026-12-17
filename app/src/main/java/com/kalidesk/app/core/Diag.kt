package com.kalidesk.app.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** In-app diagnostics log (thread-safe ring buffer exposed as a StateFlow). */
object Diag {
    data class Line(val time: String, val tag: String, val msg: String)

    private const val MAX_LINES = 1000
    private val lock = Any()
    private val buf = ArrayDeque<Line>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val _lines = MutableStateFlow<List<Line>>(emptyList())
    val lines: StateFlow<List<Line>> = _lines

    fun log(tag: String, msg: String) {
        synchronized(lock) {
            if (msg.isEmpty()) return
            val t = fmt.format(Date())
            for (part in msg.split('\n')) {
                if (part.isEmpty()) continue
                buf.addLast(Line(t, tag, part))
                while (buf.size > MAX_LINES) buf.removeFirst()
            }
            _lines.value = buf.toList()
        }
    }

    fun clear() {
        synchronized(lock) {
            buf.clear()
            _lines.value = emptyList()
        }
    }

    fun dump(): String = synchronized(lock) {
        buf.joinToString("\n") { "${it.time} [${it.tag}] ${it.msg}" }
    }
}
