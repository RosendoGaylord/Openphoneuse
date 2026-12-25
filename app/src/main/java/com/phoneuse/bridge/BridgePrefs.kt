package com.phoneuse.bridge

import android.content.Context

/**
 * Lightweight SharedPreferences store for experimental bridge settings:
 * - Optional dedicated ChatGPT conversation URL/ID for Luimas.
 * - Configurable timeouts and preferred voice language tag for the Phase 2 loop.
 *
 * Kept separate from Luimas's main `SettingsStore` so existing preferences remain untouched.
 */
class BridgePrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var dedicatedConversationId: String
        get() = prefs.getString(KEY_CONVERSATION_ID, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_CONVERSATION_ID, extractConversationId(value)).apply()
        }

    var responseTimeoutMs: Long
        get() = prefs.getLong(KEY_RESPONSE_TIMEOUT_MS, BridgeConstants.DEFAULT_RESPONSE_TIMEOUT_MS)
            .coerceIn(10_000L, 180_000L)
        set(value) {
            prefs.edit().putLong(KEY_RESPONSE_TIMEOUT_MS, value.coerceIn(10_000L, 180_000L)).apply()
        }

    var streamQuietMs: Long
        get() = prefs.getLong(KEY_STREAM_QUIET_MS, BridgeConstants.DEFAULT_STREAM_QUIET_MS)
            .coerceIn(600L, 6_000L)
        set(value) {
            prefs.edit().putLong(KEY_STREAM_QUIET_MS, value.coerceIn(600L, 6_000L)).apply()
        }

    var maxAutonomousSteps: Int
        get() = prefs.getInt(KEY_MAX_STEPS, 8).coerceIn(1, 20)
        set(value) {
            prefs.edit().putInt(KEY_MAX_STEPS, value.coerceIn(1, 20)).apply()
        }

    var speakProgress: Boolean
        get() = prefs.getBoolean(KEY_SPEAK_PROGRESS, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SPEAK_PROGRESS, value).apply()
        }

    var voiceLanguageTag: String
        get() = prefs.getString(KEY_VOICE_LANG_TAG, "en-IN").orEmpty().ifBlank { "en-IN" }
        set(value) {
            prefs.edit().putString(KEY_VOICE_LANG_TAG, value.trim().ifBlank { "en-IN" }).apply()
        }

    var executionMode: ExecutionMode
        get() {
            val raw = prefs.getString(KEY_EXECUTION_MODE, ExecutionMode.INTELLIGENT_AUTO.name).orEmpty()
            return ExecutionMode.entries.firstOrNull { it.name == raw } ?: ExecutionMode.INTELLIGENT_AUTO
        }
        set(value) {
            prefs.edit().putString(KEY_EXECUTION_MODE, value.name).apply()
        }

    companion object {
        private const val PREFS_NAME = "luimas_bridge_prefs"
        private const val KEY_CONVERSATION_ID = "dedicated_conversation_id"
        private const val KEY_RESPONSE_TIMEOUT_MS = "response_timeout_ms"
        private const val KEY_STREAM_QUIET_MS = "stream_quiet_ms"
        private const val KEY_MAX_STEPS = "max_autonomous_steps"
        private const val KEY_SPEAK_PROGRESS = "speak_progress"
        private const val KEY_VOICE_LANG_TAG = "voice_language_tag"
        private const val KEY_EXECUTION_MODE = "execution_mode"

        private val convUrlRegex = Regex("""chatgpt\.com/c/([a-zA-Z0-9\-]{6,128})""")
        private val convIdRegex = Regex("""^[a-zA-Z0-9\-]{6,128}$""")

        /** Accepts either a bare conversation ID or a full `https://chatgpt.com/c/<id>` URL. */
        fun extractConversationId(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            convUrlRegex.find(trimmed)?.groupValues?.get(1)?.let { return it }
            return if (convIdRegex.matches(trimmed)) trimmed else ""
        }
    }
}
