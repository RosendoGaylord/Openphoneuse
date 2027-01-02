package com.phoneuse.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import kotlin.math.hypot

/**
 * Animated GPU AI mouse pointer rendered on `TYPE_ACCESSIBILITY_OVERLAY` (zero `SYSTEM_ALERT_WINDOW`
 * or root required). Glides smoothly to exact screen coordinates with motion trail, click ripple,
 * long-press ring, callout label pill, and idle auto-hide.
 *
 * Ported from DeepX Jarvis `SkydiveCursorView.kt` (JDK 17 safe: uses `removeAt(0)`).
 */
class LuimasCursorView(context: Context) : FrameLayout(context) {

    private data class PendingPoint(
        val x: Float,
        val y: Float,
        val press: Boolean,
        val travelMs: Long,
        val label: String,
        val longPress: Boolean,
    )

    private val d = resources.displayMetrics.density
    private val overshoot = OvershootInterpolator(1.8f)
    private val decel = DecelerateInterpolator(1.45f)
    private val idle = CursorIdle()

    private val pendingPoints = ArrayList<PendingPoint>(32)
    private var curX = Float.NaN
    private var curY = Float.NaN
    private var startX = Float.NaN
    private var startY = Float.NaN
    private var ctrlX = Float.NaN
    private var ctrlY = Float.NaN
    private var destX = Float.NaN
    private var destY = Float.NaN
    private var glideProgress = 1f
    private var onArrival: (() -> Unit)? = null
    private var glideAnim: ValueAnimator? = null

    private var destination: PointF? = null
    private var tiltDeg: Float = 0f
    private var rippleLongPress: Boolean = false
    private var calloutText: String = ""
    private var calloutAnchorX: Float = Float.NaN
    private var calloutAnchorY: Float = Float.NaN
    private var calloutAlpha: Float = 0f
    private var calloutFadeAnim: ValueAnimator? = null
    private val autoHide = Runnable { hideGracefully() }
    private val winLoc = IntArray(2)

