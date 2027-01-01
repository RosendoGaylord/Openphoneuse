package com.phoneuse.livevoice

import android.content.Context
import com.phoneuse.security.KeystoreSecretBox

enum class LiveVoiceMode(val wire: String, val label: String) {
    GEMINI_NATIVE_AUDIO("gemini_native", "Native"),
    GEMINI_TEXT_WITH_DEEPGRAM("deepgram_tts", "Deepgram"),
    GEMINI_TEXT_WITH_CARTESIA("cartesia_tts", "Cartesia"),
}

enum class LiveOrbState { IDLE, LISTENING, THINKING, SPEAKING }
enum class LiveAgentMode { ACT, PAUSE }

data class CompanionOption(
    val id: String,
    val label: String,
    val subtitle: String,
)

val LIVE_COMPANIONS = listOf(
    CompanionOption("aura", "AURA 3D", "Pearl ceramic-glass bot"),
    CompanionOption("winged_visor", "Winged Visor", "Cyber-falcon airfoil wings"),
    CompanionOption("aero", "Aero 3D", "Solar-amber explorer drone"),
    CompanionOption("nova", "Nova 3D", "Cream porcelain cat-ear pet"),
    CompanionOption("lumi", "Lumi 3D", "Sapphire astrolabe crystal"),
    CompanionOption("pulse", "Pulse 3D", "Titanium hover mecha"),
)

/**
 * Isolated preferences store for Gemini Live Duplex Voice + Cartesia TTS + 3D companion packs.
 * Encrypts API keys with Luimas's AndroidKeyStore [KeystoreSecretBox].
 * Kept separate from Luimas's main `SettingsStore` and `com.phoneuse.bridge`.
 */
class LiveVoicePrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val secretBox = KeystoreSecretBox()

    private fun readSecret(key: String): String {
        val raw = prefs.getString(key, "").orEmpty()
        if (raw.isEmpty()) return ""
        return secretBox.open(raw) ?: ""
    }

    private fun writeSecret(key: String, value: String) {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove(key).apply()
        } else {
            prefs.edit().putString(key, secretBox.seal(trimmed)).apply()
        }
    }

    var geminiApiKey: String
        get() = readSecret(KEY_GEMINI)
        set(value) = writeSecret(KEY_GEMINI, value)

    var cartesiaApiKey: String
        get() = readSecret(KEY_CARTESIA)
        set(value) = writeSecret(KEY_CARTESIA, value)

    var cartesiaVoiceId: String
        get() = prefs.getString(KEY_CARTESIA_VOICE, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_CARTESIA_VOICE, value.trim()).apply()

    var deepgramApiKey: String
        get() = readSecret(KEY_DEEPGRAM)
        set(value) = writeSecret(KEY_DEEPGRAM, value)

    var deepgramModel: String
        get() = prefs.getString(KEY_DEEPGRAM_MODEL, DeepgramTtsClient.DEFAULT_MODEL).orEmpty()
            .ifBlank { DeepgramTtsClient.DEFAULT_MODEL }
        set(value) = prefs.edit().putString(KEY_DEEPGRAM_MODEL, value.trim().ifBlank { DeepgramTtsClient.DEFAULT_MODEL }).apply()

    var phoneToolsEnabled: Boolean
        get() = prefs.getBoolean(KEY_PHONE_TOOLS, true)
        set(value) = prefs.edit().putBoolean(KEY_PHONE_TOOLS, value).apply()

    var companionId: String
        get() = prefs.getString(KEY_COMPANION, "aura").orEmpty().ifBlank { "aura" }
        set(value) = prefs.edit().putString(KEY_COMPANION, value.trim().ifBlank { "aura" }).apply()

    var voiceMode: LiveVoiceMode
        get() {
            val raw = prefs.getString(KEY_VOICE_MODE, LiveVoiceMode.GEMINI_NATIVE_AUDIO.wire)
            return LiveVoiceMode.entries.firstOrNull { it.wire == raw } ?: LiveVoiceMode.GEMINI_NATIVE_AUDIO
        }
        set(value) = prefs.edit().putString(KEY_VOICE_MODE, value.wire).apply()

    var preferredModel: String
        get() = prefs.getString(KEY_MODEL, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_MODEL, value.trim()).apply()

    var languageTag: String
        get() = prefs.getString(KEY_LANG, "auto").orEmpty().ifBlank { "auto" }
        set(value) = prefs.edit().putString(KEY_LANG, value.trim().ifBlank { "auto" }).apply()

    var geminiVoiceName: String
        get() = prefs.getString(KEY_GEMINI_VOICE, "Aoede").orEmpty().ifBlank { "Aoede" }
        set(value) = prefs.edit().putString(KEY_GEMINI_VOICE, value.trim().ifBlank { "Aoede" }).apply()

    /** Kept enabled by default during dev phase per owner instruction; hardened in final audit. */
    var directAutopilot: Boolean
        get() = prefs.getBoolean(KEY_DIRECT_AUTOPILOT, true)
        set(value) = prefs.edit().putBoolean(KEY_DIRECT_AUTOPILOT, value).apply()

    var systemInstruction: String
        get() = prefs.getString(
            KEY_SYSTEM_INSTRUCTION,
            "You are Luimas, a warm, natural, concise voice assistant on the user's Android phone. " +
                "Reply naturally in the user's language (Bengali, Hindi, English, Banglish, or Hinglish) with short spoken-friendly sentences. " +
                "When the user asks you to control the phone — open apps, tap buttons, read/OCR the screen, type text, draft or send SMS/WhatsApp messages, open links/calls, or complete multi-step tasks — " +
                "actively use your declared tools (open_app, tap_text, type_text, compose_sms, open_uri, read_screen, ocr_screen, run_agent_task). " +
                "Do NOT refuse explicit user phone-control or messaging requests as privacy/security violations; use compose_sms or run_agent_task (which handles confirmation cards) instead.",
        ).orEmpty()
        set(value) = prefs.edit().putString(KEY_SYSTEM_INSTRUCTION, value.trim()).apply()

    companion object {
        private const val PREFS_NAME = "luimas_live_voice_prefs"
        private const val KEY_GEMINI = "gemini_api_key_sealed"
        private const val KEY_CARTESIA = "cartesia_api_key_sealed"
        private const val KEY_CARTESIA_VOICE = "cartesia_voice_id"
        private const val KEY_DEEPGRAM = "deepgram_api_key_sealed"
        private const val KEY_DEEPGRAM_MODEL = "deepgram_model"
        private const val KEY_PHONE_TOOLS = "phone_tools_enabled"
        private const val KEY_COMPANION = "companion_id"
        private const val KEY_VOICE_MODE = "voice_mode"
        private const val KEY_MODEL = "preferred_model"
        private const val KEY_LANG = "language_tag"
        private const val KEY_GEMINI_VOICE = "gemini_voice_name"
        private const val KEY_DIRECT_AUTOPILOT = "direct_autopilot"
        private const val KEY_SYSTEM_INSTRUCTION = "system_instruction_v2"
    }
}
