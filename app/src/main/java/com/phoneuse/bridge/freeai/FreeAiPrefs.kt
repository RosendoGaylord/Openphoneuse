package com.phoneuse.bridge.freeai

import android.content.Context
import com.phoneuse.security.KeystoreSecretBox

/**
 * Isolated preferences store for the optional Phase 3.0 FreeAi background worker provider.
 * Kept completely separate from Luimas's original SettingsStore and ChatGPT BridgePrefs.
 *
 * Privacy note: FreeAi talks to a third-party online service (https://www.yiaho.com) through
 * the user's own Termux Chromium worker. Auth tokens are encrypted at rest via AndroidKeyStore
 * [KeystoreSecretBox] in MODE_PRIVATE prefs and MUST NEVER be written to diagnostic logs.
 */
class FreeAiPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val secrets = KeystoreSecretBox()

    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        }

    var port: Int
        get() = prefs.getInt(KEY_PORT, DEFAULT_PORT).coerceIn(1024, 65535)
        set(value) {
            prefs.edit().putInt(KEY_PORT, value.coerceIn(1024, 65535)).apply()
        }

    var authToken: String
        get() {
            val raw = prefs.getString(KEY_TOKEN, "").orEmpty()
            if (raw.isEmpty()) return ""
            secrets.open(raw)?.let { return it }
            // Seamless one-time migration from legacy plaintext token
            if (!raw.startsWith("v1:")) {
                prefs.edit().putString(KEY_TOKEN, secrets.seal(raw)).apply()
                return raw
            }
            return ""
        }
        set(value) {
            val trimmed = value.trim()
            val stored = if (trimmed.isEmpty()) "" else secrets.seal(trimmed)
            prefs.edit().putString(KEY_TOKEN, stored).apply()
        }

    var selectedModel: String
        get() = prefs.getString(KEY_MODEL, "deepseek").orEmpty().ifBlank { "deepseek" }
        set(value) {
            prefs.edit().putString(KEY_MODEL, value.trim().ifBlank { "deepseek" }).apply()
        }

    var timeoutMs: Long
        get() = prefs.getLong(KEY_TIMEOUT_MS, DEFAULT_TIMEOUT_MS).coerceIn(5_000L, 180_000L)
        set(value) {
            prefs.edit().putLong(KEY_TIMEOUT_MS, value.coerceIn(5_000L, 180_000L)).apply()
        }

    var reuseConversation: Boolean
        get() = prefs.getBoolean(KEY_REUSE_CONV, true)
        set(value) {
            prefs.edit().putBoolean(KEY_REUSE_CONV, value).apply()
        }

    var privacyAcknowledged: Boolean
        get() = prefs.getBoolean(KEY_PRIVACY_ACK, false)
        set(value) {
            prefs.edit().putBoolean(KEY_PRIVACY_ACK, value).apply()
        }

    var allowFallbackToChatGpt: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_FALLBACK, true)
        set(value) {
            prefs.edit().putBoolean(KEY_ALLOW_FALLBACK, value).apply()
        }

    fun isConfigured(): Boolean = enabled && privacyAcknowledged && authToken.length >= 16

    companion object {
        const val DEFAULT_PORT = 17841
        const val DEFAULT_TIMEOUT_MS = 60_000L
        private const val PREFS_NAME = "luimas_freeai_prefs"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PORT = "port"
        private const val KEY_TOKEN = "auth_token"
        private const val KEY_MODEL = "selected_model"
        private const val KEY_TIMEOUT_MS = "timeout_ms"
        private const val KEY_REUSE_CONV = "reuse_conversation"
        private const val KEY_PRIVACY_ACK = "privacy_acknowledged"
        private const val KEY_ALLOW_FALLBACK = "allow_fallback_chatgpt"
    }
}
