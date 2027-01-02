package com.phoneuse.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import com.phoneuse.app.ReadAloud
import com.phoneuse.livevoice.AetherCoreOverlayWebView
import com.phoneuse.livevoice.HomeGeminiLiveSession
import com.phoneuse.livevoice.LiveOrbState
import com.phoneuse.livevoice.LiveVoicePrefs
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sin

/**
 * System-wide draggable **Aether Core energy orb** floating bubble (Ember / Prism WebGL2,
 * replacing the legacy robot bubble!).
 * Renders over ANY app via `TYPE_ACCESSIBILITY_OVERLAY` (non-root, no `SYSTEM_ALERT_WINDOW`).
 *
 * - Tap: opens Luimas
 * - Drag: moves smoothly across the screen with automatic edge-snap
 * - Long-press: hides the floating bubble cleanly
 * - Temporarily hides & pauses GPU while [com.phoneuse.holo.JarvisHoloOverlayManager] displays its crown core
 */
object FloatingCompanionManager {
    private const val TAG = "FloatingCompanion"
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var container: FrameLayout? = null
    private var coreHost: AetherCoreOverlayWebView? = null
    private var wm: WindowManager? = null
    private var params: WindowManager.LayoutParams? = null
    private var stateJob: Job? = null
    private var configJob: Job? = null
    private var suppressed: Boolean = false

    val isVisible: Boolean get() = container != null

    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        LiveVoicePrefs(context).floatingCompanionEnabled = enabled
        return if (enabled) show(context) else {
            hide()
            true
        }
    }

    /** Temporarily hides/pauses the bubble while the Holo HUD displays its own centered crown core. */
    fun setSuppressed(suppress: Boolean) {
        main.post {
            if (suppressed == suppress) return@post
            suppressed = suppress
            val c = container ?: return@post
            if (suppress) {
                c.visibility = View.GONE
                coreHost?.pause()
            } else {
                c.visibility = View.VISIBLE
                coreHost?.resume()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show(context: Context): Boolean {
        val svc = PhoneUseAccessibilityService.instance ?: run {
            Log.w(TAG, "Cannot show floating Aether orb: AccessibilityService not connected.")
            return false
        }
        main.post {
            LiveVoicePrefs.syncCoreConfig(svc)
            val cfg = LiveVoicePrefs.coreConfigFlow.value
            val model = AetherCoreOverlayWebView.overlayModel(cfg, LiveVoicePrefs(svc).companionId)
            if (container?.isAttachedToWindow == true) {
                coreHost?.updateModelAndConfig(model, cfg)
                if (!suppressed) {
                    container?.visibility = View.VISIBLE
                    coreHost?.resume()
                }
                return@post
            }
            hideInternal()
            runCatching {
                val windowManager = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val density = svc.resources.displayMetrics.density
                val sizePx = (92f * density).toInt()
                val metrics = windowManager.currentWindowMetrics.bounds
                val lp = WindowManager.LayoutParams(
                    sizePx,
                    sizePx,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = metrics.width() - sizePx - (6f * density).toInt()
                    y = (metrics.height() * 0.56f).toInt()
                }

                val root = FrameLayout(svc)
                val core = AetherCoreOverlayWebView(svc, model, cfg)
                root.addView(core.webView, FrameLayout.LayoutParams(sizePx, sizePx))

                // Transparent touch layer on top of the non-interactive WebView
                val touch = View(svc)
                var downRawX = 0f
                var downRawY = 0f
                var startX = 0
                var startY = 0
                var moved = false
                var longPressed = false
                val longPressRunnable = Runnable {
                    if (!moved) {
                        longPressed = true
                        hide()
                        LiveVoicePrefs(svc).floatingCompanionEnabled = false
                    }
                }
                touch.setOnTouchListener { _, e ->
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downRawX = e.rawX
                            downRawY = e.rawY
                            startX = lp.x
                            startY = lp.y
                            moved = false
                            longPressed = false
                            main.postDelayed(longPressRunnable, 750L)
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = (e.rawX - downRawX).toInt()
                            val dy = (e.rawY - downRawY).toInt()
                            if (!moved && (abs(dx) > 12 || abs(dy) > 12)) {
                                moved = true
                                main.removeCallbacks(longPressRunnable)
                            }
                            if (moved) {
                                val b = windowManager.currentWindowMetrics.bounds
                                lp.x = (startX + dx).coerceIn(0, maxOf(0, b.width() - sizePx))
                                lp.y = (startY + dy).coerceIn((32f * density).toInt(), maxOf(0, b.height() - sizePx - (32f * density).toInt()))
                                runCatching { windowManager.updateViewLayout(root, lp) }
                            }
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            main.removeCallbacks(longPressRunnable)
                            if (!moved && !longPressed && e.actionMasked == MotionEvent.ACTION_UP) {
                                val intent = Intent(svc, MainActivity::class.java).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                }
                                runCatching { svc.startActivity(intent) }
                            } else if (moved) {
                                val b = windowManager.currentWindowMetrics.bounds
                                val mid = b.width() / 2
                                val pad = (6f * density).toInt()
                                lp.x = if (lp.x + sizePx / 2 < mid) pad else b.width() - sizePx - pad
                                runCatching { windowManager.updateViewLayout(root, lp) }
                            }
                            true
                        }
                        else -> false
                    }
                }
                root.addView(touch, FrameLayout.LayoutParams(sizePx, sizePx))
                if (suppressed) {
                    root.visibility = View.GONE
                    core.pause()
                }

                windowManager.addView(root, lp)
                container = root
                coreHost = core
                wm = windowManager
                params = lp
                startSync(svc, core)
            }.onFailure { e ->
                Log.e(TAG, "Failed to attach floating Aether orb: ${e.message}", e)
            }
        }
        return true
    }

    private fun startSync(svc: Context, core: AetherCoreOverlayWebView) {
        configJob?.cancel()
        configJob = scope.launch {
            LiveVoicePrefs.coreConfigFlow.collectLatest { cfg ->
                val model = AetherCoreOverlayWebView.overlayModel(cfg, LiveVoicePrefs(svc).companionId)
                core.updateModelAndConfig(model, cfg)
            }
        }
        stateJob?.cancel()
        stateJob = scope.launch {
            combine(HomeGeminiLiveSession.state, ReadAloud.speaking) { st, reading ->
                st to reading
            }.collectLatest { (st, reading) ->
                if (suppressed) return@collectLatest
                val liveActive = HomeGeminiLiveSession.isActiveState(st)
                when {
                    reading -> {
                        var t = 0.0
                        while (true) {
                            val rms = (0.50 + 0.28 * sin(t)).toFloat().coerceIn(0.35f, 0.85f)
                            core.setState("speaking", rms)
                            t += 0.65
                            delay(70L)
                        }
                    }
                    liveActive && (st.orbState == LiveOrbState.SPEAKING || st.speakerRms > 0.025f) ->
                        core.setState("speaking", maxOf(st.speakerRms, 0.36f))
                    liveActive && st.orbState == LiveOrbState.THINKING ->
                        core.setState("thinking", 0.3f)
                    liveActive ->
                        core.setState("listening", st.micRms)
                    else ->
                        core.setState("idle", 0f)
                }
            }
        }
    }

    fun hide() {
        main.post { hideInternal() }
    }

    private fun hideInternal() {
        stateJob?.cancel()
        stateJob = null
        configJob?.cancel()
        configJob = null
        val manager = wm
        val root = container
        val core = coreHost
        container = null
        coreHost = null
        wm = null
        params = null
        core?.destroy()
        if (root != null) {
            runCatching { manager?.removeViewImmediate(root) }
        }
    }
}
