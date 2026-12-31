package com.phoneuse.livevoice

import java.util.Locale

/**
 * Identifies spoken/written language ISO codes across 25+ scripts (including Bengali, Hindi,
 * Nepali, Hinglish, and Banglish) for Cartesia Sonic 3.6 and Gemini Live voice routing.
 * Adapted from DeepX Jarvis `UniversalLanguageRouter`.
 */
object UniversalLanguageRouter {

    private val NEPALI_DEVANAGARI_HINTS = listOf(
        "छ", "छु", "छैन", "छौ", "छन्", "थियो", "हुन्छ", "होइन", "तिमी", "तपाईं",
        "मलाई", "कस्तो", "गर्नु", "गर्छु", "नेपाल", "दाइ", "दिदी", "साथी", "राम्रो", "के छ",
    )
    private val NEPALI_ROMAN_HINTS = listOf(
        "kasto", "k cha", "k xa", "timi", "tapai", "malai", "huncha", "hunxa",
        "ramro", "sathi", "garnu", "dai", "didi", "chha", "chaina", "thikai",
    )
    private val HINGLISH_ROMAN_HINTS = listOf(
        "bhai", "yaar", "kya", "kaise", "karo", "kholo", "bhejo", "samjha", "mera", "meri", "nahi", "haan", "accha", "theek",
    )
    private val BANGLISH_ROMAN_HINTS = listOf(
        "ami", "tumi", "apni", "koro", "kholo", "amar", "tomar", "kemon", "bhalo", "hobe", "na", "ache", "parbe", "bolo",
    )

    fun detectLanguageCode(text: String, preferredTag: String = "auto"): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return fallbackFromPref(preferredTag)

        var hasDeva = false
        var hasBengali = false
        var hasGurmukhi = false
        var hasGujarati = false
        var hasTamil = false
        var hasTelugu = false
        var hasKannada = false
        var hasMalayalam = false
        var hasArabic = false
        var hasHangul = false
        var hasKana = false
        var hasCjk = false
        var hasCyrillic = false
        var hasThai = false

        for (ch in trimmed) {
            when (ch.code) {
                in 0x0900..0x097F -> hasDeva = true
                in 0x0980..0x09FF -> hasBengali = true
                in 0x0A00..0x0A7F -> hasGurmukhi = true
                in 0x0A80..0x0AFF -> hasGujarati = true
                in 0x0B80..0x0BFF -> hasTamil = true
                in 0x0C00..0x0C7F -> hasTelugu = true
                in 0x0C80..0x0CFF -> hasKannada = true
                in 0x0D00..0x0D7F -> hasMalayalam = true
                in 0x0600..0x06FF -> hasArabic = true
                in 0xAC00..0xD7AF -> hasHangul = true
                in 0x3040..0x30FF -> hasKana = true
                in 0x4E00..0x9FFF -> hasCjk = true
                in 0x0400..0x04FF -> hasCyrillic = true
                in 0x0E00..0x0E7F -> hasThai = true
            }
        }

        return when {
            hasDeva -> if (preferredTag.startsWith("ne", true) || NEPALI_DEVANAGARI_HINTS.any { trimmed.contains(it) }) "ne" else "hi"
            hasBengali -> "bn"
            hasGurmukhi -> "pa"
            hasGujarati -> "gu"
            hasTamil -> "ta"
            hasTelugu -> "te"
            hasKannada -> "kn"
            hasMalayalam -> "ml"
            hasArabic -> "ar"
            hasHangul -> "ko"
            hasKana -> "ja"
            hasCjk -> "zh"
            hasCyrillic -> "ru"
            hasThai -> "th"
            else -> {
                val low = " " + trimmed.lowercase(Locale.US) + " "
                when {
                    BANGLISH_ROMAN_HINTS.count { low.contains(" $it ") } >= 2 -> "bn"
                    NEPALI_ROMAN_HINTS.count { low.contains(" $it ") } >= 1 -> "ne"
                    HINGLISH_ROMAN_HINTS.count { low.contains(" $it ") } >= 2 -> "hi"
                    else -> fallbackFromPref(preferredTag)
                }
            }
        }
    }

    fun toBcp47LocaleTag(langCode: String): String = when (langCode.lowercase(Locale.US)) {
        "ne" -> "ne-NP"
        "hi" -> "hi-IN"
        "bn" -> "bn-IN"
        "ta" -> "ta-IN"
        "te" -> "te-IN"
        "mr" -> "mr-IN"
        "gu" -> "gu-IN"
        "pa" -> "pa-IN"
        "ja" -> "ja-JP"
        "ko" -> "ko-KR"
        "zh" -> "zh-CN"
        "es" -> "es-ES"
        "fr" -> "fr-FR"
        "de" -> "de-DE"
        "ar" -> "ar-SA"
        "ru" -> "ru-RU"
        "pt" -> "pt-BR"
        else -> "en-IN"
    }

    private fun fallbackFromPref(pref: String): String {
        val low = pref.trim().lowercase(Locale.US)
        return when {
            low.startsWith("bn") -> "bn"
            low.startsWith("hi") -> "hi"
            low.startsWith("ne") -> "ne"
            low == "auto" || low.isEmpty() -> "en"
            else -> low.substringBefore('-').substringBefore('_').ifBlank { "en" }
        }
    }
}
