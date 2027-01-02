package com.phoneuse.tinyasr

import android.Manifest
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.launch

/**
 * 3rd tab inside **Voice Studio**: manages **TinyASR** (Apache 2.0) offline speech-to-text packs.
 * - Featured quick-install packs: **English (`en`)**, **Hindi (`hi`)**, **Bengali (`bn`)**.
 * - Searchable list of 30+ other TinyASR languages: download, select, or delete any pack.
 * - Live **Test Offline Mic** button for instant on-device transcription testing.
 */
@Composable
fun TinyAsrTab() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = pu
    val dl by TinyAsrPackManager.state.collectAsState()

    var entries by remember { mutableStateOf(TinyAsrCatalog.DEFAULT_ENTRIES) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var enabled by remember { mutableStateOf(TinyAsrPrefs.isEnabled(context)) }
    var selectedLang by remember { mutableStateOf(TinyAsrPrefs.selectedLanguage(context)) }
    var search by remember { mutableStateOf("") }
    var showAllOthers by remember { mutableStateOf(false) }

    var testingMic by remember { mutableStateOf(false) }
    var testTranscript by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        entries = TinyAsrPackManager.loadCatalog(context, forceNetwork = false)
    }

    val packs = remember(entries) { TinyAsrCatalog.buildPacks(entries) }
    val featured = remember(packs) { packs.filter { it.featured } }
    val others = remember(packs, search) {
        val q = search.trim().lowercase()
        packs.filter { !it.featured }.filter { p ->
            q.isEmpty() || p.displayName.lowercase().contains(q) || p.code.contains(q) || p.nativeHint.lowercase().contains(q)
        }
    }
    val diskLabel = remember(refreshTick, dl.status) {
        TinyAsrCatalog.formatMb(TinyAsrPackManager.totalDiskBytes(context))
    }
    val runtimeReady = remember { TinyAsrEngine.isNativeAvailable }
    val runtimeVer = remember { TinyAsrEngine.nativeVersion() }
    val lidInstalled = remember(refreshTick, dl.status) { TinyAsrPackManager.lidFile(context).isFile }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Runtime status & toggle card
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(c.bg)
                .border(1.dp, c.line, RoundedCornerShape(14.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                if (runtimeReady) "TinyASR Offline STT · Ready (v$runtimeVer · Apache 2.0)" else "TinyASR Offline STT · Native runtime unavailable",
                color = c.text,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                "Zero internet · On-device English, Hindi, Bengali + 30+ packs · Disk used: $diskLabel",
                color = c.textSub,
                fontSize = 11.sp,
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Use TinyASR for offline recognition", color = c.text, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Switch(
                    checked = enabled,
                    onCheckedChange = {
                        enabled = it
                        TinyAsrPrefs.setEnabled(context, it)
                    },
                )
            }
        }

        // Active download progress banner
        if (dl.activeFile != null) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(c.accentSoft)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(dl.status, color = c.text, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = { TinyAsrPackManager.cancelDownload() }) {
                        Text("Cancel", color = c.accentText, fontSize = 12.sp)
                    }
                }
                LinearProgressIndicator(progress = { dl.progress }, modifier = Modifier.fillMaxWidth())
            }
        } else if (!dl.error.isNullOrBlank()) {
            Text("Error: ${dl.error}", color = c.danger, fontSize = 12.sp)
        } else if (dl.status.isNotBlank()) {
            Text(dl.status, color = c.accentText, fontSize = 12.sp)
        }

        // Built-in Live Offline Mic Tester
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                enabled = runtimeReady && TinyAsrPrefs.installedCodes(context).isNotEmpty() && dl.activeFile == null,
                onClick = {
                    if (testingMic) {
                        TinyAsrEngine.stop()
                        testingMic = false
                    } else {
                        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                            Toast.makeText(context, "Allow microphone permission first.", Toast.LENGTH_SHORT).show()
                            return@Button
                        }
                        testTranscript = ""
                        testingMic = true
                        TinyAsrEngine.startListening(
                            context = context,
                            preferredLangTag = selectedLang.takeIf { it != "auto" },
                            onPartial = { txt -> scope.launch { testTranscript = txt } },
                            onFinal = { txt ->
                                scope.launch {
                                    testTranscript = txt.ifBlank { "(No speech detected)" }
                                    testingMic = false
                                }
                            },
                            onError = { err ->
                                scope.launch {
                                    testTranscript = "Error: $err"
                                    testingMic = false
                                }
                            },
                        )
                    }
                },
                modifier = Modifier.weight(1f),
            ) {
                Text(if (testingMic) "Stop Mic Test" else "Test Offline Mic", fontSize = 12.sp)
            }
            if (!lidInstalled) {
                OutlinedButton(
                    enabled = dl.activeFile == null,
                    onClick = {
                        scope.launch {
                            TinyAsrPackManager.downloadAutoDetectHelper(context)
                            refreshTick++
                        }
                    },
                ) {
                    Text("Auto-Detect (3.7M)", fontSize = 11.sp)
                }
            }
        }
        if (testTranscript.isNotBlank()) {
            Text(
                testTranscript,
                color = c.text,
                fontSize = 13.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.bg)
                    .padding(10.dp),
            )
        }

        // Featured: English, Hindi, Bengali
        Text("Featured Offline Packs", color = c.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        featured.forEach { pack ->
            TinyAsrPackRow(
                pack = pack,
                installed = TinyAsrPackManager.isInstalled(context, pack.code, entries) && pack.code in TinyAsrPrefs.installedCodes(context),
                selected = selectedLang == pack.code,
                busy = dl.activeFile != null,
                onSelect = {
                    TinyAsrPrefs.setSelectedLanguage(context, pack.code)
                    selectedLang = pack.code
                },
                onDownload = {
                    scope.launch {
                        TinyAsrPackManager.downloadPack(context, pack)
                        selectedLang = TinyAsrPrefs.selectedLanguage(context)
                        refreshTick++
                    }
                },
                onDelete = {
                    TinyAsrPackManager.deletePack(context, pack, entries)
                    selectedLang = TinyAsrPrefs.selectedLanguage(context)
                    refreshTick++
                },
            )
        }

        Spacer(Modifier.height(4.dp))

        // Expandable / searchable list of all other supported languages
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable {
                    showAllOthers = !showAllOthers
                    if (showAllOthers && entries.size <= TinyAsrCatalog.DEFAULT_ENTRIES.size) {
                        scope.launch { entries = TinyAsrPackManager.loadCatalog(context, forceNetwork = true) }
                    }
                }
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Other Languages (${others.size} available)",
                color = c.text,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Text(if (showAllOthers) "Hide ▲" else "Browse ▼", color = c.accentText, fontSize = 12.sp)
        }

        if (showAllOthers) {
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                placeholder = { Text("Search language (e.g. Tamil, Arabic, Japanese…)", fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            others.forEach { pack ->
                TinyAsrPackRow(
                    pack = pack,
                    installed = TinyAsrPackManager.isInstalled(context, pack.code, entries) && pack.code in TinyAsrPrefs.installedCodes(context),
                    selected = selectedLang == pack.code,
                    busy = dl.activeFile != null,
                    onSelect = {
                        TinyAsrPrefs.setSelectedLanguage(context, pack.code)
                        selectedLang = pack.code
                    },
                    onDownload = {
                        scope.launch {
                            TinyAsrPackManager.downloadPack(context, pack)
                            selectedLang = TinyAsrPrefs.selectedLanguage(context)
                            refreshTick++
                        }
                    },
                    onDelete = {
                        TinyAsrPackManager.deletePack(context, pack, entries)
                        selectedLang = TinyAsrPrefs.selectedLanguage(context)
                        refreshTick++
                    },
                )
            }
        }
    }
}

@Composable
private fun TinyAsrPackRow(
    pack: TinyAsrCatalog.LanguagePack,
    installed: Boolean,
    selected: Boolean,
    busy: Boolean,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
) {
    val c = pu
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(c.bg)
            .border(1.dp, if (selected && installed) c.accentText.copy(alpha = 0.7f) else c.line, RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (installed) {
            RadioButton(selected = selected, onClick = onSelect)
        }
        Column(Modifier.weight(1f).padding(start = if (installed) 2.dp else 4.dp)) {
            Text("${pack.displayName} (${pack.code})", color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(
                "${pack.nativeHint} · ${TinyAsrCatalog.formatMb(pack.model.approxBytes)}",
                color = c.textSub,
                fontSize = 11.sp,
            )
        }
        if (installed) {
            TextButton(enabled = !busy, onClick = onDelete) {
                Text("Delete", color = c.danger, fontSize = 12.sp)
            }
        } else {
            OutlinedButton(enabled = !busy, onClick = onDownload) {
                Text("Get", fontSize = 12.sp)
            }
        }
    }
}
