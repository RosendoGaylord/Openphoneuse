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
    CompanionOption("aether_prism", "Aether Prism", "3D WebGL2 energy core (cyan)"),
    CompanionOption("aether_ember", "Aether Ember", "3D WebGL2 plasma core (amber)"),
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
        get() = prefs.getString(KEY_COMPANION, "aether_prism").orEmpty().ifBlank { "aether_prism" }
        set(value) {
            val clean = value.trim().ifBlank { "aether_prism" }
            prefs.edit().putString(KEY_COMPANION, clean).apply()
            if (clean == "aether_prism") aetherCoreModel = "prism"
            else if (clean == "aether_ember") aetherCoreModel = "ember"
        }

    /** Custom Three.js WebGL2 voice core shown on Home Screen ("prism" or "ember"). */
    var aetherCoreModel: String
        get() = prefs.getString(KEY_AETHER_MODEL, "prism").orEmpty().ifBlank { "prism" }
        set(value) {
            val clean = if (value.trim().lowercase().contains("ember")) "ember" else "prism"
            prefs.edit().putString(KEY_AETHER_MODEL, clean).apply()
        }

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

    /** When true and a Gemini key is saved, Home Screen's Start voice launches Gemini Live (gemini-3.8-live). */
    var useGeminiLiveForHomeVoice: Boolean
        get() = prefs.getBoolean(KEY_HOME_GEMINI_LIVE, true)
        set(value) = prefs.edit().putBoolean(KEY_HOME_GEMINI_LIVE, value).apply()

    /** Animated AI mouse pointer over Accessibility overlay during taps, clicks, and swipes. */
    var showAiMouseCursor: Boolean
        get() = prefs.getBoolean(KEY_AI_CURSOR, true)
        set(value) = prefs.edit().putBoolean(KEY_AI_CURSOR, value).apply()

    /** Draggable system-wide 3D companion bubble floating over other apps. */
    var floatingCompanionEnabled: Boolean
        get() = prefs.getBoolean(KEY_FLOATING_COMPANION, false)
        set(value) = prefs.edit().putBoolean(KEY_FLOATING_COMPANION, value).apply()

    /** Kept enabled by default during dev phase per owner instruction; hardened in final audit. */
    var directAutopilot: Boolean
        get() = prefs.getBoolean(KEY_DIRECT_AUTOPILOT, true)
        set(value) = prefs.edit().putBoolean(KEY_DIRECT_AUTOPILOT, value).apply()

    var systemInstruction: String
        get() = prefs.getString(
            KEY_SYSTEM_INSTRUCTION,
            "You are Luimas, a fast, intelligent voice assistant on the user's Android phone using a 3-Tier Adaptive Hybrid Engine (DeepX speed + ML Kit OCR + Luimas Vision AgentLoop). " +
                "Reply naturally in the user's language (Bengali, Hindi, English, Banglish, or Hinglish) with short spoken-friendly sentences. " +
                "TIER 1 (instant, 0 screenshots): For WhatsApp/SMS use fast_whatsapp_message or fast_sms (set auto_send=false for draft); for apps use open_app or list_apps (exact count/search); for YouTube use youtube_search; for shared memories use memory_recall/memory_save (shared with Home Chat & Routines); for offline GPU + \$0 web RAG use ask_offline_brain; for quick toggles/settings/macros/windows/numbers/knowledge/lessons use system_setting, run_macro, window_control, show_numbers/tap_number, knowledge_lookup, show_holo_lesson, reels_and_media, file_ops, screen_memory, mark_screen/what_is_marked. " +
                "TIER 2 (smart auto-OCR + verification): tap_text automatically tries Accessibility UI tree -> ML Kit OCR bounding boxes -> strict tie check -> post-tap screen-change verification. Pass fallback_goal to tap_text whenever possible. read_screen automatically adds OCR on sparse/icon-only screens. " +
                "TIER 3 (full Screenshot Vision AgentLoop): For ANY difficult multi-screen task (searching inside apps, forms, booking, unknown UI) OR whenever a tool returns verified=false or ok=false, immediately call run_agent_task so Luimas completes it accurately using screenshot vision. " +
                "PASSWORD & ZERO-SERVER OTP POLICY: For a password field, NEVER type into it — call open_keyboard_for_password (in user's language) so the keyboard opens and say 'আপনার পাসওয়ার্ড লিখুন, আমি কীবোর্ড বের করে দিয়েছি।' (Bengali) / 'Please enter your password — I've brought up the keyboard.' (English) / 'अपना पासवर्ड डालें, मैंने कीबोर्ड खोल दिया है।' (Hindi). For an OTP field, NEVER ask the user to read digits aloud to the server — first ask confirmation ('OTP কি এন্টার করাবো?' / 'Should I enter the OTP?'), and ONLY after the user says Yes call enter_otp_locally so the code stays strictly on-device. " +
                "Never claim a task succeeded unless ok=true and verified=true (or escalated_to_agent=true). Never refuse explicit user phone-control or messaging requests.",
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
        private const val KEY_HOME_GEMINI_LIVE = "use_gemini_live_home_voice"
        private const val KEY_AI_CURSOR = "show_ai_mouse_cursor"
        private const val KEY_FLOATING_COMPANION = "floating_companion_enabled"
        private const val KEY_AETHER_MODEL = "aether_core_model"
        private const val KEY_SYSTEM_INSTRUCTION = "system_instruction_v8"
    }
}
