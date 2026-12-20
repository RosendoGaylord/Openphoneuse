package com.phoneuse.voice

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.content.Intent
import android.view.MotionEvent
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlin.math.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Shared renderer for the chat, expanded voice panel and compact voice overlay. */
internal class VoiceOrb(context: Context, private val island: Boolean = false) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wave = Path()
    private var level = 0f
    private val glow = RadialGradient(0f, 0f, 1.54f,
        intArrayOf(0xad5291ff.toInt(), 0x663375fc, 0x003375fc), null, Shader.TileMode.CLAMP)
    private fun light(a: Int, b: Int, c: Int) = RadialGradient(-.34f, -.52f, 1.67f,
        intArrayOf(0xffefffff.toInt(), a, b, c), floatArrayOf(0f,.26f,.66f,1f), Shader.TileMode.CLAMP)
    private val listening = light(0xff67f8ed.toInt(), 0xff239dff.toInt(), 0xff4e39b9.toInt())
    private val working = light(0xffffdbac.toInt(), 0xffec7878.toInt(), 0xff702788.toInt())
    private val speaking = light(0xffbfafff.toInt(), 0xff8451ff.toInt(), 0xff183abb.toInt())

    private val idle = light(0xffb4caff.toInt(), 0xff6559db.toInt(), 0xff2b235a.toInt())
    private val quiet = light(0xffc1cedf.toInt(), 0xff647693.toInt(), 0xff263350.toInt())
    private val sheen = RadialGradient(.45f, .67f, 1.24f,
        0x9aeaffff.toInt(), 0x00eaffff, Shader.TileMode.CLAMP)

    private var updates: Job? = null

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        updates?.cancel()
        updates = null
        if (isVisible) {
            updates = CoroutineScope(Dispatchers.Main.immediate).launch {
                combine(LiveVoiceService.phase, com.phoneuse.app.ReadAloud.speaking) { phase, speaking ->
                    phase to speaking
                }.collect { invalidate() }
            }
        }
    }

    override fun onDetachedFromWindow() {
        updates?.cancel()
        updates = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        val phase = LiveVoiceService.phase.value
        if (phase.isEmpty() && island) return
        val still = phase.isEmpty() || phase == "Paused" || phase.startsWith("Standby")
        val animate = !still && ValueAnimator.areAnimatorsEnabled()
        val t = if (animate) (SystemClock.uptimeMillis() % 360000L) / 1000f else 0f
        val speech = phase == "Speaking" || (phase == "Working" && com.phoneuse.app.ReadAloud.speaking.value)
        val target = when {
            !animate -> 0f
            speech -> .37f + .19f * sin(t * 8f) + .14f * sin(t * 12f)
            phase == "Listening" -> LiveVoiceService.micLevel.value.coerceIn(0f, 1f)
            else -> .15f
        }
        if (!animate) level = 0f
        level += (target - level) * if (target > level) .55f else .2f
        if (island) {
            val w = width.toFloat()
            val h = height.toFloat()
            paint.style = Paint.Style.FILL
            paint.color = 0xff0d1222.toInt()
            canvas.drawRoundRect(0f, 0f, w, h, h / 2, h / 2, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = resources.displayMetrics.density
            paint.color = 0x858f9df5.toInt()
            canvas.drawRoundRect(1f, 1f, w-1, h-1, h / 2, h / 2, paint)
            paint.color = when {
                still -> 0xffabbad4.toInt()
                speech -> 0xffcbb4ff.toInt()
                phase == "Working" -> 0xffffaa87.toInt()
                else -> 0xff61e8f3.toInt()
            }
            paint.strokeWidth = h * .067f
            paint.strokeCap = Paint.Cap.ROUND
            for (i in 0..6) {
                val x = w * (.44f + i * .068f)
                val dy = h * (.045f + (.09f + level * .19f) * (.5f + .5f * sin(t * 6f + i * 1.2f)))
                canvas.drawLine(x, h/2 - dy, x, h/2 + dy, paint)
            }
        }
        val radius = min(width, height) * (.343f + .014f * sin(t * 2.6f) + .056f * level)
        canvas.save()
        canvas.translate(if (island) height * .59f else width / 2f, height / 2f)
        canvas.scale(radius, radius)
        paint.style = Paint.Style.FILL
        // Reset alpha left by the previous translucent wave before painting the next frame.
        paint.alpha = 255
        paint.shader = glow
        canvas.drawCircle(0f, 0f, 1.54f, paint)
        paint.shader = when {
            phase.isEmpty() -> idle
            still -> quiet
            speech -> speaking
            phase == "Working" -> working
            else -> listening
        }
        canvas.drawCircle(0f, 0f, 1f, paint)
        paint.shader = sheen
        canvas.drawCircle(0f, 0f, 1f, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = max(.009f, 1f / radius)
        paint.color = 0x88ecffff.toInt()
        canvas.drawCircle(0f, 0f, 1f, paint)
        if (!island && radius > 42f * resources.displayMetrics.density) {
            paint.color = 0x39c9eaff
            canvas.drawCircle(0f, 0f, 1.09f + .09f * level, paint)
            paint.strokeCap = Paint.Cap.ROUND
            paint.color = 0x1bc9eaff
            canvas.drawCircle(0f, 0f, 1.18f + .12f * level, paint)
        }
        paint.style = Paint.Style.FILL
        for (i in 0..3) {
            val angle = t * (1.65f + i * .18f) + i * 1.48f
            val amplitude = .26f + level * .36f
            val left = sin(angle) * amplitude
            val right = cos(angle * .88f) * amplitude
            val drift = .07f * sin(t * 1.7f + i)
            val thickness = .14f + .05f * cos(angle) + level * .08f
            wave.rewind()
            wave.moveTo(-.98f, drift)
            wave.cubicTo(-.48f, left, .31f, right, .98f, -drift)
            wave.cubicTo(.31f, right + thickness, -.48f, left + thickness, -.98f, drift)
            wave.close()
            paint.color = if (i == 0) 0xc0ffffff.toInt() else 0x75ceffff
            canvas.drawPath(wave, paint)
        }
        canvas.restore()
        if (animate && isShown && windowVisibility == View.VISIBLE) {
            postInvalidateDelayed(if (island || width < 220) 50L else 24L)
        }
    }
}

internal class MiniVoiceOrb {
    private var view: VoiceOrb? = null
    private var windows: WindowManager? = null

    fun attachedTo(service: PhoneUseAccessibilityService?): Boolean =
        service != null && view?.context === service && view?.isAttachedToWindow == true && view?.isShown == true

    fun show(service: PhoneUseAccessibilityService?, onLost: () -> Unit) {
        if (service == null) return hide()
        if (attachedTo(service)) return
        hide()
        val wm = service.getSystemService(WindowManager::class.java) ?: return
        val density = service.resources.displayMetrics.density
        val size = (32 * density).roundToInt()
        val interactive = service.getSharedPreferences("voice_options", Context.MODE_PRIVATE).getBoolean("interactive", false)
        val params = WindowManager.LayoutParams((92 * density).roundToInt(), size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or (if (interactive) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
            PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = (6 * density).roundToInt()
                setTitle("Voice activity")
            }
        val orb = VoiceOrb(service, island = true).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        if (interactive) enableControls(orb, service, wm, params)
        try {
            orb.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    if (view === v) {
                        view = null
                        windows = null
                        onLost()
                    }
                }
            })
            wm.addView(orb, params)
            windows = wm
            view = orb
        } catch (error: RuntimeException) {
            android.util.Log.w("Luimas", "Voice island attach failed: " + error.javaClass.simpleName)
        }
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun enableControls(orb: View, service: PhoneUseAccessibilityService, wm: WindowManager, params: WindowManager.LayoutParams) {
        orb.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        orb.contentDescription = "Return to voice chat. Hold to end."
        orb.setOnClickListener {
            runCatching { service.startActivity(Intent(service, com.phoneuse.ui.MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
        }
        orb.setOnLongClickListener {
            service.stopService(Intent(service, LiveVoiceService::class.java))
            true
        }
        var x = 0f
        var y = 0f
        var startX = 0
        var startY = 0
        var moved = false
        val slop = android.view.ViewConfiguration.get(service).scaledTouchSlop
        orb.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x = event.rawX
                    y = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - x
                    val dy = event.rawY - y
                    if (moved || abs(dx) > slop || abs(dy) > slop) {
                        moved = true
                        v.cancelLongPress()
                        v.isPressed = false
                        val bounds = wm.currentWindowMetrics.bounds
                        val limit = ((bounds.width() - v.width) / 2).coerceAtLeast(0)
                        params.x = (startX + dx.roundToInt()).coerceIn(-limit, limit)
                        params.y = (startY + dy.roundToInt()).coerceIn(0, (bounds.height() - v.height).coerceAtLeast(0))
                        runCatching { wm.updateViewLayout(v, params) }
                    }
                }
            }
            moved
        }
    }

    fun hide() {
        val previous = view
        val manager = windows
        view = null
        windows = null
        previous?.let { v -> runCatching { manager?.removeViewImmediate(v) } }
    }
}
