package com.phoneuse.ui.chat

import android.Manifest
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import com.phoneuse.voice.VoiceOrb
import com.phoneuse.voice.VoiceCaptionBubble
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.pu
import com.phoneuse.voice.LiveVoiceService

@Composable
internal fun LiveVoiceBar(
    current: Long?,
    phase: String,
    available: Boolean,
    large: Boolean,
    onOpenGeminiLive: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val c = pu
    val active = phase.isNotEmpty()
    val livePrefs = remember(context) { com.phoneuse.livevoice.LiveVoicePrefs(context) }
    val savedGeminiKey by com.phoneuse.app.AppGraph.settings
        .providerKey(com.phoneuse.app.AuthMode.GEMINI)
        .collectAsState(initial = "")
    fun allowed(name: String) = context.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED
    fun begin() {
        if (!available || active) return
        if (!allowed(Manifest.permission.RECORD_AUDIO)) {
            Toast.makeText(context, "Allow microphone access to start voice", Toast.LENGTH_SHORT).show()
            return
        }
        val canUseGeminiLive = onOpenGeminiLive != null &&
            livePrefs.useGeminiLiveForHomeVoice &&
            (savedGeminiKey.isNotBlank() || livePrefs.geminiApiKey.isNotBlank())
        if (canUseGeminiLive) {
            onOpenGeminiLive?.invoke()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && !allowed(Manifest.permission.POST_NOTIFICATIONS)) {
            Toast.makeText(context, "Allow notifications for the End voice control", Toast.LENGTH_LONG).show()
            return
        }
        try {
            context.startForegroundService(Intent(context, LiveVoiceService::class.java).putExtra("chat", current ?: -1L))
        } catch (_: RuntimeException) {
            Toast.makeText(context, "Could not start voice. Try again in the app.", Toast.LENGTH_SHORT).show()
        }
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { begin() }
    val talking by com.phoneuse.app.ReadAloud.speaking.collectAsState()
    val caption by LiveVoiceService.caption.collectAsState()
    val state = if (talking && phase == "Working") "Speaking" else phase
    val roomy = large && androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp >= 600 &&
        WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) == 0
    val label = if (active) "End voice" else "Start voice"
    val ink = if (c.dark) voiceTint(state) else c.accentText
    fun toggle() {
        if (active) {
            context.stopService(Intent(context, LiveVoiceService::class.java))
        } else {
            val missing = mutableListOf<String>()
            if (!allowed(Manifest.permission.RECORD_AUDIO)) missing.add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33 && !allowed(Manifest.permission.POST_NOTIFICATIONS)) {
                missing.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (missing.isEmpty()) begin() else permissions.launch(missing.toTypedArray())
        }
    }
    val connected by com.phoneuse.service.PhoneUseAccessibilityService.connected.collectAsState()
    val failed by LiveVoiceService.islandFailed.collectAsState()
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.clip(RoundedCornerShape(32.dp))
                .clickable(enabled = active || available, role = Role.Button, onClickLabel = label) { toggle() }
                .padding(horizontal = 8.dp, vertical = 3.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AndroidView(factory = { VoiceOrb(it) }, update = { it.invalidate() },
                modifier = Modifier.size(if (roomy) 122.dp else 64.dp))
            Text(if (active) "$state · End voice" else label, color = ink,
                fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 18.sp)
        }
        if (active && talking) {
            androidx.compose.material3.IconButton(
                onClick = { com.phoneuse.app.ReadAloud.stop() },
                modifier = Modifier.align(Alignment.CenterEnd).background(c.surface, RoundedCornerShape(24.dp)),
            ) {
                Icon(PuIcons.Close, "Interrupt reply", tint = c.text)
            }
        }
    }
    val recognition by com.phoneuse.voice.SpeechReports.shared.snapshot.collectAsState()
    VoiceCaptionBubble(
        if (active && caption.text.isNotBlank() && !phase.startsWith("Standby") && phase != "Paused") caption.text else null,
        badge = if (active) recognition.badge(state) else null,
    )
    if (active && (!connected || failed)) {
        androidx.compose.material3.TextButton(onClick = {
            runCatching { context.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .onFailure { Toast.makeText(context, "Open Accessibility in phone settings", Toast.LENGTH_SHORT).show() }
        }) {
            Text(if (!connected) "Enable Luimas Accessibility for Voice Robot"
                else "Voice Robot unavailable · Check Accessibility", color = c.accentText, fontSize = 13.sp)
        }
    }
    }
}

private fun voiceTint(label: String) = when {
    label == "Working" || label == "Thinking" -> Color(0xFFFFBA89)
    label == "Speaking" -> Color(0xFFC8AEFF)
    label == "Paused" || label.startsWith("Standby") -> Color(0xFFABBAD4)
    label.isEmpty() -> Color(0xFFA998FF)
    else -> Color(0xFF61E8F3)
}
