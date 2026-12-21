package com.phoneuse.voice

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Runs the pinned Mithi browser inference locally, in a private WebView worker.
 * No JavaScript interface, remote page, microphone, or network-backed synthesis is exposed.
 * Android owns playback and cancellation, so normal voice-service behavior is preserved.
 */
internal object MithiSpeech {
    private const val RATE = 24000
    private val handler = Handler(Looper.getMainLooper())
    private val audioWorker = Executors.newSingleThreadExecutor()
    private val generation = AtomicLong()
    private var web: WebView? = null
    private var assets: MithiLocalAssets? = null
    private var port: WebMessagePort? = null
    private var hostReady = false
    private val _status = MutableStateFlow("")
    val status = _status.asStateFlow()
    private var stage = "Starting WebView"
    private var muted = false
    private val _actualThreads = MutableStateFlow(0)
    val actualThreads = _actualThreads.asStateFlow()
    @Volatile private var active: Reading? = null
    private val idleRelease = Runnable { if (active == null) destroy() }
    private val timeout = Runnable { active?.let { fail(it, "timed out") } }

    private class Reading(
        val id: Long, val text: String, val lang: String, val voice: String, val threads: Int,
        val speed: Float, val context: Context, val preview: Boolean, val complete: (KokoroSpeech.Result) -> Unit,
    ) {
        val queue = LinkedBlockingQueue<ByteArray>(512)
        @Volatile var cancelled = false
        @Volatile var frames = 0L
        var started = false // main thread
        private val lock = Any()
        private var track: AudioTrack? = null

        fun attach(player: AudioTrack): Boolean = synchronized(lock) {
            if (cancelled) false else {
                track = player
                player.play()
                true
            }
        }
        fun cancel() {
            cancelled = true
            queue.clear()
            queue.offer(ByteArray(0))
            synchronized(lock) {
                track?.let { runCatching { it.pause() }; runCatching { it.flush() } }
            }
        }
        fun release(player: AudioTrack) = synchronized(lock) {
            if (track === player) track = null
            runCatching { player.release() }
        }
    }