    private val trailView = object : View(context) {
        private val trailPath = Path()
        private val glowPen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5.2f * d
            strokeCap = Paint.Cap.ROUND
            color = Color.parseColor("#5538BDF8")
        }
        private val corePen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * d
            strokeCap = Paint.Cap.ROUND
            color = Color.parseColor("#CC38BDF8")
        }

        override fun onDraw(canvas: Canvas) {
            if (glideProgress >= 0.99f || !startX.isFinite() || !destX.isFinite()) return
            val fade = (1f - glideProgress).coerceIn(0f, 1f)
            glowPen.alpha = (95 * fade).toInt()
            corePen.alpha = (220 * fade).toInt()
            trailPath.reset()
            val t0 = (glideProgress - 0.42f).coerceAtLeast(0f)
            val steps = 12
            for (i in 0..steps) {
                val t = t0 + (glideProgress - t0) * (i / steps.toFloat())
                val u = 1f - t
                val px = u * u * startX + 2f * u * t * ctrlX + t * t * destX
                val py = u * u * startY + 2f * u * t * ctrlY + t * t * destY
                if (i == 0) trailPath.moveTo(px, py) else trailPath.lineTo(px, py)
            }
            canvas.drawPath(trailPath, glowPen)
            canvas.drawPath(trailPath, corePen)
        }
    }

    private val pulse = object : View(context) {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

        override fun onDraw(canvas: Canvas) {
            val r = 22f * d
            val primary = if (rippleLongPress) Color.parseColor("#A78BFA") else Color.parseColor("#38BDF8")
            pen.color = Color.parseColor("#99050B14")
            pen.strokeWidth = 4.4f * d
            canvas.drawCircle(width / 2f, height / 2f, r, pen)
            pen.color = primary
            pen.strokeWidth = 2.6f * d
            canvas.drawCircle(width / 2f, height / 2f, r, pen)
        }
    }

    private val pointer = object : View(context) {
        private val arrowPath = Path()
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5.4f * d
            strokeJoin = Paint.Join.ROUND
            color = Color.parseColor("#7738BDF8")
        }
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * d
            strokeJoin = Paint.Join.ROUND
            color = Color.parseColor("#F0050B14")
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#F0F9FF")
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#38BDF8")
        }

        override fun onDraw(canvas: Canvas) {
            arrowPath.reset()
            arrowPath.moveTo(4f * d, 4f * d)
            arrowPath.lineTo(12f * d, 27f * d)
            arrowPath.lineTo(16.8f * d, 18f * d)
            arrowPath.lineTo(26f * d, 13.8f * d)
            arrowPath.close()
            canvas.drawPath(arrowPath, glowPaint)
            canvas.drawPath(arrowPath, rimPaint)
            canvas.drawPath(arrowPath, fillPaint)
            canvas.drawCircle(15.2f * d, 15.8f * d, 2.2f * d, corePaint)
        }
    }

    private val calloutView = object : View(context) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#E606162A")
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * d
            color = Color.parseColor("#D938BDF8")
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F0F9FF")
            textSize = 11f * d
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        private val pillRect = RectF()

        override fun onDraw(canvas: Canvas) {
            val txt = calloutText
            val a = calloutAlpha.coerceIn(0f, 1f)
            if (txt.isEmpty() || a <= 0.02f || !calloutAnchorX.isFinite() || !calloutAnchorY.isFinite()) return

            val pillW = (textPaint.measureText(txt) + 18f * d).coerceIn(48f * d, 220f * d)
            val pillH = 23f * d
            val px = (calloutAnchorX + 20f * d).let { cand ->
                if (cand + pillW + 8f * d > width) (calloutAnchorX - pillW - 12f * d).coerceAtLeast(8f * d) else cand
            }
            val py = (calloutAnchorY + 18f * d).let { cand ->
                if (cand + pillH + 10f * d > height) (calloutAnchorY - pillH - 12f * d).coerceAtLeast(8f * d) else cand
            }

            bgPaint.alpha = (230 * a).toInt()
            borderPaint.color = if (rippleLongPress) Color.parseColor("#D9A78BFA") else Color.parseColor("#D938BDF8")
            borderPaint.alpha = (220 * a).toInt()
            textPaint.alpha = (255 * a).toInt()

            pillRect.set(px, py, px + pillW, py + pillH)
            val rad = pillH / 2f
            canvas.drawRoundRect(pillRect, rad, rad, bgPaint)
            canvas.drawRoundRect(pillRect, rad, rad, borderPaint)
            val textY = pillRect.centerY() - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText(txt, px + 9f * d, textY, textPaint)
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        clipChildren = false
        layoutDirection = LAYOUT_DIRECTION_LTR
        addView(trailView, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        addView(calloutView, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        addView(pulse, (56f * d).toInt(), (56f * d).toInt())
        addView(pointer, (36f * d).toInt(), (36f * d).toInt())
        pointer.pivotX = 4f * d
        pointer.pivotY = 4f * d
        pointer.alpha = 0f
        pulse.alpha = 0f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && pendingPoints.isNotEmpty()) {
            post {
                if (isAttachedToWindow && width > 0 && height > 0) {
                    while (pendingPoints.isNotEmpty()) {
                        val queued = pendingPoints.removeAt(0)
                        point(queued.x, queued.y, queued.press, queued.travelMs, queued.label, queued.longPress)
                    }
                }
            }
        }
    }

    fun point(
        x: Float,
        y: Float,
        press: Boolean = false,
        travelMs: Long = 120L,
        label: String = "",
        longPress: Boolean = false,
    ) {
        if (!x.isFinite() || !y.isFinite()) return
        pointer.animate().cancel()
        if (width == 0 || height == 0) {
            if (pendingPoints.size >= 32) pendingPoints.removeAt(0)
            pendingPoints.add(PendingPoint(x, y, press, travelMs, label, longPress))
            return
        }
        removeCallbacks(autoHide)
        postDelayed(autoHide, AUTO_HIDE_MS)

        getLocationOnScreen(winLoc)
        val safeX = (x - winLoc[0]).coerceIn(1f, maxOf(1f, width - 1f))
        val safeY = (y - winLoc[1]).coerceIn(1f, maxOf(1f, height - 1f))
        val moved = destination?.equals(safeX, safeY) != true
        onArrival = null
        if (moved) {
            pulse.animate().cancel()
            pulse.alpha = 0f
        }
        rippleLongPress = longPress
        destination = PointF(safeX, safeY)

        val sx = if (safeX + 36f * d > width) -1f else 1f
        val sy = if (safeY + 36f * d > height) -1f else 1f
        val isChainedDrag = !press && destX.isFinite() && destY.isFinite() && glideProgress < 0.99f

        if (moved || (pointer.alpha < 0.98f && glideAnim?.isRunning != true)) {
            val fromX = when {
                isChainedDrag -> destX
                curX.isFinite() && pointer.alpha > 0.05f -> curX
                else -> (width * 0.84f)
            }
            val fromY = when {
                isChainedDrag -> destY
                curY.isFinite() && pointer.alpha > 0.05f -> curY
                else -> (height * 0.72f)
            }
            glideAnim?.cancel()
            pointer.animate().cancel()
            pointer.scaleX = sx
            pointer.scaleY = sy
            startX = fromX
            startY = fromY
            destX = safeX
            destY = safeY
            val dx = destX - startX
            val dy = destY - startY
            val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
            val dur = if (press) {
                (45L + (dist / d / 14f).toLong()).coerceIn(45L, 110L)
            } else {
                travelMs.coerceIn(40L, 160L)
            }
            val lift = if (isChainedDrag) 0f else minOf(dist * 0.09f, 26f * d)
            ctrlX = (startX + destX) * 0.5f - (dy / dist) * lift
            ctrlY = (startY + destY) * 0.5f + (dx / dist) * lift
            tiltDeg = (dx * 0.028f).coerceIn(-10f, 10f)
            pointer.alpha = 1f
            idle.move(SystemClock.uptimeMillis(), dur)

            glideAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = dur
                interpolator = decel
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    glideProgress = t
                    val u = 1f - t
                    val px = u * u * startX + 2f * u * t * ctrlX + t * t * destX
                    val py = u * u * startY + 2f * u * t * ctrlY + t * t * destY
                    curX = px
                    curY = py
                    pointer.translationX = px - pointer.pivotX
                    pointer.translationY = py - pointer.pivotY
                    pointer.rotation = tiltDeg * (1f - t)
                    trailView.invalidate()
                    if (anim.animatedFraction >= 1f) {
                        val feedback = onArrival
                        onArrival = null
                        feedback?.invoke()
                    }
                }
                start()
            }
        }

        val trimmedLabel = label.trim().take(26)
        if (trimmedLabel.isNotEmpty()) {
            calloutFadeAnim?.cancel()
            calloutText = trimmedLabel
            calloutAnchorX = safeX
            calloutAnchorY = safeY
            calloutAlpha = 1f
            calloutView.invalidate()
        } else if (!isChainedDrag) {
            calloutFadeAnim?.cancel()
            calloutText = ""
            calloutAlpha = 0f
            calloutView.invalidate()
        }

        if (!press) return
        val feedback = { showPress(safeX, safeY, sx, sy, longPress) }
        if (glideAnim?.isRunning == true) onArrival = feedback else feedback()
    }

    private fun showPress(safeX: Float, safeY: Float, sx: Float, sy: Float, longPress: Boolean) {
        pulse.invalidate()
        pulse.animate().cancel()
        pulse.translationX = safeX - 28f * d
        pulse.translationY = safeY - 28f * d
        pulse.alpha = 1f
        pulse.scaleX = 0.28f
        pulse.scaleY = 0.28f
        pulse.animate()
            .scaleX(if (longPress) 1.35f else 1.15f)
            .scaleY(if (longPress) 1.35f else 1.15f)
            .alpha(0f)
            .setDuration(if (longPress) 380L else RIPPLE_MS)
            .start()

        pointer.scaleX = sx * 0.82f
        pointer.scaleY = sy * 0.76f
        pointer.animate().scaleX(sx).scaleY(sy).setDuration(PRESS_MS).setInterpolator(overshoot).start()
    }

    fun hideNow() {
        removeCallbacks(autoHide)
        pendingPoints.clear()
        onArrival = null
        glideAnim?.cancel(); glideAnim = null
        calloutFadeAnim?.cancel(); calloutFadeAnim = null
        pointer.animate().cancel()
        pulse.animate().cancel()
        pointer.alpha = 0f
        pulse.alpha = 0f
        calloutAlpha = 0f
        calloutText = ""
        calloutAnchorX = Float.NaN
        calloutAnchorY = Float.NaN
        curX = Float.NaN; curY = Float.NaN
        destX = Float.NaN; destY = Float.NaN
        glideProgress = 1f
        trailView.invalidate()
        calloutView.invalidate()
        idle.reset()
        destination = null
    }

    private fun hideGracefully() {
        pointer.animate().alpha(0f).setDuration(220L).start()
        calloutFadeAnim?.cancel()
        calloutFadeAnim = ValueAnimator.ofFloat(calloutAlpha, 0f).apply {
            duration = 180L
            addUpdateListener { anim ->
                calloutAlpha = anim.animatedValue as Float
                calloutView.invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        hideNow()
        super.onDetachedFromWindow()
    }

    companion object {
        const val PRESS_MS = 65L
        const val RIPPLE_MS = 220L
        const val AUTO_HIDE_MS = 6_000L
    }
}
