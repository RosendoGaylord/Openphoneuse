package com.phoneuse.voice

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.app.ReadAloud
import com.phoneuse.ui.theme.pu

@Composable
internal fun VoiceStudioDialog(close: () -> Unit) {
    val c = pu
    var tabIndex by remember { mutableStateOf(0) } // 0 = Mithi Tiny, 1 = Kokoro, 2 = TinyASR STT
    val speaking by ReadAloud.speaking.collectAsState()
    var ownsPreview by remember { mutableStateOf(false) }
    LaunchedEffect(speaking) { if (!speaking) ownsPreview = false }
    fun stopPreview() {
        if (ownsPreview) ReadAloud.stop()
        ownsPreview = false
    }
    fun dismiss() {
        stopPreview()
        com.phoneuse.tinyasr.TinyAsrEngine.cancel()
        close()
    }
    androidx.compose.ui.window.Dialog(
        onDismissRequest = { dismiss() },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
    ) {
        androidx.compose.material3.Surface(Modifier.fillMaxSize(), color = c.surface) {
            Column(Modifier.systemBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Voice Studio", Modifier.weight(1f), color = c.text, fontSize = 23.sp)
                    TextButton(onClick = { dismiss() }) { Text("Done") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0 to "Mithi Tiny", 1 to "Kokoro", 2 to "TinyASR STT").forEach { (tab, label) ->
                        androidx.compose.material3.FilterChip(
                            selected = tabIndex == tab, modifier = Modifier.weight(1f),
                            onClick = { if (tabIndex != tab) { stopPreview(); tabIndex = tab } },
                            label = { Text(label, maxLines = 1, fontSize = 12.sp) })
                    }
                }
                androidx.compose.runtime.key(tabIndex) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 10.dp)) {
                        when (tabIndex) {
                            0 -> MithiOptions { ownsPreview = true }
                            1 -> KokoroOptions { ownsPreview = true }
                            else -> com.phoneuse.tinyasr.TinyAsrTab()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun KokoroOptions(onPreview: () -> Unit) {
    val context = LocalContext.current
    val c = pu
    val pack by KokoroPack.state.collectAsState()
    val speaking by ReadAloud.speaking.collectAsState()
    var selected by remember { mutableStateOf(KokoroPack.selected(context)) }
    var preview by remember { mutableStateOf<Int?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { KokoroPack.refresh(context) }
    LaunchedEffect(speaking) { if (!speaking) preview = null }
    LaunchedEffect(pack.phase) {
        if (pack.phase == KokoroPack.Phase.NOT_INSTALLED) selected = KokoroPolicy.SYSTEM
    }
    val installed = KokoroPack.ready(context) && pack.phase != KokoroPack.Phase.REMOVING
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (installed) "English · Installed" else "English · 132.4 MB", color = c.textSub)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = selected == KokoroPolicy.SYSTEM || !installed, enabled = !pack.busy, onClick = {
                KokoroPack.select(context, KokoroPolicy.SYSTEM)
                selected = KokoroPolicy.SYSTEM
                preview = null
            })
            Column {
                Text("Use default voice", color = c.text)
                Text("Android TTS or Mithi when selected", color = c.textSub, fontSize = 12.sp)
            }
        }
        when (pack.phase) {
            KokoroPack.Phase.DOWNLOADING -> {
                LinearProgressIndicator(progress = { pack.percent / 100f }, modifier = Modifier.fillMaxWidth())
                Text("Downloading · ${pack.percent}%", color = c.text)
                TextButton(onClick = { KokoroPack.cancel() }) { Text("Cancel") }
            }
            KokoroPack.Phase.INSTALLING -> {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text("Verifying and installing…", color = c.text)
                TextButton(onClick = { KokoroPack.cancel() }) { Text("Cancel") }
            }
            KokoroPack.Phase.REMOVING -> Text("Removing voice pack…", color = c.textSub)
            else -> {
                pack.error?.let { Text(it, color = c.textSub, fontSize = 13.sp) }
                if (!installed) {
                    Button(onClick = { KokoroPack.download(context) }) { Text("Download voice pack") }
                } else {
                    var mode by remember { mutableStateOf(KokoroSpeech.mode(context)) }
                    val status by KokoroSpeech.status.collectAsState()
                    Text("Kokoro processing", color = c.text)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        listOf("CPU", "NNAPI", "Auto").forEach { option ->
                            TextButton(enabled = !speaking, onClick = {
                                KokoroSpeech.select(context, option)
                                mode = option
                            }) {
                                Text(if (mode == option) "✓ $option" else option)
                            }
                        }
                    }
                    Text(when (mode) {
                        "Auto" -> "First use compares warm synthesis times. Tap Auto again to retest."
                        "NNAPI" -> "Experimental · Android chooses GPU, NPU or CPU. CPU fallback enabled."
                        else -> "Default · 4 CPU threads"
                    }, color = c.textSub, fontSize = 12.sp)
                    if (status.isNotEmpty()) Text(status, color = c.textSub, fontSize = 12.sp)
                    KokoroPolicy.voices.forEach { voice ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = selected == voice.id, onClick = {
                                KokoroPack.select(context, voice.id)
                                selected = voice.id
                                preview = null
                            })
                            Text(voice.label, Modifier.weight(1f), color = c.text)
                            TextButton(onClick = {
                                if (preview == voice.id && speaking) {
                                    ReadAloud.stop()
                                    preview = null
                                } else {
                                    onPreview()
                                    preview = voice.id
                                    ReadAloud.previewNatural(context, voice.id)
                                }
                            }) { Text(if (preview == voice.id && speaking) "Stop" else "Preview") }
                        }
                    }
                    TextButton(onClick = { confirmDelete = true }) { Text("Delete voice pack") }
                }
            }
        }

    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = c.surface,
            title = { Text("Delete voice pack?", color = c.text) },
            text = { Text("English will use Mithi if enabled, otherwise System voice. You can download the pack again.", color = c.textSub) },
            confirmButton = {
                TextButton(onClick = {
                    selected = KokoroPolicy.SYSTEM
                    preview = null
                    confirmDelete = false
                    KokoroPack.remove(context)
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}
