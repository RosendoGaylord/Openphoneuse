package com.phoneuse.bridge

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class BridgeLogEntry(
    val timestampMs: Long,
    val level: String,
    val tag: String,
    val message: String,
    val testId: String? = null,
    val taskId: String? = null,
    val backend: ExecutionBackend? = null,
) {
    fun formatLine(): String {
        val ts = synchronized(FORMATTER) { FORMATTER.format(Date(timestampMs)) }
        val extras = buildList {
            if (testId != null) add("test=$testId")
            if (taskId != null) add("task=$taskId")
            if (backend != null) add("backend=${backend.name}")
        }.joinToString(" ")
        val meta = if (extras.isEmpty()) "" else " [$extras]"
        return "$ts [$level] $tag$meta: $message"
    }

    private companion object {
        val FORMATTER = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
    }
}

/**
 * Thread-safe diagnostic ring buffer for bridge, Shizuku, and ChatGPT tester events.
 * Redacts token-like substrings before storing so exported logs stay safe for sharing.
 */
object BridgeEventLog {
    private const val MAX_ENTRIES = 300
    private val lock = Any()
    private val entries = ArrayDeque<BridgeLogEntry>(MAX_ENTRIES)
    private val _flow = MutableStateFlow<List<BridgeLogEntry>>(emptyList())
    val flow: StateFlow<List<BridgeLogEntry>> = _flow.asStateFlow()

    private val secretPatterns = listOf(
        Regex("""sk-[a-zA-Z0-9_\-]{12,}"""),
        Regex("""Bearer\s+[a-zA-Z0-9._\-]{12,}""", RegexOption.IGNORE_CASE),
        Regex("""(token|password|secret|apikey|api_key|authorization)\s*[:=]\s*["']?[^\s"',}]{6,}""", RegexOption.IGNORE_CASE),
    )

    fun redact(raw: String): String {
        var out = raw
        for (p in secretPatterns) {
            out = p.replace(out) { m ->
                val idx = m.value.indexOfFirst { it == ':' || it == '=' }
                if (idx > 0) m.value.substring(0, idx + 1) + "[REDACTED]" else "[REDACTED]"
            }
        }
        return out
    }

    fun record(
        level: String,
        tag: String,
        message: String,
        testId: String? = null,
        taskId: String? = null,
        backend: ExecutionBackend? = null,
    ) {
        val entry = BridgeLogEntry(
            timestampMs = System.currentTimeMillis(),
            level = level,
            tag = tag,
            message = redact(message).take(1200),
            testId = testId,
            taskId = taskId,
            backend = backend,
        )
        synchronized(lock) {
            if (entries.size >= MAX_ENTRIES) entries.removeFirst()
            entries.addLast(entry)
            _flow.value = entries.toList()
        }
    }

    fun info(tag: String, message: String, testId: String? = null, taskId: String? = null, backend: ExecutionBackend? = null) =
        record("INFO", tag, message, testId, taskId, backend)

    fun warn(tag: String, message: String, testId: String? = null, taskId: String? = null, backend: ExecutionBackend? = null) =
        record("WARN", tag, message, testId, taskId, backend)

    fun error(tag: String, message: String, testId: String? = null, taskId: String? = null, backend: ExecutionBackend? = null) =
        record("ERROR", tag, message, testId, taskId, backend)

    fun snapshot(): List<BridgeLogEntry> = synchronized(lock) { entries.toList() }

    fun exportText(): String = snapshot().joinToString("\n") { it.formatLine() }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            _flow.value = emptyList()
        }
    }
}
