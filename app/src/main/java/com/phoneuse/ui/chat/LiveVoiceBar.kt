package com.phoneuse.ui.chat

import android.Manifest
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
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
        .clip(RoundedCornerShape(24.dp)).background(if (active) c.accentSoft else c.surface)
        .clickable(enabled = active || available, role = Role.Button) {
            if (active) expand()
            else {
                val missing = mutableListOf<String>()
                if (!allowed(Manifest.permission.RECORD_AUDIO)) missing.add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= 33 && !allowed(Manifest.permission.POST_NOTIFICATIONS)) {
                    missing.add(Manifest.permission.POST_NOTIFICATIONS)
                }
                if (missing.isEmpty()) begin() else permissions.launch(missing.toTypedArray())
            }
        }.heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (active) AndroidView(factory = { VoiceOrb(it) }, modifier = Modifier.size(36.dp))
        else Icon(PuIcons.Mic, null, Modifier.size(20.dp), tint = c.accentText)
        Text(if (active) "Voice on · $phase" else "Voice chat · Off", Modifier.weight(1f), color = c.text, fontSize = 15.sp)
        Text(if (active) "End voice" else if (available) "Start" else "Busy",
            color = if (active) c.danger else c.accentText, fontSize = 14.sp,
            modifier = if (active) Modifier.clickable(role = Role.Button) { context.stopService(Intent(context, LiveVoiceService::class.java)) }.padding(vertical = 12.dp) else Modifier)
    }
}

@Composable
internal fun VoicePanel(phase: String, minimize: () -> Unit) {
    val context = LocalContext.current
    val speaking by com.phoneuse.app.ReadAloud.speaking.collectAsState()
    val label = if (speaking && phase == "Working") "Speaking" else phase
    val tint = when (label) {
        "Working" -> Color(0xFFFFAA87)
        "Speaking" -> Color(0xFFCBB4FF)
        else -> Color(0xFF61E8F3)
    }
    Dialog(onDismissRequest = minimize, properties = DialogProperties(
        usePlatformDefaultWidth = false, dismissOnClickOutside = false,
    )) {
        Column(Modifier.fillMaxSize().background(Color(0xFF070B16)).safeDrawingPadding()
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
            Text(if (label == "Paused") "Paused · listening for Continue" else label, color = tint, fontSize = 18.sp)
            if (speaking) {
                androidx.compose.material3.TextButton(onClick = { com.phoneuse.app.ReadAloud.stop() }) {
                    Text("Interrupt reply", color = Color.White)
                }
            }
            Spacer(Modifier.height(26.dp))
            Text("End voice", Modifier.clip(RoundedCornerShape(32.dp)).background(Color(0xFF50232F))
                .clickable(role = Role.Button) { context.stopService(Intent(context, LiveVoiceService::class.java)) }
                .padding(horizontal = 36.dp, vertical = 17.dp), color = Color(0xFFFFC8CF), fontSize = 17.sp)
            Spacer(Modifier.height(12.dp))
        }
    }
}
