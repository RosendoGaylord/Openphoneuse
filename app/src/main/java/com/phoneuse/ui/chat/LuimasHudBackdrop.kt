package com.phoneuse.ui.chat

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp

/**
 * Deep, calm, futuristic pure-Compose **Luimas HUD Backdrop**:
 * - Dim OLED-friendly tinted base (`#050C18` Cyan / `#0F0904` Amber / `#14060C` Crimson)
 * - Soft subtle ambient top & bottom glow (never glaring)
 * - **Static** 38dp wire grid (`alpha = 0.055`) — never drifts/scrolls
 * - Optional slow-traveling light pulses gliding quietly along the grid wires (circuit-board look)
 * - 4 delicate corner HUD brackets neatly framing below the top bar and above the bottom dock
 */
@Composable
internal fun LuimasHudBackdrop(
    bgColor: Color,
    accentColor: Color,
    modifier: Modifier = Modifier,
    ambientPulses: Boolean = true,
) {
    val p1: Float
    val p2: Float
    val p3: Float
    if (ambientPulses) {
        val transition = rememberInfiniteTransition(label = "hudPulses")
        val a1 by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(11_000, easing = LinearEasing), RepeatMode.Restart),
            label = "pulse1",
        )
        val a2 by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(14_500, easing = LinearEasing), RepeatMode.Restart),
            label = "pulse2",
        )
        val a3 by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(17_000, easing = LinearEasing), RepeatMode.Restart),
            label = "pulse3",
        )
        p1 = a1; p2 = a2; p3 = a3
    } else {
        p1 = 0f; p2 = 0f; p3 = 0f
    }

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        // 1. Deep dim theme base
        drawRect(color = bgColor)

        // 2. Subtle ambient top & bottom glows (soft & calm)
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(accentColor.copy(alpha = 0.13f), Color.Transparent),
                center = Offset(w * 0.5f, 0f),
                radius = maxOf(w, h) * 0.52f,
            ),
        )
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(accentColor.copy(alpha = 0.11f), Color.Transparent),
                center = Offset(w * 0.5f, h),
                radius = maxOf(w, h) * 0.50f,
            ),
        )

        // 3. STATIC 38dp delicate wire grid (no drifting/scrolling)
        val step = 38.dp.toPx()
        val gridColor = accentColor.copy(alpha = 0.055f)
        val strokeW = 1.dp.toPx()
        val cols = (w / step).toInt()
        val rows = (h / step).toInt()

        for (i in 0..cols) {
            val x = i * step
            drawLine(color = gridColor, start = Offset(x, 0f), end = Offset(x, h), strokeWidth = strokeW)
        }
        for (j in 0..rows) {
            val y = j * step
            drawLine(color = gridColor, start = Offset(0f, y), end = Offset(w, y), strokeWidth = strokeW)
        }

        // 4. Slow tiny glowing light pulses gliding along the static grid wires
        val tail = step * 2.1f
        val beadR = 2.0.dp.toPx()
        val pulseW = 1.4.dp.toPx()

        fun drawHPulse(rowIdx: Int, progress: Float, reverse: Boolean) {
            if (rowIdx !in 1 until rows) return
            val y = rowIdx * step
            val headX = if (reverse) (1f - progress) * (w + tail) - tail * 0.5f else progress * (w + tail) - tail * 0.5f
            val tailX = if (reverse) headX + tail else headX - tail
            drawLine(
                brush = Brush.linearGradient(
                    colors = listOf(Color.Transparent, accentColor.copy(alpha = 0.55f)),
                    start = Offset(tailX, y),
                    end = Offset(headX, y),
                ),
                start = Offset(tailX, y),
                end = Offset(headX, y),
                strokeWidth = pulseW,
                cap = StrokeCap.Round,
            )
            drawCircle(color = accentColor.copy(alpha = 0.85f), radius = beadR, center = Offset(headX, y))
            drawCircle(color = accentColor.copy(alpha = 0.22f), radius = beadR * 3.0f, center = Offset(headX, y))
        }

        fun drawVPulse(colIdx: Int, progress: Float, reverse: Boolean) {
            if (colIdx !in 1 until cols) return
            val x = colIdx * step
            val headY = if (reverse) (1f - progress) * (h + tail) - tail * 0.5f else progress * (h + tail) - tail * 0.5f
            val tailY = if (reverse) headY + tail else headY - tail
            drawLine(
                brush = Brush.linearGradient(
                    colors = listOf(Color.Transparent, accentColor.copy(alpha = 0.45f)),
                    start = Offset(x, tailY),
                    end = Offset(x, headY),
                ),
                start = Offset(x, tailY),
                end = Offset(x, headY),
                strokeWidth = pulseW,
                cap = StrokeCap.Round,
            )
            drawCircle(color = accentColor.copy(alpha = 0.78f), radius = beadR * 0.9f, center = Offset(x, headY))
            drawCircle(color = accentColor.copy(alpha = 0.18f), radius = beadR * 2.6f, center = Offset(x, headY))
        }

        if (ambientPulses) {
            drawHPulse((rows * 0.22f).toInt(), p1, reverse = false)
            drawHPulse((rows * 0.58f).toInt(), p2, reverse = true)
            drawHPulse((rows * 0.78f).toInt(), (p3 + 0.35f) % 1f, reverse = false)
            drawVPulse((cols * 0.24f).toInt(), (p2 + 0.20f) % 1f, reverse = false)
            drawVPulse((cols * 0.76f).toInt(), (p1 + 0.55f) % 1f, reverse = true)
        }

        // Gentle outer tint so edges stay sleek & dim
        drawRect(
            brush = Brush.radialGradient(
                0.0f to Color.Transparent,
                0.55f to Color.Transparent,
                1.0f to bgColor.copy(alpha = 0.48f),
                center = Offset(w * 0.5f, h * 0.5f),
                radius = maxOf(w, h) * 0.74f,
            ),
        )

        // 5. Four delicate corner brackets framed cleanly outside content between top bar and bottom dock
        val sidePad = 8.dp.toPx()
        val topPad = 60.dp.toPx()
        val bottomPad = 82.dp.toPx()
        val len = 18.dp.toPx()
        val bracketStroke = 1.4.dp.toPx()
        val bracketColor = accentColor.copy(alpha = 0.48f)

        // Top-left
        drawLine(bracketColor, Offset(sidePad, topPad), Offset(sidePad + len, topPad), bracketStroke, StrokeCap.Round)
        drawLine(bracketColor, Offset(sidePad, topPad), Offset(sidePad, topPad + len), bracketStroke, StrokeCap.Round)
        // Top-right
        drawLine(bracketColor, Offset(w - sidePad, topPad), Offset(w - sidePad - len, topPad), bracketStroke, StrokeCap.Round)
        drawLine(bracketColor, Offset(w - sidePad, topPad), Offset(w - sidePad, topPad + len), bracketStroke, StrokeCap.Round)
        // Bottom-left
        drawLine(bracketColor, Offset(sidePad, h - bottomPad), Offset(sidePad + len, h - bottomPad), bracketStroke, StrokeCap.Round)
        drawLine(bracketColor, Offset(sidePad, h - bottomPad), Offset(sidePad, h - bottomPad - len), bracketStroke, StrokeCap.Round)
        // Bottom-right
        drawLine(bracketColor, Offset(w - sidePad, h - bottomPad), Offset(w - sidePad - len, h - bottomPad), bracketStroke, StrokeCap.Round)
        drawLine(bracketColor, Offset(w - sidePad, h - bottomPad), Offset(w - sidePad, h - bottomPad - len), bracketStroke, StrokeCap.Round)
    }
}
