package com.phoneuse.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.phoneuse.voice.KokoroPack
import com.phoneuse.voice.KokoroPolicy
import com.phoneuse.voice.KokoroSpeech
import com.phoneuse.voice.MithiPack
import com.phoneuse.voice.MithiPolicy
import com.phoneuse.voice.MithiSpeech
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * "소리 내어 읽기": replies read with the system text-to-speech, one at a time (a new one replaces the last).
 * The engine starts on first use; text asked for before it is ready is spoken once it is.
 */
object ReadAloud {
    private const val TAG = "ReadAloud"
    private const val UTTERANCE = "phoneuse-reply"

    private var tts: TextToSpeech? = null
    private var rate = 1f
    private var pitch = 1f
    private var ready = false
    private var pending: Pair<String, Locale>? = null

    /** Each reading's chunks share a number; only the last chunk's end clears [speaking]. */
    private var reading = 0
    private var request = 0L

    @Volatile
    private var lastChunk: String? = null

    private val _speaking = MutableStateFlow(false)

    /** True while a reply is being read; the chat's menu offers "읽기 멈추기" then. */
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    /** Reads [text] (Markdown marks dropped) in [language] (a BCP-47 tag; null = the device language). */
    @Synchronized
    fun speak(context: Context, text: String, language: String? = null) {
        start(context, text, language, null)
    }

    @Synchronized
    fun previewNatural(context: Context, voice: Int) {
        start(context, "Hello, I'm Luimas. This is how your new natural voice sounds. How can I help you today?", "en-US", voice)
    }

    @Synchronized
    fun previewMithi(context: Context, voice: String, language: String) {
        val sample = MithiPolicy.languages.firstOrNull { it.code == language } ?: return
        start(context, sample.sample, language, null, voice)
    }

    private fun start(context: Context, text: String, language: String?, preview: Int?, mithiPreview: String? = null) {
        val app = context.applicationContext
        val options = context.getSharedPreferences("voice_options", Context.MODE_PRIVATE)
        rate = options.getFloat("rate", 1f)
        pitch = options.getFloat("pitch", 1f)
        val plain = plain(text)
        if (plain.isBlank()) return
        stop()
        val id = ++request
        val locale = language?.let { Locale.forLanguageTag(it) } ?: Locale.getDefault()
        _speaking.value = true
        val voice = preview ?: KokoroPack.selected(app)
        val mithiVoice = mithiPreview ?: MithiPack.selected(app)?.takeIf { MithiPack.engineVerified(app) }
        val detected = MithiPolicy.language(plain, locale)
        val useMithi = mithiPreview != null || (preview == null && mithiVoice != null && detected != null &&
            (detected != "en" || voice == KokoroPolicy.SYSTEM || !KokoroPack.ready(app)))
        val isPreview = preview != null || mithiPreview != null
        val fallbackLocale = if (detected != null) Locale.forLanguageTag(detected) else locale
        fun completed(result: KokoroSpeech.Result) {
                Handler(Looper.getMainLooper()).post {
                    synchronized(ReadAloud) {
                        if (request == id) {
                            if (result == KokoroSpeech.Result.FALLBACK && !isPreview) {
                                speakSystem(app, plain, fallbackLocale)
                            } else {
                                _speaking.value = false
                                if (isPreview && result != KokoroSpeech.Result.DONE) {
                                    Toast.makeText(app, if (mithiPreview != null) "Mithi preview failed. See the engine status in Voice Studio." else "Natural voice is unavailable. Try reinstalling the voice pack.", Toast.LENGTH_LONG).show()
                                }
                            }
                            if (KokoroPack.selected(app) == KokoroPolicy.SYSTEM) KokoroSpeech.unload()
                        }
                    }
                }
        }
        if (useMithi && mithiVoice != null && detected != null &&
            MithiSpeech.speak(app, plain, detected, mithiVoice, rate, mithiPreview != null, ::completed)) return
        if (mithiPreview == null &&
            KokoroSpeech.speak(app, plain, if (detected == "en" && mithiVoice != null) Locale.US else locale,
                voice, rate, ::completed)) return
        if (isPreview) {
            _speaking.value = false
            Toast.makeText(app, "Download the natural voice pack first.", Toast.LENGTH_SHORT).show()
            return
        }
        speakSystem(app, plain, fallbackLocale)
    }

    private fun speakSystem(context: Context, plain: String, locale: Locale) {
        val engine = tts
        if (engine == null) {
            pending = plain to locale
            tts = TextToSpeech(context.applicationContext) { status -> onInit(status) }
            return
        }
        if (!ready) {
            pending = plain to locale
            return
        }
        say(engine, plain, locale)
    }

    @Synchronized
    fun stop() {
        request++
        KokoroSpeech.stop()
        MithiSpeech.stop()
        pending = null
        lastChunk = null
        tts?.stop()
        _speaking.value = false
    }

    @Synchronized
    private fun onInit(status: Int) {
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS) {
            Log.w(TAG, "text-to-speech unavailable ($status)")
            if (pending != null) _speaking.value = false
            ready = false
            engine.shutdown()
            tts = null
            pending = null
            return
        }
        ready = true
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId != null && utteranceId == lastChunk) _speaking.value = true
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId != null && utteranceId == lastChunk) _speaking.value = false
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId != null && utteranceId == lastChunk) _speaking.value = false
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId != null && utteranceId == lastChunk) _speaking.value = false
            }
        })
        pending?.let { (text, locale) -> say(engine, text, locale) }
        pending = null
    }

    private fun say(engine: TextToSpeech, text: String, locale: Locale) {
        if (engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) engine.language = locale
        engine.setSpeechRate(rate)
        engine.setPitch(pitch)
        // Long answers go in pieces the engine accepts; the first flushes whatever was being read.
        val max = TextToSpeech.getMaxSpeechInputLength() - 1
        val parts = text.chunked(max)
        val id = ++reading
        lastChunk = "$UTTERANCE-$id-${parts.lastIndex}"
        parts.forEachIndexed { i, part ->
            val result = engine.speak(part, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "$UTTERANCE-$id-$i")
            if (result == TextToSpeech.ERROR) {
                stop()
                return
            }
        }
    }

    /** The reply as it should sound: no Markdown marks, links read by their text. */
    fun plain(markdown: String): String =
        markdown
            .replace(Regex("""```[\s\S]*?```"""), " ")
            .replace(Regex("""!?\[([^\]]*)]\((?:[^()]|\([^()]*\))*\)"""), "$1")
            .replace(Regex("""(?m)^\s{0,3}(#{1,6}\s+|>\s?|[-*+]\s+|\d+\.\s+)"""), "")
            .replace(Regex("""[*_`~|]"""), "")
            .replace(Regex("""[ \t]+"""), " ")
            .trim()
}
