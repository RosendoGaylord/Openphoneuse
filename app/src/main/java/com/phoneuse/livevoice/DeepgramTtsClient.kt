package com.phoneuse.livevoice

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

data class DeepgramVoiceOption(
    val id: String,
    val label: String,
)

val DEEPGRAM_VOICES = listOf(
    DeepgramVoiceOption("aura-2-thalia-en", "Thalia (Aura 2)"),
    DeepgramVoiceOption("aura-2-apollo-en", "Apollo (Aura 2)"),
    DeepgramVoiceOption("aura-asteria-en", "Asteria (Warm)"),
    DeepgramVoiceOption("aura-luna-en", "Luna (Friendly)"),
    DeepgramVoiceOption("aura-orion-en", "Orion (Clear)"),
    DeepgramVoiceOption("aura-arcas-en", "Arcas (Deep)"),
)

/**
 * Streaming **Deepgram Aura / Aura-2 TTS** client producing raw `24 kHz linear16` PCM chunks
 * directly into [JarvisLoudAudioEngine.writePcm24k]. Uses `Authorization: Token <key>` and
 * supports instant abort on barge-in. Zero external SDK dependency.
 */
object DeepgramTtsClient {
    const val DEFAULT_MODEL = "aura-2-thalia-en"
    const val DEFAULT_SAMPLE_RATE = 24_000
    private const val BASE_SPEAK_URL = "https://api.deepgram.com/v1/speak"
    private const val CHUNK_SIZE = 4_096

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    fun buildSpeakUrl(
        model: String = DEFAULT_MODEL,
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
    ): String {
        val safeModel = model.trim().ifBlank { DEFAULT_MODEL }
        val encoded = URLEncoder.encode(safeModel, "UTF-8")
        return "$BASE_SPEAK_URL?model=$encoded&encoding=linear16&sample_rate=$sampleRate&container=none"
    }

    /**
     * Deepgram Aura/Aura-2 TTS does not yet support Bengali, Hindi, or other Indic scripts.
     * In hybrid Deepgram mode, route those replies back to Gemini Native Audio automatically
     * so English plays via Deepgram Aura while Bengali/Hindi sound natural.
     */
    fun requiresNativeVoiceFallback(text: String, model: String = DEFAULT_MODEL): Boolean {
        val isEnglishModel = model.trim().lowercase().endsWith("-en")
        for (ch in text) {
            val code = ch.code
            // Indic blocks: Devanagari (Hindi), Bengali, Gurmukhi, Gujarati, Oriya, Tamil, Telugu, Kannada, Malayalam
            if (code in 0x0900..0x0DFF) return true
            if (isEnglishModel) {
                // Non-Latin scripts that an English Aura voice cannot pronounce naturally
                if (code in 0x0400..0x06FF || // Cyrillic, Hebrew, Arabic
                    code in 0x0E00..0x0E7F || // Thai
                    code in 0x3040..0x9FFF || // Japanese / Chinese
                    code in 0xAC00..0xD7AF    // Korean Hangul
                ) return true
            }
        }
        return false
    }

    fun abortActiveStream() {
        val conn = activeConnection
        activeConnection = null
        if (conn != null) {
            runCatching { conn.disconnect() }
        }
    }

    /**
     * Streams raw PCM16 chunks at [sampleRate] Hz. Runs synchronously — call from an IO dispatcher.
     */
    fun streamPcmChunks(
        apiKey: String,
        text: String,
        model: String = DEFAULT_MODEL,
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onPcmChunk: (ByteArray) -> Unit,
        onError: (String) -> Unit = {},
    ): Boolean {
        val key = apiKey.trim()
        val bodyText = text.trim()
        if (key.isEmpty()) {
            onError("Deepgram API key is missing.")
            return false
        }
        if (bodyText.isEmpty()) return false

        val payload = buildJsonObject { put("text", bodyText) }.toString().toByteArray(StandardCharsets.UTF_8)
        val conn = runCatching {
            (URL(buildSpeakUrl(model, sampleRate)).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 6_000
                readTimeout = 20_000
                doOutput = true
                setRequestProperty("Authorization", "Token $key")
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/octet-stream")
                setFixedLengthStreamingMode(payload.size)
            }
        }.getOrElse {
            onError("Deepgram connect failed: ${it.message ?: it.javaClass.simpleName}")
            return false
        }

        activeConnection = conn
        return try {
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val hint = when (code) {
                    401 -> "check Deepgram API key"
                    403 -> "access denied"
                    429 -> "rate limit reached"
                    else -> "request failed"
                }
                onError("Deepgram HTTP $code ($hint)")
                return false
            }

            var receivedAny = false
            val buf = ByteArray(CHUNK_SIZE)
            conn.inputStream.use { input ->
                while (!cancelled.get()) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    receivedAny = true
                    onPcmChunk(buf.copyOf(read))
                }
            }
            receivedAny && !cancelled.get()
        } catch (e: Exception) {
            if (!cancelled.get()) {
                onError("Deepgram stream error: ${e.message ?: e.javaClass.simpleName}")
            }
            false
        } finally {
            if (activeConnection === conn) activeConnection = null
            runCatching { conn.disconnect() }
        }
    }
}
