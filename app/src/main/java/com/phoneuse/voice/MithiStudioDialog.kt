package com.phoneuse.voice

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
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
internal fun MithiOptions(onPreview: () -> Unit) {
    val context = LocalContext.current
    val c = pu
    val pack by MithiPack.state.collectAsState()
    val speaking by ReadAloud.speaking.collectAsState()
    val actualThreads by MithiSpeech.actualThreads.collectAsState()
    val verified by MithiPack.verified.collectAsState()
    var chosen by remember { mutableStateOf(MithiPack.selected(context)) }
    var threads by remember { mutableStateOf(MithiPack.threads(context)) }
    var lang by remember { mutableStateOf("bn") }
    var menu by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { MithiPack.refresh(context) }
    LaunchedEffect(speaking) { if (!speaking) preview = null }
    val installed = pack.phase != MithiPack.Phase.REMOVING && MithiPack.ready(context)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (installed) if (verified) "11 languages · Ready" else "11 languages · Files downloaded" else "11 languages · 43.1 MB", color = c.textSub)
        Text(if (installed && !verified) "Preview a voice to verify the engine before using it for replies. System voice remains available." else "Choose a voice for replies. English uses Kokoro when selected.", color = c.textSub, fontSize = 13.sp)
        val status by MithiSpeech.status.collectAsState()
        if (status.isNotEmpty() && installed) {
            androidx.compose.material3.Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                color = c.text.copy(alpha = .07f), modifier = Modifier.fillMaxWidth()) {
                Text(status, Modifier.padding(14.dp), color = c.text, fontSize = 14.sp)
            }
        }
        when (pack.phase) {
            MithiPack.Phase.DOWNLOADING -> {
                LinearProgressIndicator(progress = { pack.percent / 100f }, modifier = Modifier.fillMaxWidth())
                Text("Downloading · ${pack.percent}%", color = c.text)
                TextButton(onClick = { MithiPack.cancel() }) { Text("Cancel") }
            }
            MithiPack.Phase.REMOVING -> Text("Removing voice pack…", color = c.textSub)
            else -> {
                pack.error?.let { Text(it, color = c.textSub, fontSize = 13.sp) }
                if (!installed) {
                    Button(onClick = { MithiPack.download(context) }) { Text("Download voice pack") }
                } else {
                    Text("Reply voice", color = c.text, fontSize = 16.sp)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = !verified || chosen == null, onClick = {
                            MithiPack.select(context, null)
                            chosen = null
                            preview = null
                        })
                        Text("Use System / Kokoro", color = c.text)
                    }
                    OutlinedButton(onClick = { menu = true }) {
                        Text("Sample language · " + MithiPolicy.languages.first { it.code == lang }.label)
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        MithiPolicy.languages.forEach { language ->
                            DropdownMenuItem(text = { Text(language.label) }, onClick = {
                                if (preview != null) ReadAloud.stop()
                                preview = null
                                lang = language.code
                                menu = false
                            })
                        }
                    }
                    MithiPolicy.voices.forEach { (id, label) ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = verified && chosen == id, enabled = verified, onClick = {
                                MithiPack.select(context, id)
                                chosen = id
                                preview = null
                            })
                            Text(label, Modifier.weight(1f), color = c.text)
                            TextButton(onClick = {
                                if (preview == id && speaking) {
                                    ReadAloud.stop()
                                    preview = null
                                } else {
                                    onPreview()
                                    preview = id
                                    ReadAloud.previewMithi(context, id, lang)
                                }
                            }) { Text(if (preview == id && speaking) "Stop" else "Preview") }
                        }
                    }
                    Text("Performance mode", color = c.text, fontSize = 16.sp)
                    MithiPolicy.modes.forEach { (count, label) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = threads == count, onClick = {
                                threads = count
                                preview = null
                                MithiPack.setThreads(context, count)
                            })
                            Text("$label · up to $count threads", color = c.text)
                        }
                    }
                    Text(if (actualThreads > 0) "Runtime: $actualThreads threads." else
                        "First preview initializes and tests the downloaded engine. Actual thread count depends on Android WebView support.",
                        fontSize = 12.sp, color = c.textSub)
                    TextButton(onClick = { confirmDelete = true }) { Text("Delete Mithi pack") }
                }
            }
        }

    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = c.surface,
            title = { Text("Delete Mithi voice pack?", color = c.text) },
            text = { Text("Other languages will return to Android System voice. Your Kokoro pack stays installed.", color = c.textSub) },
            confirmButton = { TextButton(onClick = {
                chosen = null
                preview = null
                confirmDelete = false
                MithiPack.remove(context)
            }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}
