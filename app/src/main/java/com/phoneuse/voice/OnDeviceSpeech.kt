package com.phoneuse.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Called only from the open settings dialog on the main thread. Never opens the mic or downloads packs. */
internal suspend fun checkVoicePack(context: Context, tag: String): String {
    val unknown = "The provider did not report pack availability."
    if (Build.VERSION.SDK_INT < 31) return "On-device speech requires Android 12 or later."
    return try {
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) return "No on-device recognizer available."
        if (Build.VERSION.SDK_INT < 33) return unknown
        val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        try {
            val result = CompletableDeferred<String>()
            val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            recognizer.checkRecognitionSupport(request, context.mainExecutor, object : RecognitionSupportCallback {
                override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                    val support = recognitionSupport
                    fun List<String>.hasTag() = any { it.equals(tag, ignoreCase = true) }
                    result.complete(when {
                        support.installedOnDeviceLanguages.hasTag() -> "Ready on this device"
                        support.pendingOnDeviceLanguages.hasTag() -> "Download pending"
                        support.supportedOnDeviceLanguages.hasTag() -> "Not installed. Download the pack in your speech provider’s settings."
                        else -> "This provider did not confirm support for $tag."
                    })
                }
                override fun onError(error: Int) {
                    result.complete(when (error) {
                        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "Not supported on this device"
                        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Language pack unavailable"
                        else -> unknown
                    })
                }
            })
            withTimeoutOrNull(3500L) { result.await() } ?: unknown
        } finally {
            runCatching { recognizer.destroy() }
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: RuntimeException) {
        unknown
    }
}
