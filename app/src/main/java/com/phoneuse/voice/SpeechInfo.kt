package com.phoneuse.voice

import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Recognition metadata only. No transcript, audio, or persistent history. */
internal data class SpeechInfo(
    val engine: VoiceEngine,
    val requested: String,
    val connected: Boolean,
    val switching: Boolean,
    val detected: String? = null,
    val confidence: Int? = null,
    val error: VoiceError? = null,
) {
    val provider: String get() = when (engine) {
        is VoiceEngine.Service -> when (engine.packageName) {
            "com.google.android.googlequicksearchbox" -> "Google app"
            "com.google.android.tts" -> "Google Speech Services"
            else -> engine.packageName
        }
        VoiceEngine.OnDevice -> "Android on-device"
        VoiceEngine.Dialog -> "System dialog"
    }

    val mode: String get() = when {
        engine == VoiceEngine.OnDevice -> "Offline · on-device"
        connected -> "Phone online · provider decides"
        else -> "No verified internet · provider decides"
    }

    val badge: String get() {
        val name = when (engine) {
            VoiceEngine.OnDevice -> "Offline"
            VoiceEngine.Dialog -> "System"
            is VoiceEngine.Service -> when (engine.packageName) {
                "com.google.android.googlequicksearchbox" -> "Google"
                "com.google.android.tts" -> "Google STT"
                else -> "Android STT"
            }
        }
        val network = if (engine == VoiceEngine.OnDevice) "" else if (connected) " · Online" else " · No net"
        return "$name · $requested$network" + (detected?.let { " · Heard $it" } ?: "")
    }
}

internal fun speechLocale(tag: String): String = when (tag) {
    "en-IN" -> "English (India) · en-IN"
    "en-US" -> "English (US) · en-US"
    "en" -> "English · en (region unknown)"
    "hi-IN" -> "Hindi (India) · hi-IN"
    "bn-IN" -> "Bengali (India) · bn-IN"
    else -> Locale.forLanguageTag(tag).getDisplayName(Locale.ENGLISH).takeIf { it.isNotBlank() }
        ?.let { "$it · $tag" } ?: tag
}

internal fun switchLanguages(requested: String): ArrayList<String> {
    val english = if (requested == "en-US") "en-US" else "en-IN"
    return arrayListOf(english, "hi-IN", "bn-IN")
}

internal data class SpeechSnapshot(val active: SpeechInfo? = null, val last: SpeechInfo? = null) {
    fun badge(phase: String): String? = when (phase) {
        "Listening" -> active?.badge
        "Thinking", "Working" -> last?.takeIf { it.error == null }?.badge
        else -> null
    }
}

/** Main-thread callbacks. A late callback from another mic or a replaced provider must not win. */
internal class SpeechReports {
    private val state = MutableStateFlow(SpeechSnapshot())
    val snapshot = state.asStateFlow()
    private var owner: Any? = null

    fun begin(info: SpeechInfo): Any {
        val token = Any()
        owner = token
        state.value = state.value.copy(active = info)
        return token
    }

    fun language(token: Any?, tag: String?) {
        val active = state.value.active ?: return
        if (token !== owner || tag.isNullOrBlank() || tag.length > 48) return
        val locale = runCatching { Locale.Builder().setLanguageTag(tag).build() }.getOrNull() ?: return
        if (locale.language.isBlank()) return
        state.value = state.value.copy(active = active.copy(detected = locale.toLanguageTag()))
    }

    fun score(token: Any?, score: Float?) {
        val active = state.value.active ?: return
        if (token !== owner) return
        val valid = score?.takeIf { it in 0f..1f }?.let { (it * 100).roundToInt() }
        state.value = state.value.copy(active = active.copy(confidence = valid))
    }

    fun end(token: Any?, error: VoiceError? = null, cancelled: Boolean = false) {
        val active = state.value.active ?: return
        if (owner !== token) return
        owner = null
        val previous = state.value.last
        val keep = cancelled || (error == VoiceError.NO_MATCH && previous != null)
        state.value = SpeechSnapshot(last = if (keep) previous else active.copy(error = error))
    }

    companion object {
        val shared = SpeechReports()
        const val DEVICE_ONLY = "recognitionDeviceOnly"
    }
}
