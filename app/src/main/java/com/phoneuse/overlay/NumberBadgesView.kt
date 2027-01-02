package com.phoneuse.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

data class NumberBadgeItem(
    val number: Int,
    val label: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

/**
 * Draws numbered cyan/amber badges (`[1]`, `[2]`, ...) and optional highlight boxes over
 * interactive screen controls for voice-driven `show numbers` -> `tap number 3`.
 */
class NumberBadgesView(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private val winLoc = IntArray(2)
    private var badges: List<NumberBadgeItem> = emptyList()
    private var highlightRect: RectF? = null
    private var highlightLabel: String = ""

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * d
        color = Color.parseColor("#B300F0FF")
    }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#EB06162A")
    }
    private val pillBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * d
        color = Color.parseColor("#FF00F0FF")
    }
    private val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFE9FFFF")
        textSize = 11.5f * d
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()
    private val pill = RectF()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    fun setBadges(items: List<NumberBadgeItem>) {
        badges = items
        visibility = if (items.isEmpty() && highlightRect == null) GONE else VISIBLE
        invalidate()
    }

    fun setHighlight(left: Float, top: Float, right: Float, bottom: Float, label: String = "") {
        highlightRect = RectF(left, top, right, bottom)
        highlightLabel = label
        visibility = VISIBLE
        invalidate()
    }

    fun clearAll() {
        badges = emptyList()
        highlightRect = null
        highlightLabel = ""
        visibility = GONE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        getLocationOnScreen(winLoc)
        val ox = winLoc[0].toFloat()
        val oy = winLoc[1].toFloat()

        highlightRect?.let { r ->
            rect.set(r.left - ox, r.top - oy, r.right - ox, r.bottom - oy)
            boxPaint.color = Color.parseColor("#FF00F0FF")
            boxPaint.strokeWidth = 3.0f * d
            canvas.drawRoundRect(rect, 10f * d, 10f * d, boxPaint)
            if (highlightLabel.isNotBlank()) {
                val tw = numPaint.measureText(highlightLabel) + 16f * d
                val th = 22f * d
                pill.set(rect.left, (rect.top - th - 4f * d).coerceAtLeast(4f * d), rect.left + tw, (rect.top - 4f * d).coerceAtLeast(4f * d + th))
                canvas.drawRoundRect(pill, 11f * d, 11f * d, pillPaint)
                canvas.drawRoundRect(pill, 11f * d, 11f * d, pillBorder)
                val ty = pill.centerY() - (numPaint.descent() + numPaint.ascent()) * 0.5f
                canvas.drawText(highlightLabel, pill.centerX(), ty, numPaint)
            }
        }

        boxPaint.color = Color.parseColor("#7738BDF8")
        boxPaint.strokeWidth = 1.4f * d
        for (b in badges) {
            rect.set(b.left - ox, b.top - oy, b.right - ox, b.bottom - oy)
            canvas.drawRoundRect(rect, 6f * d, 6f * d, boxPaint)
            val txt = b.number.toString()
            val pw = maxOf(22f * d, numPaint.measureText(txt) + 10f * d)
            val ph = 20f * d
            val px = rect.left.coerceIn(2f * d, maxOf(2f * d, width - pw - 2f * d))
            val py = rect.top.coerceIn(2f * d, maxOf(2f * d, height - ph - 2f * d))
            pill.set(px, py, px + pw, py + ph)
            canvas.drawRoundRect(pill, ph / 2f, ph / 2f, pillPaint)
            canvas.drawRoundRect(pill, ph / 2f, ph / 2f, pillBorder)
            val ty = pill.centerY() - (numPaint.descent() + numPaint.ascent()) * 0.5f
            canvas.drawText(txt, pill.centerX(), ty, numPaint)
        }
    }
}
