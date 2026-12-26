package com.phoneuse.bridge

import java.util.Locale

enum class TtsDeliveryState {
    QUEUED,
    STARTED,
    COMPLETED,
    FAILED,
    CANCELLED,
}

/**
 * Response language policy and TTS delivery mismatch guard (Phase 3.3).
 * Prevents unintended French responses (e.g. DeepSeek returning French on English-configured tasks)
 * while honoring explicit user language overrides and existing choices (`en-IN`, `en-US`, `bn-IN`, `hi-IN`).
 */
object LanguagePolicy {
    private val frenchMarkers = Regex(
        """\b(voici|bonjour|salut|votre|paramètres|réglages|écran|pourcentage|batterie|l'écran|d'écran|s'il vous plaît|calculatrice|recherche|résultat|merci|aucun|disponible|mémoire|stockage|vous êtes|c'est|est à|dans les|sur l'écran)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val bengaliScript = Regex("""[\u0980-\u09FF]""")
    private val devanagariScript = Regex("""[\u0900-\u097F]""")

    fun resolveEffectiveLanguage(userGoal: String, configuredTag: String): String {
        val low = userGoal.lowercase(Locale.ROOT)
        return when {
            low.contains("in bengali") || low.contains("in bangla") || low.contains("বাংলায়") || low.contains("বাংলায়") -> "bn-IN"
            low.contains("in hindi") || low.contains("हिंदी में") || low.contains("हिन्दी में") -> "hi-IN"
            low.contains("in french") || low.contains("en français") -> "fr-FR"
            low.contains("in english") -> if (configuredTag.startsWith("en", ignoreCase = true)) configuredTag else "en-IN"
            bengaliScript.containsMatchIn(userGoal) && !low.contains("english") -> "bn-IN"
            devanagariScript.containsMatchIn(userGoal) && !low.contains("english") -> "hi-IN"
            else -> configuredTag.ifBlank { "en-IN" }
        }
    }

    fun languageDisplayName(tag: String): String = when (tag.lowercase(Locale.ROOT)) {
        "en-in" -> "English (India)"
        "en-us" -> "English (US)"
        "bn-in", "bn" -> "Bengali"
        "hi-in", "hi" -> "Hindi"
        "fr-fr", "fr" -> "French"
        else -> tag
    }

    fun buildPromptDirective(tag: String): String =
        "Respond and write any 'speak'/'summary' text strictly in ${languageDisplayName(tag)} ($tag)."

    /**
     * Detects clear language mismatches before TTS speaking (e.g. French prose when English is active).
     * Returns a short mismatch reason string, or `null` if the text matches [expectedTag] reasonably.
     */
    fun detectMismatch(text: String, expectedTag: String): String? {
        val clean = text.trim()
        if (clean.length < 4) return null
        val lang = expectedTag.lowercase(Locale.ROOT).substringBefore('-')
        val frHits = frenchMarkers.findAll(clean).map { it.value.lowercase(Locale.ROOT) }.toSet()
        val hasBn = bengaliScript.containsMatchIn(clean)
        val hasHi = devanagariScript.containsMatchIn(clean)

        return when (lang) {
            "en" -> when {
                frHits.size >= 2 || (frHits.size == 1 && clean.contains(Regex("""[éèêàçœ]"""))) ->
                    "Detected French phrasing (${frHits.take(3).joinToString(",")}) for English ($expectedTag)"
                hasBn -> "Detected Bengali script for English ($expectedTag)"
                hasHi -> "Detected Devanagari script for English ($expectedTag)"
                else -> null
            }
            "bn" -> when {
                frHits.size >= 2 -> "Detected French phrasing for Bengali ($expectedTag)"
                hasHi && !hasBn -> "Detected Devanagari script for Bengali ($expectedTag)"
                else -> null
            }
            "hi" -> when {
                frHits.size >= 2 -> "Detected French phrasing for Hindi ($expectedTag)"
                hasBn && !hasHi -> "Detected Bengali script for Hindi ($expectedTag)"
                else -> null
            }
            else -> null
        }
    }
}
