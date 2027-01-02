package com.phoneuse.ui.livevoice

import android.Manifest
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.phoneuse.app.AppGraph
import com.phoneuse.app.AuthMode
import com.phoneuse.livevoice.DEEPGRAM_VOICES
import com.phoneuse.livevoice.GeminiLiveDuplexEngine
import com.phoneuse.livevoice.GeminiModelDiscovery
import com.phoneuse.livevoice.AetherModel
import com.phoneuse.livevoice.AetherOrbView
import com.phoneuse.livevoice.LIVE_COMPANIONS
import com.phoneuse.livevoice.LiveOrbState
import com.phoneuse.livevoice.LiveAgentMode
import com.phoneuse.livevoice.LiveCompanionView
import com.phoneuse.livevoice.LiveConnectionState
import com.phoneuse.livevoice.LiveVoiceMode
import com.phoneuse.livevoice.LiveVoicePrefs
import com.phoneuse.ui.theme.pu

/**
 * Full-duplex Gemini Live Audio + Cartesia Sonic 3.6 + 6 Blender 2D WebP companion screen.
 * Coexists separately alongside Luimas's existing turn-based voice system and ChatGPT Bridge.
 */
@Composable
fun GeminiLiveScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = pu
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember(context) { LiveVoicePrefs(context) }
    val engine = remember(context) { GeminiLiveDuplexEngine(context, prefs) }
    val ui by engine.state.collectAsState()
    val savedSettingsGeminiKey by AppGraph.settings.providerKey(AuthMode.GEMINI).collectAsState(initial = "")

    var companionId by remember { mutableStateOf(prefs.companionId) }
    var voiceMode by remember { mutableStateOf(prefs.voiceMode) }
    var customGeminiKey by remember { mutableStateOf(prefs.geminiApiKey) }
    var showCustomKeyField by remember { mutableStateOf(false) }
    var cartesiaKey by remember { mutableStateOf(prefs.cartesiaApiKey) }
    var cartesiaVoiceId by remember { mutableStateOf(prefs.cartesiaVoiceId) }
    var deepgramKey by remember { mutableStateOf(prefs.deepgramApiKey) }
    var deepgramModel by remember { mutableStateOf(prefs.deepgramModel) }
    var phoneToolsEnabled by remember { mutableStateOf(prefs.phoneToolsEnabled) }
    var preferredModel by remember { mutableStateOf(prefs.preferredModel) }
    var availableLiveModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var loadingModels by remember { mutableStateOf(false) }
    var modelsError by remember { mutableStateOf("") }
    var modelsRefreshTick by remember { mutableStateOf(0) }
    var directAutopilot by remember { mutableStateOf(prefs.directAutopilot) }
    var textPrompt by remember { mutableStateOf("") }
    val effectiveGeminiKey = savedSettingsGeminiKey.trim().ifEmpty { customGeminiKey.trim() }
    var configExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(effectiveGeminiKey, modelsRefreshTick) {
        if (effectiveGeminiKey.isBlank()) {
            availableLiveModels = emptyList()
            modelsError = ""
            loadingModels = false
            return@LaunchedEffect
        }
        loadingModels = true
        modelsError = ""
        val fetched = withContext(Dispatchers.IO) {
            runCatching { GeminiModelDiscovery.liveModels(effectiveGeminiKey) }
        }
        fetched.onSuccess { list ->
            availableLiveModels = list
            modelsError = if (list.isEmpty()) "No live models returned for this key." else ""
        }.onFailure { err ->
            modelsError = err.message ?: "Could not fetch live models."
        }
        loadingModels = false
    }

    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) engine.start(effectiveGeminiKey)
        else Toast.makeText(context, "Microphone permission is required for live voice", Toast.LENGTH_SHORT).show()
    }

    DisposableEffect(engine) {
        onDispose { engine.release() }
    }

    val isLive = ui.connectionState in setOf(
        LiveConnectionState.CONNECTING,
        LiveConnectionState.CONNECTED,
        LiveConnectionState.RECONNECTING,
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(c.pageWash)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) {
                Text("‹ Back", color = c.accentText, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
            Spacer(Modifier.weight(1f))
            Text("Gemini Live", color = c.text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { configExpanded = !configExpanded }) {
                Text(if (configExpanded) "Hide" else "Setup", color = c.accentText, fontSize = 14.sp)
            }
        }

        // Companion Avatar Stage (Aether WebGL2 Core or Lumi/Nova 3D Companion)
        LaunchedEffect(context) { com.phoneuse.livevoice.LiveVoicePrefs.syncCoreConfig(context) }
        val coreConfig by com.phoneuse.livevoice.LiveVoicePrefs.coreConfigFlow.collectAsState()
        val isAether = companionId == "aether_prism" || companionId == "aether_ember"
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (isAether) 276.dp else 210.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(if (isAether) Color(coreConfig.stageBgColorLong) else c.surface)
                .then(if (isAether) Modifier else Modifier.border(1.dp, c.line, RoundedCornerShape(18.dp))),
            contentAlignment = Alignment.Center,
        ) {
            if (isAether) {
                val aetherMode = when {
                    ui.connectionState == LiveConnectionState.CONNECTING ||
                        ui.connectionState == LiveConnectionState.RECONNECTING -> "connecting"
                    ui.orbState == LiveOrbState.SPEAKING -> "speaking"
                    ui.orbState == LiveOrbState.THINKING -> "thinking"
                    ui.connectionState == LiveConnectionState.CONNECTED -> "listening"
                    else -> "idle"
                }
                val aetherRms = if (ui.orbState == LiveOrbState.SPEAKING) ui.speakerRms else ui.micRms
                AetherOrbView(
                    model = AetherModel.fromId(companionId),
                    orbState = aetherMode,
                    rms = aetherRms,
                    config = coreConfig,
                    bgHex = coreConfig.stageBgHex,
                    compact = false,
                    expanded = true,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                AndroidView(
                    factory = { ctx ->
                        LiveCompanionView(ctx).apply {
                            setCharacter(companionId)
                            setShowStatusJewel(true)
                            setOnClickListener { triggerTapBounce() }
                        }
                    },
                    update = { view ->
                        view.setCharacter(companionId)
                        view.isLiveConnected = ui.connectionState == LiveConnectionState.CONNECTED
                        view.updateState(
                            newMode = if (isLive) LiveAgentMode.ACT else LiveAgentMode.PAUSE,
                            newOrbState = ui.orbState,
                            newMicRms = ui.micRms,
                            newSpeakAmplitude = ui.speakerRms,
                        )
                    },
                    modifier = Modifier.size(196.dp),
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        when (ui.connectionState) {
                            LiveConnectionState.CONNECTED -> Color(0x261E8E3E)
                            LiveConnectionState.ERROR -> c.danger.copy(alpha = 0.16f)
                            LiveConnectionState.CONNECTING, LiveConnectionState.RECONNECTING -> Color(0x261A73E8)
                            LiveConnectionState.IDLE -> c.line.copy(alpha = 0.4f)
                        },
                    )
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    "${ui.connectionState.label} · ${ui.orbState.name}",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = when (ui.connectionState) {
                        LiveConnectionState.CONNECTED -> Color(0xFF1E8E3E)
                        LiveConnectionState.ERROR -> c.danger
                        LiveConnectionState.CONNECTING, LiveConnectionState.RECONNECTING -> Color(0xFF1A73E8)
                        LiveConnectionState.IDLE -> c.textSub
                    },
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        // Companion Selector Strip
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LIVE_COMPANIONS.forEach { comp ->
                val selected = comp.id == companionId
                Column(
                    Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (selected) c.accentText.copy(alpha = 0.14f) else c.surface)
                        .border(1.dp, if (selected) c.accentText else c.line, RoundedCornerShape(12.dp))
                        .clickable {
                            companionId = comp.id
                            prefs.companionId = comp.id
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(comp.label, color = c.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Text(comp.subtitle, color = c.textSub, fontSize = 10.sp)
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Call Controls
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!isLive) {
                Button(
                    onClick = {
                        prefs.cartesiaApiKey = cartesiaKey
                        prefs.cartesiaVoiceId = cartesiaVoiceId
                        prefs.deepgramApiKey = deepgramKey
                        prefs.deepgramModel = deepgramModel
                        prefs.phoneToolsEnabled = phoneToolsEnabled
                        prefs.preferredModel = preferredModel
                        if (effectiveGeminiKey.isEmpty()) {
                            configExpanded = true
                            Toast.makeText(context, "Save your Gemini API key in Settings → Gemini first", Toast.LENGTH_SHORT).show()
                            return@Button
                        }
                        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                            PackageManager.PERMISSION_GRANTED
                        if (hasMic) engine.start(effectiveGeminiKey) else micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Start Live Call")
                }
            } else {
                Button(onClick = { engine.stop() }, modifier = Modifier.weight(1f)) {
                    Text("End Call")
                }
                OutlinedButton(onClick = { engine.setMuted(!ui.muted) }) {
                    Text(if (ui.muted) "Unmute" else "Mute", color = c.text)
                }
                OutlinedButton(onClick = { engine.interruptPlayback() }) {
                    Text("Stop AI", color = c.text)
                }
            }
        }

        if (ui.lastError.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(ui.lastError, color = c.danger, fontSize = 12.sp)
        }
        if (ui.activeModel.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            val ttsShown = ui.activeVoiceLabel.ifBlank { voiceMode.label }
            Text(
                "Model: ${ui.activeModel} · TTS: $ttsShown · Tools: ${if (phoneToolsEnabled) "ON" else "OFF"} · Turns: ${ui.turnsCompleted}",
                color = c.textSub,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
        } else {
            Spacer(Modifier.height(6.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(c.surface)
                    .border(1.dp, c.line, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Voice: ${voiceMode.label} · Phone tools: ${if (phoneToolsEnabled) "ON" else "OFF"} · ML Kit OCR: Ready",
                    color = c.textSub,
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // Live Transcripts
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(c.surface)
                .border(1.dp, c.line, RoundedCornerShape(14.dp))
                .padding(12.dp),
        ) {
            Text("You", color = c.textSub, fontSize = 11.sp, fontWeight = FontWeight.Medium)
            Text(ui.userTranscript.ifBlank { "Speak or send a text message below…" }, color = c.text, fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
            Text("Luimas Live", color = c.accentText, fontSize = 11.sp, fontWeight = FontWeight.Medium)
            Text(ui.assistantTranscript.ifBlank { "Waiting for live reply…" }, color = c.text, fontSize = 13.sp)
        }

        if (isLive) {
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = textPrompt,
                    onValueChange = { textPrompt = it },
                    placeholder = { Text("Type into live session…") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        engine.sendTextMessage(textPrompt)
                        textPrompt = ""
                    },
                    enabled = textPrompt.isNotBlank(),
                ) {
                    Text("Send")
                }
            }
        }

        if (configExpanded) {
            Spacer(Modifier.height(14.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(c.surface)
                    .border(1.dp, c.line, RoundedCornerShape(14.dp))
                    .padding(12.dp),
            ) {
                Text("Voice Engine Mode", color = c.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LiveVoiceMode.entries.forEach { mode ->
                        if (mode == voiceMode) {
                            Button(onClick = { voiceMode = mode; prefs.voiceMode = mode }, modifier = Modifier.weight(1f)) {
                                Text(mode.label, fontSize = 11.sp)
                            }
                        } else {
                            OutlinedButton(onClick = { voiceMode = mode; prefs.voiceMode = mode }, modifier = Modifier.weight(1f)) {
                                Text(mode.label, fontSize = 11.sp, color = c.text)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                if (savedSettingsGeminiKey.isNotBlank() && !showCustomKeyField) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0x1A1E8E3E))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Using saved Gemini API key from Settings",
                            color = Color(0xFF1E8E3E),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { showCustomKeyField = true }) {
                            Text("Change", fontSize = 12.sp, color = c.accentText)
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = customGeminiKey,
                        onValueChange = {
                            customGeminiKey = it
                            prefs.geminiApiKey = it
                            scope.launch { AppGraph.settings.setProviderKey(AuthMode.GEMINI, it) }
                        },
                        label = { Text("Gemini API Key (syncs with Settings)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Live Model",
                        color = c.text,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = { modelsRefreshTick++ },
                        enabled = !loadingModels && effectiveGeminiKey.isNotBlank(),
                    ) {
                        Text(if (loadingModels) "Fetching…" else "Refresh", fontSize = 11.sp, color = c.accentText)
                    }
                }
                val modelOptions = remember(availableLiveModels, preferredModel) {
                    buildList {
                        add("") // Auto
                        if (preferredModel.isNotBlank() && preferredModel !in availableLiveModels) {
                            add(preferredModel)
                        }
                        addAll(availableLiveModels)
                    }
                }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    modelOptions.forEach { modelId ->
                        val selected = modelId == preferredModel
                        val label = modelId.ifBlank { "Auto" }
                        if (selected) {
                            Button(onClick = { preferredModel = modelId; prefs.preferredModel = modelId }) {
                                Text(label, fontSize = 11.sp, maxLines = 1, softWrap = false)
                            }
                        } else {
                            OutlinedButton(onClick = { preferredModel = modelId; prefs.preferredModel = modelId }) {
                                Text(label, fontSize = 11.sp, color = c.text, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
                val modelCaption = when {
                    loadingModels -> "Loading available live models from Gemini API…"
                    modelsError.isNotBlank() -> modelsError
                    availableLiveModels.isNotEmpty() -> "${availableLiveModels.size} live models fetched · Selected: ${preferredModel.ifBlank { "Auto" }}"
                    else -> "Save a Gemini API key to load available live models."
                }
                Spacer(Modifier.height(2.dp))
                Text(modelCaption, color = if (modelsError.isNotBlank()) c.danger else c.textSub, fontSize = 10.sp)
                if (voiceMode == LiveVoiceMode.GEMINI_TEXT_WITH_DEEPGRAM) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = deepgramKey,
                        onValueChange = { deepgramKey = it; prefs.deepgramApiKey = it },
                        label = { Text("Deepgram API Key (Keystore encrypted)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DEEPGRAM_VOICES.forEach { v ->
                            val selected = v.id == deepgramModel
                            if (selected) {
                                Button(onClick = { deepgramModel = v.id; prefs.deepgramModel = v.id }) {
                                    Text(v.label, fontSize = 11.sp)
                                }
                            } else {
                                OutlinedButton(onClick = { deepgramModel = v.id; prefs.deepgramModel = v.id }) {
                                    Text(v.label, fontSize = 11.sp, color = c.text)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = deepgramModel,
                        onValueChange = { deepgramModel = it; prefs.deepgramModel = it },
                        label = { Text("Deepgram Aura Voice Model") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "Auto voice: Deepgram Aura for English · Gemini Native for Bengali/Hindi",
                        color = c.textSub,
                        fontSize = 10.sp,
                    )
                }
                if (voiceMode == LiveVoiceMode.GEMINI_TEXT_WITH_CARTESIA) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = cartesiaKey,
                        onValueChange = { cartesiaKey = it; prefs.cartesiaApiKey = it },
                        label = { Text("Cartesia API Key (Keystore encrypted)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = cartesiaVoiceId,
                        onValueChange = { cartesiaVoiceId = it; prefs.cartesiaVoiceId = it },
                        label = { Text("Cartesia Voice ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Phone control & OCR tools", color = c.text, fontSize = 13.sp)
                        Text("Open apps, tap, type, SMS, OCR & AgentLoop tasks.", color = c.textSub, fontSize = 11.sp)
                    }
                    Switch(checked = phoneToolsEnabled, onCheckedChange = {
                        phoneToolsEnabled = it
                        prefs.phoneToolsEnabled = it
                    })
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Hands-free quick execution (dev)", color = c.text, fontSize = 13.sp)
                        Text("Kept enabled during development per owner plan.", color = c.textSub, fontSize = 11.sp)
                    }
                    Switch(checked = directAutopilot, onCheckedChange = {
                        directAutopilot = it
                        prefs.directAutopilot = it
                    })
                }
            }
        }

        Spacer(Modifier.height(24.dp))
    }
}
