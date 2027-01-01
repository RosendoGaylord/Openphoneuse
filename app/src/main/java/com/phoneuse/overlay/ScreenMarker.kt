package com.phoneuse.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Interactive Touch-to-Mark ("Mark & Ask") overlay on `TYPE_ACCESSIBILITY_OVERLAY`.
 * User taps/points at any control on screen -> picker dismisses -> identifies the exact
 * UI element underneath -> highlights it via [LuimasCursorManager] and remembers what was marked.
 */
object ScreenMarker {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var picker: View? = null
    private var wm: WindowManager? = null
    @Volatile var lastMarkedLabel: String = ""
        private set
    @Volatile var lastMarkedCenterX: Int = 0
        private set
    @Volatile var lastMarkedCenterY: Int = 0
        private set

    fun start(onPicked: ((label: String, x: Int, y: Int) -> Unit)? = null): Boolean {
        val svc = PhoneUseAccessibilityService.instance ?: return false
        main.post {
            clearPicker()
            val windowManager = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val view = MarkerPickerView(svc) { x, y ->
                clearPicker()
                if (x == null) return@MarkerPickerView
                scope.launch {
                    val snap = runCatching { svc.controller.snapshot() }.getOrNull() ?: return@launch
                    val compressed = TreeCompressor.compress(snap, maxElements = 220)
                    val hit = compressed.elements.entries
                        .filter { (_, n) ->
                            val b = n.bounds
                            !n.password && x >= b.left && x <= b.right && y >= b.top && y <= b.bottom
                        }
                        .minByOrNull { (_, n) ->
                            (n.bounds.right - n.bounds.left).toLong() * (n.bounds.bottom - n.bounds.top).toLong()
                        }
                    if (hit != null) {
                        val b = hit.value.bounds
                        val label = compressed.fullLabels[hit.key].orEmpty()
                            .ifBlank { hit.value.text.orEmpty() }
                            .ifBlank { "Marked item" }
                        lastMarkedLabel = label
                        lastMarkedCenterX = b.centerX
                        lastMarkedCenterY = b.centerY
                        LuimasCursorManager.showHighlight(
                            b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(),
                            label.take(24),
                        )
                        LuimasCursorManager.moveOnly(b.centerX.toFloat(), b.centerY.toFloat(), label.take(24))
                        onPicked?.invoke(label, b.centerX, b.centerY)
                    } else {
                        lastMarkedLabel = "Point (${x.toInt()}, ${y.toInt()})"
                        lastMarkedCenterX = x.toInt()
                        lastMarkedCenterY = y.toInt()
                        LuimasCursorManager.moveOnly(x, y, "Marked")
                        onPicked?.invoke(lastMarkedLabel, x.toInt(), y.toInt())
                    }
                }
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply { gravity = Gravity.TOP or Gravity.START }
            if (runCatching { windowManager.addView(view, params) }.isSuccess) {
                picker = view
                wm = windowManager
            }
        }
        return true
    }

    fun clearPicker() {
        main.post {
            val v = picker ?: return@post
            val manager = wm
            picker = null
            wm = null
            runCatching { manager?.removeViewImmediate(v) }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private class MarkerPickerView(
        context: Context,
        private val onDone: (Float?, Float) -> Unit,
    ) : View(context) {
        private val d = resources.displayMetrics.density
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG)
        private var tx = -1f
        private var ty = -1f

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    tx = e.x
                    ty = e.y
                    invalidate()
                }
                MotionEvent.ACTION_UP -> {
                    if (e.y < 100f * d && e.x > width - 100f * d) onDone(null, 0f)
                    else onDone(e.rawX, e.rawY)
                }
                MotionEvent.ACTION_CANCEL -> onDone(null, 0f)
            }
            return true
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(0x2200111D)
            pen.style = Paint.Style.FILL
            pen.color = 0xEE071422.toInt()
            canvas.drawRoundRect(12f * d, 40f * d, width - 12f * d, 90f * d, 16f * d, 16f * d, pen)
            pen.textSize = 13f * d
            pen.color = Color.WHITE
            canvas.drawText("Tap or point at anything to mark", 24f * d, 70f * d, pen)
            pen.color = 0xFF00F0FF.toInt()
            canvas.drawText("Cancel", width - 76f * d, 70f * d, pen)
            if (tx >= 0f && ty >= 0f) {
                pen.style = Paint.Style.STROKE
                pen.strokeWidth = 3f * d
                pen.color = 0xFF00F0FF.toInt()
                canvas.drawCircle(tx, ty, 20f * d, pen)
            }
        }
    }
}
