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
 * Rich, luminous pure-Compose **Luimas Futuristic AI HUD** backdrop:
 * - Deep tinted theme base (`#081426` Cyan / `#1B1006` Amber / `#1E0810` Crimson)
 * - Soft ambient top, bottom & center radial glow so the background never looks flat black
 * - Crisp drifting 38dp micro-grid running seamlessly BEHIND the transparent 3D Aether Core
 * - 4 glowing corner HUD brackets neatly framing below the top bar and above the bottom dock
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

        // 1. Rich deep theme base
        drawRect(color = bgColor)

        // 2. Ambient top, bottom & subtle center radial glows
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(accentColor.copy(alpha = 0.24f), Color.Transparent),
                center = Offset(w * 0.5f, 0f),
                radius = maxOf(w, h) * 0.56f,
            ),
        )
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(accentColor.copy(alpha = 0.22f), Color.Transparent),
                center = Offset(w * 0.5f, h),
                radius = maxOf(w, h) * 0.54f,
            ),
        )
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(accentColor.copy(alpha = 0.08f), Color.Transparent),
                center = Offset(w * 0.5f, h * 0.56f),
                radius = minOf(w, h) * 0.72f,
            ),
        )

        // 3. Animated 38dp micro-grid
        val step = 38.dp.toPx()
        val ox = drift * step
        val oy = drift * step
        val gridColor = accentColor.copy(alpha = 0.095f)
        val strokeW = 1.dp.toPx()

        var x = -step + ox
        while (x <= w + step) {
            drawLine(color = gridColor, start = Offset(x, 0f), end = Offset(x, h), strokeWidth = strokeW)
            x += step
        }
        var y = -step + oy
        while (y <= h + step) {
            drawLine(color = gridColor, start = Offset(0f, y), end = Offset(w, y), strokeWidth = strokeW)
            y += step
        }

        // Gentle outer tint (keeps edges luminous, never crushes to pure black)
        drawRect(
            brush = Brush.radialGradient(
                0.0f to Color.Transparent,
                0.62f to Color.Transparent,
                1.0f to bgColor.copy(alpha = 0.35f),
                center = Offset(w * 0.5f, h * 0.5f),
                radius = maxOf(w, h) * 0.75f,
            ),
        )

        // 4. Four glowing corner brackets framed cleanly between top bar and bottom dock
        val sidePad = 14.dp.toPx()
        val topPad = 68.dp.toPx()
        val bottomPad = 86.dp.toPx()
        val len = 18.dp.toPx()
        val bracketStroke = 1.5.dp.toPx()
        val bracketColor = accentColor.copy(alpha = 0.62f)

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
