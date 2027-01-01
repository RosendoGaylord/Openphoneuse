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
import android.view.WindowManager
import com.phoneuse.livevoice.HomeGeminiLiveSession
import com.phoneuse.livevoice.LiveAgentMode
import com.phoneuse.livevoice.LiveCompanionView
import com.phoneuse.livevoice.LiveOrbState
import com.phoneuse.livevoice.LiveVoicePrefs
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * System-wide draggable 3D Companion bubble (all 6 Blender companions from [LiveCompanionView]).
 * Renders over ANY app via `TYPE_ACCESSIBILITY_OVERLAY` (works on non-root OnePlus 12R without
 * requiring `SYSTEM_ALERT_WINDOW`).
 *
 * - Tap: opens Luimas (and starts/focuses in-place Gemini Live voice)
 * - Drag: moves smoothly across the screen with automatic edge-snap
 * - Long-press: hides the floating bubble cleanly
 */
object FloatingCompanionManager {
    private const val TAG = "FloatingCompanion"
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var view: LiveCompanionView? = null
    private var wm: WindowManager? = null
    private var params: WindowManager.LayoutParams? = null
    private var stateJob: Job? = null

    val isVisible: Boolean get() = view != null

    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        LiveVoicePrefs(context).floatingCompanionEnabled = enabled
        return if (enabled) show(context) else {
            hide()
            true
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show(context: Context): Boolean {
        val svc = PhoneUseAccessibilityService.instance ?: run {
            Log.w(TAG, "Cannot show floating companion: AccessibilityService not connected.")
            return false
        }
        main.post {
            if (view?.isAttachedToWindow == true) {
                view?.setCharacter(LiveVoicePrefs(svc).companionId)
                return@post
            }
            hideInternal()
            runCatching {
                val windowManager = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val density = svc.resources.displayMetrics.density
                val sizePx = (78f * density).toInt()
                val metrics = windowManager.currentWindowMetrics.bounds
                val lp = WindowManager.LayoutParams(
                    sizePx,
                    sizePx,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = metrics.width() - sizePx - (12f * density).toInt()
                    y = (metrics.height() * 0.56f).toInt()
                }
                val companion = LiveCompanionView(svc).apply {
                    minimalFloating = true
                    setShowStatusJewel(true)
                    setCharacter(LiveVoicePrefs(svc).companionId)
                    setAnimationActive(true)
                }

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

                companion.setOnTouchListener { _, e ->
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
                                companion.setDragLean((dx / (140f * density)).coerceIn(-1f, 1f))
                                runCatching { windowManager.updateViewLayout(companion, lp) }
                            }
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            main.removeCallbacks(longPressRunnable)
                            companion.setDragLean(0f)
                            if (!moved && !longPressed && e.actionMasked == MotionEvent.ACTION_UP) {
                                companion.triggerTapBounce()
                                val intent = Intent(svc, MainActivity::class.java).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                }
                                runCatching { svc.startActivity(intent) }
                            } else if (moved) {
                                // Smooth snap to nearest horizontal edge
                                val b = windowManager.currentWindowMetrics.bounds
                                val mid = b.width() / 2
                                val pad = (8f * density).toInt()
                                lp.x = if (lp.x + sizePx / 2 < mid) pad else b.width() - sizePx - pad
                                runCatching { windowManager.updateViewLayout(companion, lp) }
                            }
                            true
                        }
                        else -> false
                    }
                }

                windowManager.addView(companion, lp)
                view = companion
                wm = windowManager
                params = lp
                startStateSync(companion)
            }.onFailure { e ->
                Log.e(TAG, "Failed to attach floating companion: ${e.message}", e)
            }
        }
        return true
    }

    private fun startStateSync(companion: LiveCompanionView) {
        stateJob?.cancel()
        stateJob = scope.launch {
            HomeGeminiLiveSession.state.collectLatest { st ->
                val active = HomeGeminiLiveSession.isActiveState(st)
                val orb = if (active) st.orbState else LiveOrbState.IDLE
                companion.isLiveConnected = active
                companion.updateState(LiveAgentMode.ACT, orb, st.micRms, st.speakerRms)
            }
        }
    }

    fun hide() {
        main.post { hideInternal() }
    }

    private fun hideInternal() {
        stateJob?.cancel()
        stateJob = null
        val manager = wm
        val v = view
        view = null
        wm = null
        params = null
        if (v != null) {
            v.setAnimationActive(false)
            runCatching { manager?.removeViewImmediate(v) }
        }
    }
}
