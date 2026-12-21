package com.phoneuse.voice

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Same compact treatment in the in-app voice bar and the task robot dock. */
@Composable
internal fun VoiceCaptionBubble(text: String?, modifier: Modifier = Modifier, badge: String? = null) {
    AnimatedVisibility(!text.isNullOrEmpty() || badge != null, modifier = modifier, enter = fadeIn(), exit = fadeOut()) {
        val shape = RoundedCornerShape(13.dp)
        androidx.compose.foundation.layout.Column(
            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
            modifier = Modifier.widthIn(max = 200.dp)
                .background(Color(0xEE1B1C32), shape)
                .border(1.dp, Color(0xFF8273CB), shape)
                .padding(horizontal = 10.dp, vertical = 5.dp),
        ) {
            if (badge != null) Text(badge, color = Color(0xFFAFF3DC), fontSize = 11.sp, lineHeight = 14.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            if (!text.isNullOrEmpty()) Text(text, color = Color(0xFFF1EDFF), fontSize = 12.sp, lineHeight = 16.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        }
    }
}
