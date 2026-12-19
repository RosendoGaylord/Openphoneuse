package com.phoneuse.ui.chat

import android.Manifest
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
internal fun LiveVoiceBar(current: Long?, phase: String, available: Boolean) {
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
            if (active) context.stopService(Intent(context, LiveVoiceService::class.java))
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
        Icon(PuIcons.Mic, null, Modifier.size(20.dp), tint = c.accentText)
        Text(if (active) phase else "Voice chat", Modifier.weight(1f), color = c.text, fontSize = 15.sp)
        Text(if (active) "End voice" else if (available) "Start" else "Busy",
            color = if (active) c.danger else c.accentText, fontSize = 14.sp)
    }
}
