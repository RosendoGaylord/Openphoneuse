package com.phoneuse.localbrain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Auto-discovers optional on-device loopback LLM servers (Termux Ollama on `:11434` or
 * `llama.cpp` on `:8080`) for zero-cost offline reasoning on high-RAM phones (e.g. OnePlus 12R).
 * Adapted from DeepX Jarvis `QwenLocalHub`.
 */
object LocalLlmHub {

    const val OLLAMA_BASE = "http://127.0.0.1:11434"
    const val OLLAMA_CHAT_URL = "http://127.0.0.1:11434/v1/chat/completions"
    const val LLAMA_CPP_BASE = "http://127.0.0.1:8080"
    const val LLAMA_CPP_CHAT_URL = "http://127.0.0.1:8080/v1/chat/completions"

    const val TERMUX_INSTALL_FAST =
        "pkg update -y && pkg install -y ollama && (ollama serve &) && sleep 2 && ollama pull qwen2.5:0.5b"
    const val TERMUX_INSTALL_BALANCED =
        "pkg update -y && pkg install -y ollama && (ollama serve &) && sleep 2 && ollama pull qwen2.5:1.5b"

    private const val PROBE_TIMEOUT_MS = 120
    private const val ONLINE_CACHE_TTL_MS = 20_000L
    private const val OFFLINE_CACHE_TTL_MS = 60_000L

    private val json = Json { ignoreUnknownKeys = true }
    private val lastProbeMs = AtomicLong(0L)
    private val probeInFlight = AtomicBoolean(false)
    private val cached = AtomicReference(Status.OFFLINE)

    data class Status(
        val online: Boolean,
        val endpointUrl: String,
        val modelName: String,
        val serverKind: String,
    ) {
        companion object {
            val OFFLINE = Status(false, OLLAMA_CHAT_URL, "qwen2.5:1.5b", "offline")
        }
    }

    private val MODEL_PRIORITY = listOf(
        "qwen2.5:0.5b", "qwen3:0.6b", "gemma3:1b", "qwen2.5:1.5b", "qwen3:1.7b",
        "gemma2:2b", "qwen2.5:3b", "qwen3:4b", "qwen2:1.5b", "qwen2:0.5b",
    )

    private val DEEP_MARKERS = listOf(
        "who is ", "who was ", "tell me about ", "biography", "history of ",
        "in detail", "deep dive", "explain ", "compare ", "difference between ",
        "why does ", "how does ", "teach me ", "step by step", "latest news",
        "कौन है", "विस्तार से", "समझाओ", "ইতিহাস", "বিস্তারিত", "ব্যাখ্যা",
    )

    fun isDeepTaskQuery(query: String): Boolean {
        val norm = query.trim().lowercase(Locale.US)
        if (norm.isEmpty()) return false
        if (DEEP_MARKERS.any { norm.contains(it) }) return true
        return norm.split(Regex("\\s+")).size >= 14
    }

    fun pickFastestModel(available: List<String>): String? {
        if (available.isEmpty()) return null
        val lower = available.associateBy { it.lowercase(Locale.US) }
        for (preferred in MODEL_PRIORITY) {
            lower[preferred]?.let { return it }
            available.firstOrNull { it.lowercase(Locale.US).startsWith(preferred) }?.let { return it }
        }
        available.firstOrNull {
            val l = it.lowercase(Locale.US)
            l.contains("qwen") || l.contains("gemma")
        }?.let { return it }
        return available.first()
    }

    fun cachedStatus(): Status = cached.get()

    fun probeNow(force: Boolean = false): Status {
        val now = System.currentTimeMillis()
        val prev = cached.get()
        val ttl = if (prev.online) ONLINE_CACHE_TTL_MS else OFFLINE_CACHE_TTL_MS
        if (!force && now - lastProbeMs.get() < ttl) return prev
        if (!probeInFlight.compareAndSet(false, true)) return prev

        return try {
            lastProbeMs.set(now)
            val result = probeOllama() ?: probeLlamaCpp() ?: Status.OFFLINE
            cached.set(result)
            result
        } finally {
            probeInFlight.set(false)
        }
    }

    private fun probeOllama(): Status? = runCatching {
        val body = httpGet("$OLLAMA_BASE/api/tags") ?: return null
        val names = json.parseToJsonElement(body).jsonObject["models"]?.jsonArray
            ?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull }
            .orEmpty()
        val picked = pickFastestModel(names) ?: return null
        Status(true, OLLAMA_CHAT_URL, picked, "ollama")
    }.getOrNull()

    private fun probeLlamaCpp(): Status? = runCatching {
        val body = httpGet("$LLAMA_CPP_BASE/v1/models") ?: return null
        val names = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray
            ?.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull }
            .orEmpty()
        val picked = pickFastestModel(names) ?: "local-model"
        Status(true, LLAMA_CPP_CHAT_URL, picked, "llama.cpp")
    }.getOrNull()

    private fun httpGet(url: String): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = PROBE_TIMEOUT_MS
            readTimeout = PROBE_TIMEOUT_MS
        }
        return try {
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