    fun speak(context: Context, text: String, lang: String, voice: String, speed: Float,
              preview: Boolean, complete: (KokoroSpeech.Result) -> Unit): Boolean {
        if (MithiPolicy.languages.none { it.code == lang } || MithiPolicy.voices.none { it.first == voice } ||
            !MithiPack.ready(context)) return false
        val app = context.applicationContext
        val id = generation.incrementAndGet()
        val request = Reading(id, text, lang, voice, MithiPack.threads(app), speed.coerceIn(.5f, 2f), app, preview, complete)
        handler.post {
            if (id != generation.get()) return@post
            active?.cancel()
            runCatching { send(JSONObject().put("type", "stop")) }
            active = request
            muted = app.getSystemService(android.media.AudioManager::class.java)?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) == 0
            stage = "Starting WebView"
            _status.value = if (muted) "Media volume is zero. Turn it up to hear the sample." else "Starting offline voice…"
            handler.removeCallbacks(idleRelease)
            armTimeout(if (preview) 25_000L else 10_000L)
            try {
                if (web == null) open(app)
                if (hostReady) begin(request)
            } catch (_: Exception) {
                fail(request)
            } catch (_: LinkageError) {
                fail(request)
            }
        }
        return true
    }

    fun stop() {
        val id = generation.incrementAndGet()
        active?.cancel()
        handler.post {
            if (generation.get() != id) return@post
            if (active != null) _status.value = "Stopped"
            active = null
            handler.removeCallbacks(timeout)
            runCatching { send(JSONObject().put("type", "stop")) }
            scheduleRelease()
        }
    }

    fun unload() {
        generation.incrementAndGet()
        active?.cancel()
        handler.post { destroy() }
    }

    fun unloadAndWait() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            unload()
            return
        }
        generation.incrementAndGet()
        active?.cancel()
        val done = CountDownLatch(1)
        handler.post {
            try { destroy() } finally { done.countDown() }
        }
        check(done.await(10, TimeUnit.SECONDS)) { "Voice renderer did not stop." }
    }

    private fun scheduleRelease() {
        handler.removeCallbacks(idleRelease)
        handler.postDelayed(idleRelease, 120_000L)
    }
    private fun armTimeout(ms: Long) {
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, ms)
    }

    private fun destroy() {
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(idleRelease)
        active?.cancel()
        active = null
        runCatching { port?.close() }
        port = null
        hostReady = false
        _actualThreads.value = 0
        val old = web
        web = null
        old?.let {
            runCatching { it.stopLoading() }
            runCatching { it.destroy() }
        }
        assets?.close()
        assets = null
    }

    private fun begin(request: Reading) {
        if (active !== request || request.id != generation.get()) return
        stage = if (_actualThreads.value == 0) "Loading voice pack" else "Generating speech"
        if (!muted) _status.value = "$stage…"
        armTimeout(if (request.preview) 60_000L else 12_000L)
        send(JSONObject().put("type", "synth").put("id", request.id).put("text", request.text)
            .put("lang", request.lang).put("voice", request.voice).put("threads", request.threads)
            .put("speed", request.speed.toDouble()))
    }

    private fun send(message: JSONObject) {
        port?.postMessage(WebMessage(message.toString()))
    }

    private fun fail(request: Reading, reason: String? = null) {
        if (active !== request) return
        MithiPack.markVerified(request.context, false)
        _status.value = "$stage failed" + (reason?.let { ": $it" } ?: "") + ". Tap Preview to retry."
        val result = if (request.frames == 0L) KokoroSpeech.Result.FALLBACK else KokoroSpeech.Result.FAILED
        destroy()
        if (generation.get() == request.id) request.complete(result)
    }

    private fun finish(request: Reading, result: KokoroSpeech.Result) {
        if (active !== request) return
        MithiPack.markVerified(request.context, true)
        _status.value = if (muted) "Engine ready · Media volume was zero." else "Engine ready · Playback finished"
        active = null
        handler.removeCallbacks(timeout)
        scheduleRelease()
        if (generation.get() == request.id) request.complete(result)
    }

    private fun message(raw: String) {
        try {
            val m = JSONObject(raw)
            when (m.optString("type")) {
                "host-ready" -> {
                    hostReady = true
                    active?.let { begin(it) }
                }
                "loading" -> if (active != null && !muted) {
                    stage = m.optString("stage", "Loading voice pack").take(80)
                    _status.value = "$stage…"
                }
                "ready" -> {
                    _actualThreads.value = m.optInt("threads", 0)
                    stage = "Generating speech"
                    active?.let { armTimeout(if (it.preview) 45_000L else 12_000L) }
                    if (active != null && !muted) _status.value = "Generating speech…"
                }
                "pcm" -> {
                    val request = active ?: return
                    if (m.optLong("id") != request.id || request.id != generation.get() || request.cancelled) return
                    val value = m.getString("data")
                    check(value.length <= 45000)
                    val bytes = Base64.decode(value, Base64.DEFAULT)
                    check(bytes.isNotEmpty() && bytes.size <= 32768 && bytes.size % 2 == 0)
                    if (!request.started) {
                        stage = "Audio playback"
                        request.started = true
                        audioWorker.execute { play(request) }
                    }
                    check(request.queue.offer(bytes)) { "Audio buffer full" }
                    armTimeout(45_000L)
                }
                "done" -> {
                    val request = active ?: return
                    if (m.optLong("id") != request.id || request.id != generation.get()) return
                    if (!request.started) fail(request)
                    else {
                        check(request.queue.offer(ByteArray(0)))
                        handler.removeCallbacks(timeout)
                    }
                }
                "error" -> active?.let {
                    if (!m.has("id") || m.isNull("id") || m.optLong("id") == it.id) {
                        // Only initialization errors may include a diagnostic; synthesis errors can contain reply text.
                        val diagnostic = m.optString("reason").takeIf { !it.isNullOrBlank() && stage != "Generating speech" && stage != "Audio playback" }
                        fail(it, diagnostic?.replace(Regex("[\\r\\n]+"), " ")?.take(180))
                    }
                }
            }
        } catch (_: Exception) {
            active?.let { fail(it) }
        }
    }

    private fun play(request: Reading) {
        var player: AudioTrack? = null
        var result = KokoroSpeech.Result.FALLBACK
        try {
            if (request.cancelled) return
            val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(min > 0)
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(min, RATE / 2))
                .setTransferMode(AudioTrack.MODE_STREAM).build()
            player = track
            check(track.state == AudioTrack.STATE_INITIALIZED)
            if (!request.attach(track)) return
            while (!request.cancelled) {
                val bytes = request.queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (bytes.isEmpty()) break
                var offset = 0
                var lastProgress = System.nanoTime()
                while (offset < bytes.size && !request.cancelled) {
                    val n = track.write(bytes, offset, bytes.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                    check(n >= 0 && n % 2 == 0)
                    if (n > 0) {
                        offset += n
                        if (request.frames == 0L && !muted && generation.get() == request.id) _status.value = "Playing · " + request.voice.replaceFirstChar { it.uppercase() }
                        request.frames += n / 2
                        lastProgress = System.nanoTime()
                    } else {
                        check(System.nanoTime() - lastProgress < 5_000_000_000L)
                        Thread.sleep(8)
                    }
                }
            }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!request.cancelled && (track.playbackHeadPosition.toLong() and 0xffffffffL) < request.frames &&
                System.nanoTime() < deadline) Thread.sleep(15)
            check(request.cancelled || (track.playbackHeadPosition.toLong() and 0xffffffffL) >= request.frames)
            result = if (request.frames > 0) KokoroSpeech.Result.DONE else KokoroSpeech.Result.FALLBACK
        } catch (_: Exception) {
            result = if (request.frames > 0) KokoroSpeech.Result.FAILED else KokoroSpeech.Result.FALLBACK
        } finally {
            player?.let { request.release(it) }
            if (!request.cancelled) handler.post {
                if (result == KokoroSpeech.Result.DONE) finish(request, result) else fail(request)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun open(context: Context) {
        val local = MithiLocalAssets(context)
        assets = local
        val view = WebView(context)
        web = view
        view.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            domStorageEnabled = false
            cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                if (request.method == "GET" && local.permits(request.url)) null else errorResponse()

            override fun onPageFinished(view: WebView, url: String) {
                if (web !== view || url != local.page || port != null) return
                try {
                    val channels = view.createWebMessageChannel()
                    val channel = channels[0]
                    port = channel
                    channel.setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                        override fun onMessage(port: WebMessagePort, message: WebMessage) {
                            if (web === view) message.data?.let { MithiSpeech.message(it) }
                        }
                    })
                    view.postWebMessage(WebMessage("luimas-voice", arrayOf(channels[1])), Uri.parse(local.origin))
                } catch (_: Exception) {
                    active?.let { fail(it) }
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                if (web === view && request.isForMainFrame) active?.let { fail(it) }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (web === view) {
                    val request = active
                    if (request != null) fail(request) else destroy()
                }
                return true
            }
        }
        view.onResume()
        view.loadUrl(local.page)
    }

    private fun errorResponse() = WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
        mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))
}
