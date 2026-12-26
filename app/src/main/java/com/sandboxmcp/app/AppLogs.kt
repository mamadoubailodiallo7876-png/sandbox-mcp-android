package com.sandboxmcp.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLogs {
    private const val MAX_LINES = 80
    private val formatter = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val buffer = ArrayDeque<String>()

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    @Synchronized
    fun log(message: String) {
        val entry = "[${formatter.format(Date())}] $message"
        buffer.addFirst(entry)
        while (buffer.size > MAX_LINES) {
            buffer.removeLast()
        }
        _lines.value = buffer.toList()
    }

    @Synchronized
    fun clear() {
        buffer.clear()
        _lines.value = emptyList()
    }
}
