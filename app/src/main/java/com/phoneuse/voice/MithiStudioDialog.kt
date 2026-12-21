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
internal fun MithiStudioDialog(close: () -> Unit) {
    val context = LocalContext.current
    val c = pu
    val pack by MithiPack.state.collectAsState()
    val speaking by ReadAloud.speaking.collectAsState()
    val actualThreads by MithiSpeech.actualThreads.collectAsState()
    var chosen by remember { mutableStateOf(MithiPack.selected(context)) }
    var threads by remember { mutableStateOf(MithiPack.threads(context)) }
    var lang by remember { mutableStateOf("bn") }
    var menu by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { MithiPack.refresh(context) }
    LaunchedEffect(speaking) { if (!speaking) preview = null }
    val installed = pack.phase != MithiPack.Phase.REMOVING && MithiPack.ready(context)
    fun dismiss() {
        if (preview != null) ReadAloud.stop()
        close()
    }

    AlertDialog(
        onDismissRequest = { dismiss() },
        containerColor = c.surface,
        title = { Text("Mithi Tiny", color = c.text) },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Offline speech in 11 Indian languages. 43.1 MB including the model, text processing and inference runtime.",
                    fontSize = 13.sp, color = c.textSub)
                Text("Kokoro keeps priority for English when selected. Other supported languages use Mithi automatically after you select a voice.",
                    fontSize = 12.sp, color = c.textSub)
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
                            Text("Voice", color = c.text, fontSize = 16.sp)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(selected = chosen == null, onClick = {
                                    MithiPack.select(context, null)
                                    chosen = null
                                    preview = null
                                })
                                Text("Use System / Kokoro", color = c.text)
                            }
                            OutlinedButton(onClick = { menu = true }) {
                                Text("Preview: " + MithiPolicy.languages.first { it.code == lang }.label)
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
                                    RadioButton(selected = chosen == id, onClick = {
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
                                "Actual thread count depends on Android WebView support. First speech loads the model; warm replies reuse it.",
                                fontSize = 12.sp, color = c.textSub)
                            TextButton(onClick = { confirmDelete = true }) { Text("Delete Mithi pack") }
                        }
                    }
                }
                Text("Mithi Tiny by Oomni · Apache 2.0. Model inference stays on this device.", fontSize = 12.sp, color = c.textSub)
            }
        },
        confirmButton = { TextButton(onClick = { dismiss() }) { Text("Back") } },
    )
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
