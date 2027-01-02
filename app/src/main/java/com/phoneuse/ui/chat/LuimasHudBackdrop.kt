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
 * Lightweight pure-Compose **Luimas Futuristic AI HUD** backdrop taken strictly from the user's
 * HTML reference:
 * - Deep theme base (`#050912` Cyan / `#0E0803` Amber / `#15070C` Crimson)
 * - Soft ambient top & bottom radial glow
 * - Subtle slow-drifting 38dp micro-grid fading gently toward the edges
 * - 4 delicate glowing corner HUD brackets (`tl`, `tr`, `bl`, `br`)
 *
 * Leaves all existing buttons and the 3D Aether Core completely untouched on top.
 */
@Composable
internal fun LuimasHudBackdrop(
    bgColor: Color,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "hudGrid")
    val drift by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 26_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "gridDrift",
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        // 1. Base obsidian theme color
        drawRect(color = bgColor)

        // 2. Ambient top & bottom radial glow
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(accentColor.copy(alpha = 0.14f), Color.Transparent),
                center = Offset(w * 0.5f, 0f),
                radius = maxOf(w, h) * 0.58f,
            ),
        )
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(accentColor.copy(alpha = 0.14f), Color.Transparent),
                center = Offset(w * 0.5f, h),
                radius = maxOf(w, h) * 0.54f,
            ),
        )

        // 3. Animated 38dp micro-grid
        val step = 38.dp.toPx()
        val ox = drift * step
        val oy = drift * step
        val gridColor = accentColor.copy(alpha = 0.055f)
        val strokeW = 1.dp.toPx()

        var x = -step + ox
        while (x <= w + step) {
            drawLine(
                color = gridColor,
                start = Offset(x, 0f),
                end = Offset(x, h),
                strokeWidth = strokeW,
            )
            x += step
        }
        var y = -step + oy
        while (y <= h + step) {
            drawLine(
                color = gridColor,
                start = Offset(0f, y),
                end = Offset(w, y),
                strokeWidth = strokeW,
            )
            y += step
        }

        // Soft elliptical vignette fading grid gently toward outer edges
        drawRect(
            brush = Brush.radialGradient(
                0.0f to Color.Transparent,
                0.45f to Color.Transparent,
                0.92f to bgColor.copy(alpha = 0.65f),
                1.0f to bgColor.copy(alpha = 0.90f),
                center = Offset(w * 0.5f, h * 0.5f),
                radius = maxOf(w, h) * 0.68f,
            ),
        )

        // 4. Four delicate glowing corner HUD brackets
        val pad = 14.dp.toPx()
        val len = 18.dp.toPx()
        val bracketStroke = 1.5.dp.toPx()
        val bracketColor = accentColor.copy(alpha = 0.55f)

        // Top-left
        drawLine(bracketColor, Offset(pad, pad), Offset(pad + len, pad), bracketStroke, StrokeCap.Round)
        drawLine(bracketColor, Offset(pad, pad), Offset(pad, pad + len), bracketStroke, StrokeCap.Round)
        // Top-right
        drawLine(bracketColor, Offset(w - pad, pad), Offset(w - pad - len, pad), bracketStroke, StrokeCap.Round)
        drawLine(bracketColor, Offset(w - pad, pad), Offset(w - pad, pad + len), bracketStroke, StrokeCap.Round)
        // Bottom-left
        drawLine(bracketColor, Offset(pad, h - pad), Offset(pad + len, h - pad), bracketStroke, StrokeCap.Round)
        drawLine(bracketColor, Offset(pad, h - pad), Offset(pad, h - pad - len), bracketStroke, StrokeCap.Round)
        // Bottom-right
        drawLine(bracketColor, Offset(w - pad, h - pad), Offset(w - pad - len, h - pad), bracketStroke, StrokeCap.Round)
        drawLine(bracketColor, Offset(w - pad, h - pad), Offset(w - pad, h - pad - len), bracketStroke, StrokeCap.Round)
    }
}
