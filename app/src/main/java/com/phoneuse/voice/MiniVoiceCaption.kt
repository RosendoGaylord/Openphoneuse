package com.phoneuse.voice

import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * A separate, non-touchable accessibility overlay so the caption never steals taps from
 * the foreground app or changes the robot's drag, tap or long-press hit target.
 */
internal class MiniVoiceCaption(
    private val context: Context,
    private val wm: WindowManager,
    private val robot: WindowManager.LayoutParams,
) {
    private val density = context.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    private var label: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var updates: Job? = null
    private var failed = false

    fun start() {
        updates = CoroutineScope(Dispatchers.Main.immediate).launch {
            combine(LiveVoiceService.phase, LiveVoiceService.caption, SpeechReports.shared.snapshot) { phase, caption, info ->
                caption.live(phase) to info.badge(phase)
            }.collectLatest { (text, badge) ->
                // Don't let a caption/layout fault terminate the live voice process.
                try {
                    render(text, badge)
                } catch (_: RuntimeException) {
                    failed = true
                    removeLabel()
                }
                if (text == "Listening…" && badge == null) {
                    delay(1_800L)
                    val current = label
                    if (current != null && current.visibility == View.VISIBLE) {
                        if (ValueAnimator.areAnimatorsEnabled()) {
                            current.animate().alpha(0f).setDuration(160L).start()
                            delay(160L)
                        }
                        current.visibility = View.INVISIBLE
                        current.text = ""
                    }
                }
            }
        }
    }

    private fun render(text: String?, badge: String?) {
        val locked = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
        if (text.isNullOrBlank() || locked) {
            label?.apply {
                animate().cancel()
                visibility = View.INVISIBLE
                this.text = ""
            }
            return
        }
        if (failed) return
        val view = label ?: TextView(context).apply {
            textSize = 12f
            setTextColor(0xfff1edff.toInt())
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = GradientDrawable().apply {
                setColor(0xee1b1c32.toInt())
                cornerRadius = dp(13).toFloat()
                setStroke(dp(1).coerceAtLeast(1), 0xff8273cb.toInt())
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.INVISIBLE
        }.also { label = it }
        view.animate().cancel()
        view.maxLines = if (badge == null) 2 else 4
        view.text = if (badge == null) text else android.text.SpannableString("$badge\n$text").apply {
            setSpan(android.text.style.RelativeSizeSpan(0.90f), 0, badge.length, 0)
            setSpan(android.text.style.ForegroundColorSpan(0xffaff3dc.toInt()), 0, badge.length, 0)
        }
        val first = params == null
        val p = params ?: WindowManager.LayoutParams(
            dp(200), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            setTitle("Luimas voice caption")
        }
        place(view, p)
        if (first) {
            try {
                wm.addView(view, p)
                params = p
            } catch (_: RuntimeException) {
                // A transient caption failure must never take down voice or its controls.
                failed = true
                runCatching { wm.removeViewImmediate(view) }
                label = null
                return
            }
        } else runCatching { wm.updateViewLayout(view, p) }
        if (view.visibility != View.VISIBLE) {
            view.visibility = View.VISIBLE
            if (ValueAnimator.areAnimatorsEnabled()) {
                view.alpha = 0f
                view.animate().alpha(1f).setDuration(120L).start()
            } else view.alpha = 1f
        } else view.alpha = 1f
    }

    private fun place(view: TextView, p: WindowManager.LayoutParams) {
        val metrics = wm.currentWindowMetrics
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val screenWidth = (metrics.bounds.width() - insets.left - insets.right).coerceAtLeast(1)
        val screenHeight = (metrics.bounds.height() - insets.top - insets.bottom).coerceAtLeast(1)
        p.width = dp(200).coerceAtMost(screenWidth).coerceAtLeast(1)
        view.measure(View.MeasureSpec.makeMeasureSpec(p.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(screenHeight, View.MeasureSpec.AT_MOST))
        p.height = view.measuredHeight.coerceIn(1, screenHeight)
        val (x, y) = captionPosition(screenWidth, screenHeight, robot.x, robot.y, robot.height,
            p.width, p.height, dp(3))
        p.x = x
        p.y = y
    }

    fun reposition() {
        val v = label ?: return
        val p = params ?: return
        if (v.visibility != View.VISIBLE) return
        runCatching {
            place(v, p)
            wm.updateViewLayout(v, p)
        }
    }

    fun hide() {
        updates?.cancel()
        updates = null
        removeLabel()
    }

    private fun removeLabel() {
        val old = label
        label = null
        params = null
        old?.let {
            it.animate().cancel()
            it.text = ""
            runCatching { wm.removeViewImmediate(it) }
        }
    }
}
