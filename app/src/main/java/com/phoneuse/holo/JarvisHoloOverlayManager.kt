package com.phoneuse.holo

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.phoneuse.app.ReadAloud
import com.phoneuse.knowledge.VisualBrief
import com.phoneuse.livevoice.AetherCoreOverlayWebView
import com.phoneuse.livevoice.HomeGeminiLiveSession
import com.phoneuse.livevoice.LiveOrbState
import com.phoneuse.livevoice.LiveVoicePrefs
import com.phoneuse.overlay.FloatingCompanionManager
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.sin

/**
 * Displays a **translucent frosted-glass** WebView HUD over any app using `TYPE_ACCESSIBILITY_OVERLAY`,
 * crowned at the **top-middle** by a live, reactive **Aether Core WebGL2 orb** (Ember / Prism).
 *
 * - Renders ALL bullet points with smooth vertical scrolling (zero cutoff).
 * - Automatically reads the full brief aloud (unless an active Gemini Live call is speaking).
 * - Crown core pulses vividly in real time while reading/speaking aloud.
 * - Includes **Read All / Stop** + **Close HUD** buttons.
 */
object JarvisHoloOverlayManager {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var container: FrameLayout? = null
    private var hudWebView: WebView? = null
    private var crownCore: AetherCoreOverlayWebView? = null
    private var windowManager: WindowManager? = null
    private var speakJob: Job? = null
    private var configJob: Job? = null
    private var currentNarration: String = ""
    private var hudPageReady = false

    val isVisible: Boolean
        get() = container != null

    fun showLesson(lesson: VisualLesson, autoRead: Boolean = false): Boolean {
        val svc = PhoneUseAccessibilityService.instance ?: return false
        VisualLessonState.show(lesson)
        LiveVoicePrefs.syncCoreConfig(svc)
        val preset = LiveVoicePrefs.coreConfigFlow.value.spectralPreset
        currentNarration = lesson.spokenLine()
        val ok = showHtml(HoloHudTemplate.buildLessonDocument(lesson, preset))
        if (ok && autoRead && !HomeGeminiLiveSession.isActiveState(HomeGeminiLiveSession.state.value)) {
            ReadAloud.speak(svc, currentNarration)
        }
        return ok
    }

