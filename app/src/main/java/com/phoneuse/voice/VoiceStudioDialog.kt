package com.phoneuse.voice

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
    var mithiStudio by remember { mutableStateOf(false) }
    if (mithiStudio) {
        MithiStudioDialog { mithiStudio = false }
        return
    }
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
    fun dismiss() {
        if (preview != null) ReadAloud.stop()
        close()
    }
    AlertDialog(
        onDismissRequest = { dismiss() },
        containerColor = c.surface,
        title = { Text("Voice Studio", color = c.text) },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Choose how Luimas speaks. System voice remains available without a model.", color = c.textSub, fontSize = 13.sp)
                Button(onClick = {
                    if (preview != null) ReadAloud.stop()
                    mithiStudio = true
                }, modifier = Modifier.fillMaxWidth()) { Text("Mithi Tiny · 11 languages") }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = selected == KokoroPolicy.SYSTEM || !installed, enabled = !pack.busy, onClick = {
                        KokoroPack.select(context, KokoroPolicy.SYSTEM)
                        selected = KokoroPolicy.SYSTEM
                        preview = null
                    })
                    Column {
                        Text("System voice for English", color = c.text)
                        Text("Android TTS or Mithi when selected", color = c.textSub, fontSize = 12.sp)
                    }
                }
                Text("Kokoro 82M · Offline natural voices", color = c.text, fontSize = 16.sp)
                Text("English (US) · 4 voices · one 132.4 MB download. Other languages use Mithi when selected, otherwise System. Speech speed works with either engine; pitch is System only.",
                    color = c.textSub, fontSize = 12.sp)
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
                Text("Kokoro and sherpa-onnx are open source (Apache 2.0). Audio generation takes place on this device.", color = c.textSub, fontSize = 12.sp)
            }
        },
        confirmButton = { TextButton(onClick = { dismiss() }) { Text("Done") } },
    )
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
