package app.televault.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-app diagnostics log the user can screenshot and send for support.
 * Every line passes through [Redactor]; callers must still never pass secrets
 * (api_hash, OTP, password) into [log] in the first place.
 */
object Diagnostics {
    private const val MAX_LINES = 300
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    @Synchronized
    fun log(tag: String, message: String) {
        val line = "${timeFormat.format(Date())} [$tag] ${Redactor.redact(message)}"
        val next = _lines.value + line
        _lines.value = if (next.size > MAX_LINES) next.takeLast(MAX_LINES) else next
    }

    @Synchronized
    fun clear() {
        _lines.value = emptyList()
    }

    fun asText(): String = _lines.value.joinToString("\n")
}