    fun showBrief(
        brief: VisualBrief,
        autoRead: Boolean = !HomeGeminiLiveSession.isActiveState(HomeGeminiLiveSession.state.value),
    ): Boolean {
        val svc = PhoneUseAccessibilityService.instance ?: return false
        LiveVoicePrefs.syncCoreConfig(svc)
        val preset = LiveVoicePrefs.coreConfigFlow.value.spectralPreset
        val label = brief.platforms.take(2).joinToString(" · ")
        currentNarration = buildString {
            append(brief.title.trim())
            if (brief.subtitle.isNotBlank()) append(". ").append(brief.subtitle.trim())
            for (b in brief.bullets) {
                val line = b.trim()
                if (line.isNotEmpty()) append(". ").append(line)
            }
        }
        val ok = showHtml(
            HoloHudTemplate.buildBriefDocument(
                title = brief.title,
                subtitle = brief.subtitle,
                bullets = brief.bullets,
                sourceLabel = label,
                spectralPreset = preset,
            ),
        )
        if (ok && autoRead && currentNarration.isNotBlank()) {
            ReadAloud.speak(svc, currentNarration)
        }
        return ok
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun showHtml(html: String): Boolean {
        val svc = PhoneUseAccessibilityService.instance ?: return false
        main.post {
            runCatching {
                LiveVoicePrefs.syncCoreConfig(svc)
                val cfg = LiveVoicePrefs.coreConfigFlow.value
                val model = AetherCoreOverlayWebView.overlayModel(cfg, LiveVoicePrefs(svc).companionId)

                val wv = hudWebView ?: run {
                    FloatingCompanionManager.setSuppressed(true)
                    val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    val density = svc.resources.displayMetrics.density
                    val screenH = wm.currentWindowMetrics.bounds.height()
                    val overlayH = minOf((430f * density).toInt(), (screenH * 0.64f).toInt())

                    val root = FrameLayout(svc)
                    val hud = createHudWebView(svc)
                    root.addView(
                        hud,
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT,
                        ),
                    )

                    // Centered reactive Aether Core hovering at the top-middle ("head/crown") of the HUD box!
                    val orbSizePx = (92f * density).toInt()
                    val core = AetherCoreOverlayWebView(svc, model, cfg)
                    val orbLp = FrameLayout.LayoutParams(orbSizePx, orbSizePx).apply {
                        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    }
                    root.addView(core.webView, orbLp)

                    val params = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        overlayH,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT,
                    ).apply {
                        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                        y = (38f * density).toInt()
                    }
                    wm.addView(root, params)
                    container = root
                    hudWebView = hud
                    crownCore = core
                    windowManager = wm
                    startReactiveSync(svc, core)
                    hud
                }
                hudPageReady = false
                wv.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
            }.onFailure { e ->
                android.util.Log.e("JarvisHoloOverlay", "Holo HUD overlay failed: ${e.message}", e)
            }
        }
        return true
    }

    private fun startReactiveSync(svc: Context, core: AetherCoreOverlayWebView) {
        configJob?.cancel()
        configJob = scope.launch {
            LiveVoicePrefs.coreConfigFlow.collectLatest { cfg ->
                val model = AetherCoreOverlayWebView.overlayModel(cfg, LiveVoicePrefs(svc).companionId)
                core.updateModelAndConfig(model, cfg)
            }
        }
        speakJob?.cancel()
        speakJob = scope.launch {
            combine(ReadAloud.speaking, HomeGeminiLiveSession.state) { reading, st ->
                reading to st
            }.collectLatest { (reading, st) ->
                val liveSpeaking = HomeGeminiLiveSession.isActiveState(st) &&
                    (st.orbState == LiveOrbState.SPEAKING || st.speakerRms > 0.025f)
                val activeSpeaking = reading || liveSpeaking
                pushHudSpeaking(activeSpeaking)
                when {
                    reading -> {
                        var t = 0.0
                        while (true) {
                            val rms = (0.56 + 0.30 * sin(t)).toFloat().coerceIn(0.40f, 0.90f)
                            core.setState("speaking", rms)
                            t += 0.72
                            delay(65L)
                        }
                    }
                    liveSpeaking -> core.setState("speaking", maxOf(st.speakerRms, 0.42f))
                    HomeGeminiLiveSession.isActiveState(st) -> core.setState("listening", st.micRms)
                    else -> core.setState("idle", 0f)
                }
            }
        }
    }

    private fun pushHudSpeaking(on: Boolean) {
        if (!hudPageReady) return
        val wv = hudWebView ?: return
        runCatching { wv.evaluateJavascript("window.HoloHud&&window.HoloHud.setSpeaking($on);", null) }
    }

    fun toggleSpeak() {
        val svc = PhoneUseAccessibilityService.instance ?: return
        if (ReadAloud.speaking.value) {
            ReadAloud.stop()
        } else if (currentNarration.isNotBlank()) {
            ReadAloud.speak(svc, currentNarration)
        }
    }

    fun dismiss() {
        VisualLessonState.dismiss()
        ReadAloud.stop()
        currentNarration = ""
        main.post {
            speakJob?.cancel()
            speakJob = null
            configJob?.cancel()
            configJob = null
            hudPageReady = false
            val root = container
            val wv = hudWebView
            val core = crownCore
            val wm = windowManager
            container = null
            hudWebView = null
            crownCore = null
            windowManager = null
            core?.destroy()
            if (root != null) {
                runCatching { wm?.removeViewImmediate(root) }
            }
            if (wv != null) {
                runCatching { wv.destroy() }
            }
            FloatingCompanionManager.setSuppressed(false)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createHudWebView(context: Context): WebView = WebView(context).apply {
        setBackgroundColor(Color.TRANSPARENT)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.cacheMode = WebSettings.LOAD_NO_CACHE
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                hudPageReady = true
                pushHudSpeaking(ReadAloud.speaking.value)
            }
        }
        addJavascriptInterface(HoloJsBridge(), "HoloBridge")
    }

    private class HoloJsBridge {
        @JavascriptInterface
        fun dismiss() {
            JarvisHoloOverlayManager.dismiss()
        }

        @JavascriptInterface
        fun toggleSpeak() {
            main.post { JarvisHoloOverlayManager.toggleSpeak() }
        }

        @JavascriptInterface
        fun step(delta: Int) {
            val next = VisualLessonState.step(delta) ?: return
            currentNarration = next.spokenLine()
            val svc = PhoneUseAccessibilityService.instance ?: return
            val preset = LiveVoicePrefs.coreConfigFlow.value.spectralPreset
            showHtml(HoloHudTemplate.buildLessonDocument(next, preset))
            if (ReadAloud.speaking.value) ReadAloud.speak(svc, currentNarration)
        }
    }
}
