package com.phoneuse.ui.tools

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.holo.JarvisHoloOverlayManager
import com.phoneuse.holo.VisualLessonEngine
import com.phoneuse.holo.VisualLessonState
import com.phoneuse.knowledge.ParallelKnowledgeMatrix
import com.phoneuse.knowledge.VisualBrief
import com.phoneuse.localbrain.LocalModelManager
import com.phoneuse.localbrain.OfflineRagPrompt
import com.phoneuse.localbrain.OnDeviceLiteRtBrain
import com.phoneuse.localbrain.OnDeviceReadiness
import com.phoneuse.localbrain.RuntimeIntegrity
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Unified Phase D hub:
 *  1. On-Device Offline AI (`LiteRT-LM 0.19.0`: dynamic runtime + Qwen 3 / Gemma 4 models)
 *  2. Keyless Knowledge Lookup (`ParallelKnowledgeMatrix`: Wikipedia EN/HI/BN, Wikidata, DDG, News, HN, arXiv)
 *  3. Interactive Offline Lessons (`VisualLessonEngine`: A–Z, Bengali vowels, 1–100, Tables, Solar System) + Holo HUD
 */
@Composable
fun LocalToolsScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = pu
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val dl by LocalModelManager.downloadState.collectAsState()
    val brain by OnDeviceLiteRtBrain.state.collectAsState()
    val activeLesson by VisualLessonState.lesson.collectAsState()

    var statusTick by remember { mutableIntStateOf(0) }
    var offlinePrompt by remember { mutableStateOf("") }
    var offlineReply by remember { mutableStateOf("") }
    var offlineSources by remember { mutableStateOf("") }
    var useWebRag by remember { mutableStateOf(true) }
    var generating by remember { mutableStateOf(false) }

    var knowledgeQuery by remember { mutableStateOf("") }
    var knowledgeLoading by remember { mutableStateOf(false) }
    var brief by remember { mutableStateOf<VisualBrief?>(null) }

    var tableNumber by remember { mutableIntStateOf(7) }

    val abi = remember { LocalModelManager.supportedAbi() }
    val runtimeOk = remember(statusTick, dl.activeModelId) {
        abi != null && RuntimeIntegrity.verify(LocalModelManager.runtimeFile(context, abi), abi)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(c.pageWash)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) {
                Text("‹ Back", color = c.accentText, fontSize = 15.sp)
            }
            Text(
                "Offline AI & Holo Hub",
                color = c.text,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
        }

        Spacer(Modifier.height(8.dp))

        // 1. On-Device LiteRT-LM
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(c.surface)
                .border(1.dp, c.line, RoundedCornerShape(16.dp))
                .padding(14.dp),
        ) {
            Text("On-Device Offline AI (LiteRT-LM)", color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(3.dp))
            Text(
                "ABI: ${abi ?: "unsupported"} · Runtime: ${if (runtimeOk) "Ready (SHA-256 verified)" else "Not downloaded"}",
                color = c.textSub,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
            if (brain.loadedModel != null) {
                Text(
                    "Loaded: ${brain.loadedModel} (${brain.activeBackend}) · Load: ${brain.loadMs}ms · Last: ${brain.lastTotalMs}ms",
                    color = c.accentText,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
            if (dl.activeModelId != null) {
                Spacer(Modifier.height(8.dp))
                Text(dl.statusText.orEmpty(), color = c.textSub, fontSize = 11.sp)
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(progress = { dl.progress }, modifier = Modifier.fillMaxWidth())
                TextButton(onClick = { LocalModelManager.cancelDownload() }) {
                    Text("Cancel", color = c.danger, fontSize = 11.sp)
                }
            } else if (!dl.error.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(dl.error.orEmpty(), color = c.danger, fontSize = 11.sp)
            }
            if (!runtimeOk && abi != null) {
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) { LocalModelManager.ensureRuntime(context) }
                            statusTick++
                            val msg = res.fold({ "LiteRT-LM runtime ready." }, { it.message ?: "Download failed" })
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    },
                    enabled = dl.activeModelId == null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Download LiteRT-LM Runtime (~22 MB)")
                }
            }
            Spacer(Modifier.height(8.dp))
            LocalModelManager.CATALOG.forEach { spec ->
                val ready = remember(statusTick, dl.activeModelId, spec.id) {
                    LocalModelManager.readiness(context, spec.id)
                }
                val isLoaded = brain.loadedModel == spec.id
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .border(1.dp, c.line, RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("${spec.displayName} · ${spec.sizeLabel}", color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text("${spec.minRamGb} GB RAM · ${spec.description}", color = c.textSub, fontSize = 11.sp, maxLines = 2)
                    }
                    when {
                        isLoaded -> OutlinedButton(onClick = { OnDeviceLiteRtBrain.unload() }) {
                            Text("Unload", fontSize = 11.sp, color = c.text)
                        }
                        ready is OnDeviceReadiness.Ready -> Button(onClick = {
                            scope.launch {
                                val res = withContext(Dispatchers.IO) { OnDeviceLiteRtBrain.loadModel(context, spec.id) }
                                Toast.makeText(
                                    context,
                                    res.fold({ "Loaded on $it" }, { it.message ?: "Load failed" }),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }) { Text("Load", fontSize = 11.sp) }
                        else -> OutlinedButton(
                            onClick = {
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) { LocalModelManager.downloadModel(context, spec.id) }
                                    statusTick++
                                    Toast.makeText(
                                        context,
                                        res.fold({ "${spec.displayName} downloaded" }, { it.message ?: "Download failed" }),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            },
                            enabled = dl.activeModelId == null,
                        ) { Text("Get", fontSize = 11.sp, color = c.text) }
                    }
                }
            }
            if (brain.loadedModel != null) {
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = offlinePrompt,
                    onValueChange = { offlinePrompt = it },
                    label = { Text("Ask offline model") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Live Web Search (\$0 RAG)", color = c.text, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Text("Grounds Qwen/Gemma with live Wiki/News/DDG (falls back offline)", color = c.textSub, fontSize = 10.sp)
                    }
                    Switch(checked = useWebRag, onCheckedChange = { useWebRag = it })
                }
                Spacer(Modifier.height(6.dp))
                Button(
                    onClick = {
                        val p = offlinePrompt.trim()
                        if (p.isEmpty()) return@Button
                        generating = true
                        offlineReply = ""
                        offlineSources = ""
                        scope.launch {
                            val liveBrief = if (useWebRag) {
                                withContext(Dispatchers.IO) {
                                    runCatching { ParallelKnowledgeMatrix.lookup(p) }.getOrNull()
                                }
                            } else {
                                null
                            }
                            if (liveBrief != null && liveBrief.bullets.isNotEmpty()) {
                                offlineSources = liveBrief.platforms.joinToString(" · ")
                            }
                            val finalPrompt = OfflineRagPrompt.build(p, liveBrief)
                            val res = withContext(Dispatchers.IO) {
                                OnDeviceLiteRtBrain.generate(finalPrompt) { chunk ->
                                    scope.launch(Dispatchers.Main) { offlineReply += chunk }
                                }
                            }
                            res.onFailure { offlineReply = it.message ?: "Generation failed." }
                            generating = false
                        }
                    },
                    enabled = !generating && offlinePrompt.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (generating) "Thinking…" else if (useWebRag) "Ask with Live Web (\$0)" else "Ask Offline") }
                if (offlineSources.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text("Web context: $offlineSources", color = c.accentText, fontSize = 11.sp)
                }
                if (offlineReply.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(offlineReply, color = c.text, fontSize = 13.sp)
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // 2. Parallel Knowledge Matrix
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(c.surface)
                .border(1.dp, c.line, RoundedCornerShape(16.dp))
                .padding(14.dp),
        ) {
            Text("Knowledge Lookup (No API Key)", color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text("Wikipedia (EN/HI/BN) · Wikidata · DDG · News · HN · OpenLibrary · arXiv", color = c.textSub, fontSize = 11.sp)
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = knowledgeQuery,
                    onValueChange = { knowledgeQuery = it },
                    placeholder = { Text("e.g. OnePlus 12R, রবীন্দ্রনাথ...") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        val q = knowledgeQuery.trim()
                        if (q.isEmpty()) return@Button
                        knowledgeLoading = true
                        scope.launch {
                            brief = withContext(Dispatchers.IO) { ParallelKnowledgeMatrix.lookup(q) }
                            knowledgeLoading = false
                        }
                    },
                    enabled = !knowledgeLoading && knowledgeQuery.isNotBlank(),
                ) { Text(if (knowledgeLoading) "…" else "Search") }
            }
            brief?.let { b ->
                Spacer(Modifier.height(8.dp))
                Text(b.title.ifBlank { b.topic }, color = c.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                if (b.platforms.isNotEmpty()) {
                    Text(b.platforms.joinToString(" · "), color = c.accentText, fontSize = 11.sp)
                }
                Spacer(Modifier.height(4.dp))
                b.bullets.take(5).forEach { line ->
                    Text("• $line", color = c.textSub, fontSize = 12.sp)
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        val ok = JarvisHoloOverlayManager.showBrief(b)
                        if (!ok) Toast.makeText(context, "Enable Luimas Accessibility for Holo HUD", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Show on Holo HUD", color = c.text, fontSize = 12.sp) }
            }
        }

        Spacer(Modifier.height(14.dp))

        // 3. Offline Visual Lessons + Holo HUD
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(c.surface)
                .border(1.dp, c.line, RoundedCornerShape(16.dp))
                .padding(14.dp),
        ) {
            Text("Offline Visual Lessons & Holo HUD", color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(
                    "A–Z" to { VisualLessonEngine.alphabetLesson() },
                    "বাংলা স্বরবর্ণ" to { VisualLessonEngine.bengaliVowelsLesson() },
                    "1–100" to { VisualLessonEngine.numbersLesson(1, 100) },
                    "Table of $tableNumber" to { VisualLessonEngine.multiplicationTable(tableNumber, 10) },
                    "Solar System" to { VisualLessonEngine.solarSystemLesson() },
                ).forEach { (label, factory) ->
                    Button(onClick = {
                        val lesson = factory()
                        VisualLessonState.show(lesson)
                        if (!JarvisHoloOverlayManager.showLesson(lesson)) {
                            Toast.makeText(context, "Opened inline (enable Accessibility for floating Holo HUD)", Toast.LENGTH_SHORT).show()
                        }
                    }) {
                        Text(label, fontSize = 12.sp, maxLines = 1, softWrap = false)
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Table:", color = c.textSub, fontSize = 12.sp)
                OutlinedButton(onClick = { if (tableNumber > 2) tableNumber-- }) { Text("-", color = c.text) }
                Text("$tableNumber", color = c.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                OutlinedButton(onClick = { if (tableNumber < 20) tableNumber++ }) { Text("+", color = c.text) }
            }
            activeLesson?.let { lesson ->
                val card = lesson.activeCard
                Spacer(Modifier.height(10.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .border(1.dp, c.line, RoundedCornerShape(12.dp))
                        .padding(12.dp),
                ) {
                    Text("${lesson.title} · ${lesson.activeIndex + 1}/${lesson.cards.size}", color = c.accentText, fontSize = 11.sp)
                    Spacer(Modifier.height(4.dp))
                    Text("${card?.emoji.orEmpty()} ${card?.badge.orEmpty()} — ${card?.title.orEmpty()}".trim(), color = c.text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Text(card?.subtitle.orEmpty(), color = c.textSub, fontSize = 13.sp)
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            VisualLessonState.step(-1)?.let { JarvisHoloOverlayManager.showLesson(it) }
                        }, modifier = Modifier.weight(1f)) { Text("◀ Prev", color = c.text, fontSize = 12.sp) }
                        OutlinedButton(onClick = {
                            VisualLessonState.step(1)?.let { JarvisHoloOverlayManager.showLesson(it) }
                        }, modifier = Modifier.weight(1f)) { Text("Next ▶", color = c.text, fontSize = 12.sp) }
                        OutlinedButton(onClick = { JarvisHoloOverlayManager.dismiss() }, modifier = Modifier.weight(1f)) {
                            Text("Close", color = c.danger, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(24.dp))
    }
}
