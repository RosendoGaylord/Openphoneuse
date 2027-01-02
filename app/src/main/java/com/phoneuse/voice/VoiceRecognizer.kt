package com.phoneuse.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.phoneuse.app.SettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Runs Android's SpeechRecognizer without the system dialog and exposes what the mic UI draws as [state].
 * The recognised text goes to [onText] once per session. Main thread only; call [destroy] when the UI goes.
 */
class VoiceRecognizer(
    private val context: Context,
    private val onText: (String) -> Unit,
    private val onPartial: (String) -> Unit,
    private val onInterrupted: (String) -> Unit,
    private val onAudioActivity: () -> Unit,
) {
    private val _state = MutableStateFlow(VoiceState())
    val state: StateFlow<VoiceState> = _state.asStateFlow()

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var recognizerEngine: VoiceEngine? = null

    /** The session in flight, or the last one. It keeps the mic open across the service's own endings. */
    private var dictation: DictationSession? = null

    /** Bumped by every start and cancel, so callbacks from an older session are ignored. */
    private var session = 0
    private var adaptiveCommand = false
    private var report: Any? = null
    private var usingTinyAsr = false

    /** Which recognizer this device offers; [VoiceEngine.Dialog] means the caller shows the system dialog. */
    val engine: VoiceEngine get() = engines().first()

    /**
     * Opens the mic. It waits [waitSeconds] for the first words and [pauseSeconds] after the last ones, however
     * early the recognition service ends an utterance. A screen that sends what it hears without a tap passes
     * [SERVICE_PAUSE]: it then ends when the service does, a second or two after the last word.
     */
    fun start(
        languageTag: String,
        waitSeconds: Int = SettingsStore.DEFAULT_DICTATION_WAIT_SECONDS,
        pauseSeconds: Int = waitSeconds,
    ) {
        val deadlineMs = SystemClock.uptimeMillis() + DictationFlow.MAX_SESSION_MS
        begin(VoiceStart(languageTag, waitSeconds, pauseSeconds, deadlineMs))
    }

    internal fun startCommand(tag: String, waitSeconds: Int, pauseSeconds: Int) {
        val deadline = SystemClock.uptimeMillis() + DictationFlow.MAX_SESSION_MS
        begin(VoiceStart(tag, waitSeconds, pauseSeconds, deadline, adaptive = true))
    }

    internal fun listenLocally(tag: String) {
        val deadline = SystemClock.uptimeMillis() + DictationFlow.MAX_SESSION_MS
        // A partial wake name or interruption must never become a command on timeout.
        begin(VoiceStart(tag, 12, SERVICE_PAUSE, deadline, adaptive = true, monitor = true), listOf(VoiceEngine.OnDevice))
    }

    private fun begin(start: VoiceStart, choices: List<VoiceEngine> = engines()) {
        val engine = choices.first()
        val id = ++session
        main.removeCallbacksAndMessages(null)
        dictation?.close()
        adaptiveCommand = start.adaptive
        emit(VoiceEvent.Start)
        val offline = engine == VoiceEngine.OnDevice
        if (offline && !start.monitor && com.phoneuse.tinyasr.TinyAsrEngine.canHandleOffline(context, start.languageTag)) {
            usingTinyAsr = true
            com.phoneuse.tinyasr.TinyAsrEngine.startListening(
                context = context,
                preferredLangTag = start.languageTag,
                onPartial = { txt ->
                    main.post {
                        if (id != session) return@post
                        onAudioActivity()
                        emit(VoiceEvent.Partial(txt))
                        onPartial(txt)
                    }
                },
                onFinal = { txt ->
                    main.post {
                        if (id != session) return@post
                        usingTinyAsr = false
                        if (txt.isBlank()) emit(VoiceEvent.Failed(VoiceError.NO_MATCH))
                        else {
                            emit(VoiceEvent.Final(listOf(txt)))
                            onText(txt)
                        }
                    }
                },
                onError = {
                    main.post {
                        if (id != session) return@post
                        usingTinyAsr = false
                        // Graceful fallback to Android On-Device SpeechRecognizer.
                        if (choices.size > 1) begin(start, choices.drop(1))
                        else emit(VoiceEvent.Failed(VoiceError.UNAVAILABLE))
                    }
                },
            )
            return
        }
        usingTinyAsr = false
        val switching = Build.VERSION.SDK_INT >= 34 && !offline && start.adaptive &&
            context.getSharedPreferences("voice_options", Context.MODE_PRIVATE).getBoolean("autoLanguage", false)
        SpeechReports.shared.end(report, cancelled = true)
        report = if (start.monitor) null else SpeechReports.shared.begin(
            SpeechInfo(engine, start.languageTag, online(), switching),
        )
        val r = recognizerFor(engine) ?: run {
            if (choices.size > 1) begin(start, choices.drop(1))
            else emit(VoiceEvent.Failed(VoiceError.UNAVAILABLE))
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, start.languageTag)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, start.languageTag)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, offline)
        if (Build.VERSION.SDK_INT >= 34 && !start.monitor) {
            intent.putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
        }
        if (Build.VERSION.SDK_INT >= 34 && switching) {
            val languages = switchLanguages(start.languageTag)
            intent.putStringArrayListExtra(RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES, languages)
                .putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH, RecognizerIntent.LANGUAGE_SWITCH_BALANCED)
                .putStringArrayListExtra(RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES, languages)
        }
        // A draft input asks the service to listen on through pauses. No other request carries a length or a
        // silence extra: without a segmented session they put Google's service into a mode whose final is empty.
        val segmented = asksForSegments(Build.VERSION.SDK_INT, start.pauseSeconds, engine)
        if (segmented) intent.withSegmentedSession()
        // A start that fails is reported through the listener, like any other recognizer error.
        val listener = Listener(id, start, choices)
        val started = DictationSession(r, intent, start, segmented, listener, report)
        // A bound provider can hang without ever opening the mic.
        main.postDelayed({
            if (id == session && _state.value.phase == VoicePhase.STARTING && _state.value.partial.isBlank()) {
                listener.onError(SpeechRecognizer.ERROR_NETWORK_TIMEOUT)
            }
        }, 5_000L)
        dictation = started
        started.listen()
    }

    /** Done: stop listening and keep what was said (the final text follows shortly). */
    fun stop() {
        if (!_state.value.listening) return
        emit(VoiceEvent.EndOfSpeech)
        awaitFinal()
        if (usingTinyAsr) {
            com.phoneuse.tinyasr.TinyAsrEngine.stop()
            return
        }
        dictation?.stop()
    }

    /** Some engines never return a final. Recover their last words if they stop responding. */
    private fun awaitFinal() {
        val id = session
        main.removeCallbacksAndMessages(null)
        main.postDelayed({
            if (id == session && _state.value.phase == VoicePhase.PROCESSING) {
                finish(emptyList(), timedOut = true)
            }
        }, FINAL_WAIT_MS)
    }

    /** Cancel: drop what was heard. */
    fun cancel() {
        session++
        main.removeCallbacksAndMessages(null)
        if (usingTinyAsr) {
            usingTinyAsr = false
            com.phoneuse.tinyasr.TinyAsrEngine.cancel()
        }
        dictation?.close()
        emit(VoiceEvent.Reset)
    }

    /** An external UI change ends recording but keeps any words already shown. */
    fun interrupt() {
        val heard = _state.value.partial
        cancel()
        if (heard.isNotBlank()) onInterrupted(heard)
    }

    /** Shows [error] inline without running the recognizer (permission denied, no dialog either). */
    fun fail(error: VoiceError) {
        emit(VoiceEvent.Start)
        emit(VoiceEvent.Failed(error))
    }

    /** Clears an error message once it has been shown. */
    fun clearError() {
        if (_state.value.phase == VoicePhase.ERROR) emit(VoiceEvent.Reset)
    }

    fun destroy() {
        interrupt()
        releaseRecognizer()
    }

    private fun releaseRecognizer() {
        dictation?.close()
        dictation = null
        recognizer?.let { runCatching { it.destroy() } }
        recognizer = null
    }

    private fun recognizerFor(engine: VoiceEngine): SpeechRecognizer? {
        recognizer?.let { if (recognizerEngine == engine) return it }
        releaseRecognizer()
        recognizer = try {
            when (engine) {
                is VoiceEngine.Service -> SpeechRecognizer.createSpeechRecognizer(context, ComponentName(engine.packageName, engine.className))
                VoiceEngine.OnDevice -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) SpeechRecognizer.createOnDeviceSpeechRecognizer(context) else null
                VoiceEngine.Dialog -> null
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "speech recognizer could not be created", e)
            null
        }
        recognizerEngine = engine
        return recognizer
    }

    private fun finish(results: List<String>, timedOut: Boolean = false) {
        // Never execute a preview on a provider timeout or an unfinished conjunction.
        if (adaptiveCommand && (timedOut || results.none { it.isNotBlank() } ||
                unfinishedCommand(results.firstOrNull().orEmpty()))) {
            val draft = finalText(_state.value, results)
            session++
            main.removeCallbacksAndMessages(null)
            dictation?.close()
            if (timedOut) releaseRecognizer()
            emit(VoiceEvent.Failed(VoiceError.NO_MATCH))
            if (draft != null) onInterrupted(draft)
            return
        }
        val text = finalText(_state.value, results)
        session++
        main.removeCallbacksAndMessages(null)
        // A provider that never sent a terminal callback may still own the mic. Give a retry a new listener and service session.
        if (timedOut) releaseRecognizer()
        if (text == null) {
            emit(VoiceEvent.Failed(VoiceError.NO_MATCH))
        } else {
            emit(VoiceEvent.Final(results))
            onText(text)
        }
    }

    private fun emit(event: VoiceEvent) {
        when (event) {
            is VoiceEvent.Final -> SpeechReports.shared.end(report)
            is VoiceEvent.Failed -> SpeechReports.shared.end(report, error = event.error)
            VoiceEvent.Reset -> SpeechReports.shared.end(report, cancelled = true)
            else -> Unit
        }
        _state.value = _state.value.reduce(event)
    }

    private inner class Listener(private val id: Int, private val start: VoiceStart, private val choices: List<VoiceEngine>) : RecognitionListener {
        private var nextAudioReport = 0L

        private fun reportAudioActivity() {
            val now = SystemClock.elapsedRealtime()
            if (now >= nextAudioReport) {
                nextAudioReport = now + AUDIO_REPORT_INTERVAL_MS
                onAudioActivity()
            }
        }

        private fun current(block: () -> Unit) {
            if (id == session) block()
        }

        override fun onReadyForSpeech(params: Bundle?) = current { emit(VoiceEvent.Ready) }
        override fun onBeginningOfSpeech() = current {
            emit(VoiceEvent.Ready)
            reportAudioActivity()
        }
        override fun onRmsChanged(rmsdB: Float) = current {
            emit(VoiceEvent.Rms(rmsdB))
            if (_state.value.listening && rmsdB >= 2f) reportAudioActivity()
        }
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = current {
            if (_state.value.listening) {
                emit(VoiceEvent.EndOfSpeech)
                awaitFinal()
            }
        }
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onPartialResults(partialResults: Bundle?) = current {
            val previous = _state.value.partial
            texts(partialResults).firstOrNull()?.let { emit(VoiceEvent.Partial(it)) }
            val heard = _state.value.partial
            if (heard != previous && heard.isNotBlank()) onPartial(heard)
        }

        override fun onResults(results: Bundle?) = current { finish(texts(results)) }

        override fun onError(error: Int) = current {
            val retry = start.reconnectAfter(error, _state.value)
            // A manual stop that ends in "no match" still has whatever was heard.
            if (!start.adaptive && _state.value.partial.isNotBlank() && voiceErrorOf(error) == VoiceError.NO_MATCH) {
                finish(emptyList())
            } else if (retry != null) {
                // Destroying another recognizer of this app (the assistant's voice sheet has its own) can shut the
                // speech service down under this one. A kept recognizer then fails every start until it is made anew.
                releaseRecognizer()
                begin(retry, choices)
            } else if (choices.size > 1 && _state.value.listening && _state.value.partial.isBlank() &&
                voiceErrorOf(error) in listOf(VoiceError.NETWORK, VoiceError.LANGUAGE, VoiceError.UNAVAILABLE)
            ) {
                releaseRecognizer()
                begin(start, choices.drop(1))
            } else {
                val heard = _state.value.partial
                session++
                main.removeCallbacksAndMessages(null)
                releaseRecognizer()
                emit(VoiceEvent.Failed(voiceErrorOf(error)))
                if (heard.isNotBlank()) onInterrupted(heard)
            }
        }

        private fun texts(bundle: Bundle?): List<String> =
            bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
    }

    // Recompute for every new request. Fallback is confined to this utterance.
    private fun online(): Boolean = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
            val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return@runCatching false)
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }.getOrDefault(false)

    private fun engines(): List<VoiceEngine> {
        if (context.getSharedPreferences("voice_options", Context.MODE_PRIVATE)
                .getBoolean(SpeechReports.DEVICE_ONLY, false)) return listOf(VoiceEngine.OnDevice)
        val online = online()
        val local = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)
        if (!online && local) return listOf(VoiceEngine.OnDevice)
        val services = servicesOf(context)
        val primary = pickVoiceEngine(services, context.packageName, local)
        return buildList<VoiceEngine> {
            add(primary)
            if (online && primary is VoiceEngine.Service) {
                for (pkg in PREFERRED_RECOGNIZERS) {
                    if (pkg == primary.packageName) continue
                    services.firstOrNull { it.first == pkg }?.let { add(VoiceEngine.Service(pkg, it.second)) }
                }
                if (local) add(VoiceEngine.OnDevice)
            }
        }
    }

    companion object {
        private const val TAG = "VoiceRecognizer"
        private const val AUDIO_REPORT_INTERVAL_MS = 10_000L

        /** How long to wait after speech ends before using the latest partial. */
        const val FINAL_WAIT_MS = 4_000L

        /** A pause of zero seconds: the recognition service decides when the speaker has finished. */
        const val SERVICE_PAUSE = 0

        private fun servicesOf(context: Context): List<Pair<String, String>> = runCatching {
                context.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
                    .mapNotNull { it.serviceInfo?.let { s -> s.packageName to s.name } }
            }.getOrDefault(emptyList())

        fun detectEngine(context: Context): VoiceEngine {
            val services = servicesOf(context)
            val onDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)
            return pickVoiceEngine(services, context.packageName, onDevice)
        }
    }
}
