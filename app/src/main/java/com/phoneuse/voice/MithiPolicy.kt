package com.phoneuse.voice

import java.util.Locale

internal object MithiPolicy {
    data class Language(val code: String, val label: String, val sample: String)
    val languages = listOf(
        Language("bn", "Bengali", "নমস্কার, আমি লুইমাস। আজ আপনাকে কীভাবে সাহায্য করতে পারি?"),
        Language("hi", "Hindi", "नमस्ते, मैं लुइमास हूँ। आज मैं आपकी कैसे मदद कर सकता हूँ?"),
        Language("en", "English", "Hello, I am Luimas. How can I help you today?"),
        Language("gu", "Gujarati", "નમસ્તે! આજે હું તમને કેવી રીતે મદદ કરી શકું?"),
        Language("kn", "Kannada", "ನಮಸ್ಕಾರ! ಇಂದು ನಾನು ನಿಮಗೆ ಹೇಗೆ ಸಹಾಯ ಮಾಡಲಿ?"),
        Language("ml", "Malayalam", "നമസ്കാരം! ഇന്ന് ഞാൻ നിങ്ങളെ എങ്ങനെ സഹായിക്കാം?"),
        Language("mr", "Marathi", "नमस्कार! आज मी तुमची कशी मदत करू शकतो?"),
        Language("or", "Odia", "ନମସ୍କାର! ଆଜି ମୁଁ ଆପଣଙ୍କୁ କିପରି ସାହାଯ୍ୟ କରିବି?"),
        Language("pa", "Punjabi", "ਸਤ ਸ੍ਰੀ ਅਕਾਲ! ਅੱਜ ਮੈਂ ਤੁਹਾਡੀ ਕਿਵੇਂ ਮਦਦ ਕਰ ਸਕਦਾ ਹਾਂ?"),
        Language("ta", "Tamil", "வணக்கம்! இன்று நான் உங்களுக்கு எப்படி உதவலாம்?"),
        Language("te", "Telugu", "నమస్కారం! ఈ రోజు నేను మీకు ఎలా సహాయం చేయగలను?"),
    )
    val voices = listOf("charvi" to "Charvi · Female", "satvik" to "Satvik · Male")
    val modes = listOf(3 to "Light", 5 to "Balanced", 8 to "Fast")
    private val supported = languages.map { it.code }.toSet()

    // Script matching lets a Bengali/Hindi reply work even when the device language is English.
    // The locale distinguishes Marathi from Hindi, which share a script.
    fun language(text: String, locale: Locale): String? {
        val counts = mutableMapOf<String, Int>()
        for (c in text) {
            if (!c.isLetter()) continue
            val lang = when (Character.UnicodeScript.of(c.code)) {
                Character.UnicodeScript.BENGALI -> "bn"
                Character.UnicodeScript.DEVANAGARI -> if (locale.language == "mr") "mr" else "hi"
                Character.UnicodeScript.GUJARATI -> "gu"
                Character.UnicodeScript.KANNADA -> "kn"
                Character.UnicodeScript.MALAYALAM -> "ml"
                Character.UnicodeScript.ORIYA -> "or"
                Character.UnicodeScript.GURMUKHI -> "pa"
                Character.UnicodeScript.TAMIL -> "ta"
                Character.UnicodeScript.TELUGU -> "te"
                Character.UnicodeScript.LATIN -> "en"
                else -> return null
            }
            counts[lang] = (counts[lang] ?: 0) + 1
        }
        if (counts.isEmpty()) return locale.language.takeIf { it in supported }
        // Mixed English words in an Indic sentence use the Indic front end.
        return counts.filterKeys { it != "en" }.maxByOrNull { it.value }?.key ?: "en"
    }
}
