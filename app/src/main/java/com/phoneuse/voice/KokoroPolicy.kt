package com.phoneuse.voice

import java.util.Locale

internal object KokoroPolicy {
    const val ARCHIVE_BYTES = 132353410L
    const val ARCHIVE_SHA256 = "72c347230107ef8a31098ec4d468a605244beef5f1ed00db97efa13518800653"
    const val ARCHIVE_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-multi-lang-v1_0.tar.bz2"
    const val SYSTEM = -1
    data class Voice(val id: Int, val label: String)
    val voices = listOf(Voice(3, "Heart · Female"), Voice(2, "Bella · Female"), Voice(11, "Adam · Male"), Voice(16, "Michael · Male"))
    val files = mapOf(
        "model.int8.onnx" to "model.onnx",
        "voices.bin" to "voices.bin",
        "tokens.txt" to "tokens.txt",
        "lexicon-us-en.txt" to "lexicon-us-en.txt",
    )
    fun supported(text: String, locale: Locale): Boolean =
        locale.language == "en" && text.any { it.isLetter() } &&
            text.none { it.isLetter() && Character.UnicodeScript.of(it.code) != Character.UnicodeScript.LATIN }

    fun destination(path: String): String? {
        val prefix = "kokoro-int8-multi-lang-v1_0/"
        if (!path.startsWith(prefix)) return null
        return files[path.removePrefix(prefix)]
    }

    // Keep the first playback short, and never send a whole long chat answer to native inference.
    fun chunks(text: String, limit: Int = 240): List<String> {
        require(limit >= 2)
        val result = mutableListOf<String>()
        var remaining = text.trim()
        while (remaining.length > limit) {
            val space = remaining.take(limit + 1).indexOfLast { it.isWhitespace() }
            val sentence = (1..minOf(limit, remaining.length - 1)).lastOrNull {
                remaining[it].isWhitespace() && remaining[it - 1] in ".!?" && it >= limit / 3
            }
            var split = sentence ?: space.takeIf { it > 0 } ?: limit
            if (Character.isHighSurrogate(remaining[split - 1])) split--
            result += remaining.substring(0, split).trim()
            remaining = remaining.substring(split).trimStart()
        }
        if (remaining.isNotBlank()) result += remaining
        return result
    }
}
