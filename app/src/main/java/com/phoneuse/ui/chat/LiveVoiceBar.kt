package com.phoneuse.ui.chat

import android.Manifest
import androidx.compose.foundation.border
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight


import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.phoneuse.voice.VoiceOrb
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
internal fun LiveVoiceBar(current: Long?, phase: String, available: Boolean, expand: () -> Unit) {
    val context = LocalContext.current
    val c = pu
    val active = phase.isNotEmpty()
    fun allowed(name: String) = context.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED
    fun begin() {
        if (!available || active) return
        if (!allowed(Manifest.permission.RECORD_AUDIO)) {
            Toast.makeText(context, "Allow microphone access to start voice", Toast.LENGTH_SHORT).show()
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
    val state = if (talking && phase == "Working") "Speaking" else phase
    val dark = c.surface.luminance() < .45f
    val accent = voiceTint(state)
    val ink = if (dark) accent else Color(0xFF303E86)
    val shape = RoundedCornerShape(22.dp)
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp)
        .clip(shape).background(c.surface)
        .background(Brush.horizontalGradient(listOf(accent.copy(alpha = if (active) .16f else .07f),
            Color(0xFF9275FF).copy(alpha = .045f))))
        .border(1.dp, accent.copy(alpha = if (active) .36f else .16f), shape)
        .clickable(enabled = active || available, role = Role.Button, onClickLabel = if (active) "Expand voice" else "Start voice") {
            if (active) expand()
            else {
                val missing = mutableListOf<String>()
                if (!allowed(Manifest.permission.RECORD_AUDIO)) missing.add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= 33 && !allowed(Manifest.permission.POST_NOTIFICATIONS)) {
                    missing.add(Manifest.permission.POST_NOTIFICATIONS)
                }
                if (missing.isEmpty()) begin() else permissions.launch(missing.toTypedArray())
            }
        }
        .heightIn(min = 64.dp).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AndroidView(factory = { VoiceOrb(it) }, update = { it.invalidate() }, modifier = Modifier.size(46.dp))
        Column(Modifier.weight(1f)) {
            Text(if (active) state else "Voice chat", color = c.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text(if (active) "Voice on" else "Off", color = if (active) ink else c.text.copy(alpha = .7f), fontSize = 12.sp)
        }
        val stop = Modifier.clip(RoundedCornerShape(28.dp))
        Box(if (active) stop.clickable(role = Role.Button) {
            context.stopService(Intent(context, LiveVoiceService::class.java))
        } else stop, contentAlignment = Alignment.Center) {
            Box(Modifier.heightIn(min = 48.dp).padding(vertical = 4.dp)
                .background(if (active) c.danger.copy(alpha = .12f) else if (available) Color(0xFF5148C8)
                    else c.text.copy(alpha = .09f), RoundedCornerShape(24.dp))
                .padding(horizontal = 16.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                Text(if (active) "End voice" else if (available) "Start" else "Busy",
                    color = if (active) c.danger else if (available) Color.White else c.text,
                    fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            }
        }
    }
}

private fun voiceTint(label: String) = when {
    label == "Working" -> Color(0xFFFFBA89)
    label == "Speaking" -> Color(0xFFC8AEFF)
    label == "Paused" || label.startsWith("Standby") -> Color(0xFFABBAD4)
    label.isEmpty() -> Color(0xFFA998FF)
    else -> Color(0xFF61E8F3)
}

@Composable
internal fun VoicePanel(phase: String, minimize: () -> Unit) {
    val context = LocalContext.current
    val speaking by com.phoneuse.app.ReadAloud.speaking.collectAsState()
    val label = if (speaking && phase == "Working") "Speaking" else phase
    val tint = voiceTint(label)
    Dialog(onDismissRequest = minimize, properties = DialogProperties(
        usePlatformDefaultWidth = false, dismissOnClickOutside = false,
    )) {
        Column(Modifier.fillMaxSize().background(Brush.radialGradient(listOf(
            androidx.compose.ui.graphics.lerp(Color(0xFF090D1B), tint, .14f), Color(0xFF060810)))).safeDrawingPadding()
            .padding(horizontal = 22.dp, vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(PuIcons.Mic, null, Modifier.size(20.dp), tint = tint)
                Text("Voice on", Modifier.weight(1f).padding(start = 8.dp), color = Color.White, fontSize = 16.sp)
                Text("Minimize", Modifier.clip(RoundedCornerShape(24.dp)).background(Color(0xFF192136))
                    .clickable(role = Role.Button, onClick = minimize).padding(horizontal = 18.dp, vertical = 14.dp),
                    color = Color.White, fontSize = 15.sp)
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                AndroidView(factory = { VoiceOrb(it) }, modifier = Modifier.sizeIn(maxWidth = 390.dp, maxHeight = 390.dp)
                    .fillMaxSize().aspectRatio(1f))
            }
            Text(if (label == "Paused") "Paused · listening for Continue" else label, color = tint, fontSize = 23.sp, fontWeight = FontWeight.Medium)
            Box(Modifier.heightIn(min = 52.dp), contentAlignment = Alignment.Center) {
            if (speaking) {
                androidx.compose.material3.TextButton(onClick = { com.phoneuse.app.ReadAloud.stop() }) {
                    Text("Interrupt reply", color = Color.White)
                }
            }
            }
            Spacer(Modifier.height(12.dp))
            Text("End voice", Modifier.clip(RoundedCornerShape(32.dp)).background(Color(0xFF50232F))
                .clickable(role = Role.Button) { context.stopService(Intent(context, LiveVoiceService::class.java)) }
                .padding(horizontal = 36.dp, vertical = 17.dp), color = Color(0xFFFFC8CF), fontSize = 17.sp)
            Spacer(Modifier.height(12.dp))
        }
    }
}
