package com.phoneuse.tinyasr

import android.content.Context

/** Stores user preferences for **TinyASR** offline speech recognition. */
object TinyAsrPrefs {
    private const val PREFS = "luimas_tinyasr_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SELECTED_LANG = "selected_lang"
    private const val KEY_INSTALLED_CODES = "installed_codes"
    private const val KEY_AUTO_DETECT = "auto_detect"

    private fun sp(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = sp(context).getBoolean(KEY_ENABLED, true)
    fun setEnabled(context: Context, value: Boolean) {
        sp(context).edit().putBoolean(KEY_ENABLED, value).apply()
    }

    fun selectedLanguage(context: Context): String =
        sp(context).getString(KEY_SELECTED_LANG, "auto").orEmpty().ifBlank { "auto" }

    fun setSelectedLanguage(context: Context, code: String) {
        sp(context).edit().putString(KEY_SELECTED_LANG, code.trim().lowercase().ifBlank { "auto" }).apply()
    }

    fun installedCodes(context: Context): Set<String> =
        sp(context).getStringSet(KEY_INSTALLED_CODES, emptySet()).orEmpty().toSet()

    fun addInstalledCode(context: Context, code: String) {
        val next = installedCodes(context) + code.trim().lowercase()
        sp(context).edit().putStringSet(KEY_INSTALLED_CODES, next).apply()
    }

    fun removeInstalledCode(context: Context, code: String) {
        val next = installedCodes(context) - code.trim().lowercase()
        sp(context).edit().putStringSet(KEY_INSTALLED_CODES, next).apply()
        if (selectedLanguage(context) == code.trim().lowercase()) {
            setSelectedLanguage(context, next.firstOrNull() ?: "auto")
        }
    }

    fun autoDetect(context: Context): Boolean = sp(context).getBoolean(KEY_AUTO_DETECT, true)
    fun setAutoDetect(context: Context, value: Boolean) {
        sp(context).edit().putBoolean(KEY_AUTO_DETECT, value).apply()
    }
}
