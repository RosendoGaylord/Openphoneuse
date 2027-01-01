package com.phoneuse.ui.chat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.phoneuse.livevoice.HomeGeminiLiveSession
import com.phoneuse.livevoice.LiveConnectionState
import com.phoneuse.livevoice.LiveOrbState
import com.phoneuse.livevoice.LiveVoicePrefs
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.pu
import com.phoneuse.voice.LiveVoiceService
import com.phoneuse.voice.VoiceCaptionBubble
import com.phoneuse.voice.VoiceOrb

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
    val livePrefs = remember(context) { LiveVoicePrefs(context) }
    val savedGeminiKey by com.phoneuse.app.AppGraph.settings
        .providerKey(com.phoneuse.app.AuthMode.GEMINI)
        .collectAsState(initial = "")
    val geminiUi by HomeGeminiLiveSession.state.collectAsState()
    val geminiActive = HomeGeminiLiveSession.isActiveState(geminiUi)
    val classicActive = phase.isNotEmpty()
    val active = geminiActive || classicActive

    fun allowed(name: String) = context.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED
    fun effectiveGeminiKey() = savedGeminiKey.trim().ifEmpty { livePrefs.geminiApiKey.trim() }
    fun shouldUseGeminiLive() = livePrefs.useGeminiLiveForHomeVoice && effectiveGeminiKey().isNotBlank()

    fun begin() {
        if (!available || active) return
        if (!allowed(Manifest.permission.RECORD_AUDIO)) {
            Toast.makeText(context, "Allow microphone access to start voice", Toast.LENGTH_SHORT).show()
            return
        }
        // 1-tap in-place Gemini Live directly on Home Screen (no separate page jump!).
        if (shouldUseGeminiLive()) {
            HomeGeminiLiveSession.start(context, effectiveGeminiKey())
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
    val state = when {
        geminiActive -> when {
            geminiUi.connectionState == LiveConnectionState.CONNECTING -> "Connecting"
            geminiUi.connectionState == LiveConnectionState.RECONNECTING -> "Reconnecting"
            geminiUi.orbState == LiveOrbState.SPEAKING -> "Speaking"
            geminiUi.orbState == LiveOrbState.THINKING -> "Thinking"
            else -> "Listening"
        }
        talking && phase == "Working" -> "Speaking"
        else -> phase
    }
    val roomy = large && !geminiActive &&
        androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp >= 600 &&
        WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) == 0
    val label = if (active) "End voice" else "Start voice"
    val ink = if (c.dark) voiceTint(state) else c.accentText

    fun toggle() {
        when {
            geminiActive -> HomeGeminiLiveSession.stop()
            classicActive -> context.stopService(Intent(context, LiveVoiceService::class.java))
            else -> {
                val missing = mutableListOf<String>()
                if (!allowed(Manifest.permission.RECORD_AUDIO)) missing.add(Manifest.permission.RECORD_AUDIO)
                if (!shouldUseGeminiLive() && Build.VERSION.SDK_INT >= 33 && !allowed(Manifest.permission.POST_NOTIFICATIONS)) {
                    missing.add(Manifest.permission.POST_NOTIFICATIONS)
                }
                if (missing.isEmpty()) begin() else permissions.launch(missing.toTypedArray())
            }
        }
    }

    val connected by com.phoneuse.service.PhoneUseAccessibilityService.connected.collectAsState()
    val failed by LiveVoiceService.islandFailed.collectAsState()

    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (geminiActive) {
            val ttsBadge = geminiUi.activeVoiceLabel.ifBlank { livePrefs.voiceMode.label }
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(c.surface)
                    .border(1.dp, c.line, RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${geminiUi.activeModel.ifBlank { "gemini-3.8-live" }} · TTS: $ttsBadge",
                        color = c.textSub,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                    )
                    if (onOpenGeminiLive != null) {
                        Text(
                            "Full view",
                            color = c.accentText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.clickable { onOpenGeminiLive() },
                        )
                    }
                }
                if (geminiUi.userTranscript.isNotBlank()) {
                    Text("You: ${geminiUi.userTranscript}", color = c.textSub, fontSize = 12.sp, maxLines = 2)
                }
                Text(
                    geminiUi.assistantTranscript.ifBlank { "Listening… speak naturally in Bengali, Hindi or English." },
                    color = c.text,
                    fontSize = 13.sp,
                    maxLines = 3,
                )
            }
            Spacer(Modifier.height(6.dp))
        }

        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.clip(RoundedCornerShape(32.dp))
                    .clickable(enabled = active || available, role = Role.Button, onClickLabel = label) { toggle() }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                AndroidView(
                    factory = { VoiceOrb(it) },
                    update = { it.invalidate() },
                    modifier = Modifier.size(if (roomy) 122.dp else 64.dp),
                )
                Text(
                    if (active) "$state · End voice" else label,
                    color = ink,
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            }
            if (classicActive && talking) {
                androidx.compose.material3.IconButton(
                    onClick = { com.phoneuse.app.ReadAloud.stop() },
                    modifier = Modifier.align(Alignment.CenterEnd).background(c.surface, RoundedCornerShape(24.dp)),
                ) {
                    Icon(PuIcons.Close, "Interrupt reply", tint = c.text)
                }
            }
        }

        if (geminiActive) {
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = { HomeGeminiLiveSession.setMuted(!geminiUi.muted) },
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                ) {
                    Text(if (geminiUi.muted) "Unmute" else "Mute", color = c.text, fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = { HomeGeminiLiveSession.interruptPlayback() },
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                ) {
                    Text("Stop AI", color = c.text, fontSize = 12.sp)
                }
            }
        } else {
            val recognition by com.phoneuse.voice.SpeechReports.shared.snapshot.collectAsState()
            VoiceCaptionBubble(
                if (classicActive && caption.text.isNotBlank() && !phase.startsWith("Standby") && phase != "Paused") caption.text else null,
                badge = if (classicActive) recognition.badge(state) else null,
            )
            if (classicActive && (!connected || failed)) {
                androidx.compose.material3.TextButton(onClick = {
                    runCatching { context.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                        .onFailure { Toast.makeText(context, "Open Accessibility in phone settings", Toast.LENGTH_SHORT).show() }
                }) {
                    Text(
                        if (!connected) "Enable Luimas Accessibility for Voice Robot"
                        else "Voice Robot unavailable · Check Accessibility",
                        color = c.accentText,
                        fontSize = 13.sp,
                    )
                }
            }
        }
    }
}

private fun voiceTint(label: String) = when {
    label == "Working" || label == "Thinking" || label == "Connecting" || label == "Reconnecting" -> Color(0xFFFFBA89)
    label == "Speaking" -> Color(0xFFC8AEFF)
    label == "Paused" || label.startsWith("Standby") -> Color(0xFFABBAD4)
    label.isEmpty() -> Color(0xFFA998FF)
    else -> Color(0xFF61E8F3)
}
