package com.phoneuse.ui.chat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.livevoice.AetherModel
import com.phoneuse.livevoice.AetherOrbView
import com.phoneuse.livevoice.HomeGeminiLiveSession
import com.phoneuse.livevoice.LiveConnectionState
import com.phoneuse.livevoice.LiveOrbState
import com.phoneuse.livevoice.LiveVoicePrefs
import com.phoneuse.ui.theme.pu
import com.phoneuse.voice.LiveVoiceService

/**
 * Unified Home Screen stage hosting:
 * 1. Hero greeting (`Luimas / Your Voice. Your Control. / Show dashboard`) when idle.
 * 2. **ONE single persistent `AetherOrbView`** that smoothly scales UP from its small idle spot
 *    to fill the whole stage when voice starts — and smoothly shrinks back down when voice ends
 *    (zero WebView reload, zero jarring jump!).
 * 3. **In-place expandable `Full view` conversation overlay** rendered over the softly blurred
 *    Aether Core + HUD background (never redirects away from the Home Screen!).
 */
@Composable
internal fun HomeVoiceStage(
    current: Long?,
    phase: String,
    available: Boolean,
    onShowDashboard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val c = pu
    val livePrefs = remember(context) { LiveVoicePrefs(context) }
    LaunchedEffect(context) { LiveVoicePrefs.syncCoreConfig(context) }
    val coreConfig by LiveVoicePrefs.coreConfigFlow.collectAsState()
    val aetherModel = AetherModel.fromId(coreConfig.model)
    val savedGeminiKey by com.phoneuse.app.AppGraph.settings
        .providerKey(com.phoneuse.app.AuthMode.GEMINI)
        .collectAsState(initial = "")

    val geminiUi by HomeGeminiLiveSession.state.collectAsState()
    val turns by HomeGeminiLiveSession.turns.collectAsState()
    val geminiActive = HomeGeminiLiveSession.isActiveState(geminiUi)
    val classicActive = phase.isNotEmpty()
    val active = geminiActive || classicActive

    var transcriptExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(active) {
        if (!active) transcriptExpanded = false
    }

    fun allowed(name: String) = context.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED
    fun effectiveGeminiKey() = savedGeminiKey.trim().ifEmpty { livePrefs.geminiApiKey.trim() }
    fun shouldUseGeminiLive() = livePrefs.useGeminiLiveForHomeVoice && effectiveGeminiKey().isNotBlank()

    fun begin() {
        if (!available || active) return
        if (!allowed(Manifest.permission.RECORD_AUDIO)) {
            Toast.makeText(context, "Allow microphone access to start voice", Toast.LENGTH_SHORT).show()
            return
        }
        if (shouldUseGeminiLive()) {
            HomeGeminiLiveSession.start(context, effectiveGeminiKey())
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

    fun toggle() {
        when {
            geminiActive -> HomeGeminiLiveSession.stop()
            classicActive -> context.stopService(Intent(context, LiveVoiceService::class.java))
            else -> {
                val missing = mutableListOf<String>()
                if (!allowed(Manifest.permission.RECORD_AUDIO)) missing.add(Manifest.permission.RECORD_AUDIO)
                if (!shouldUseGeminiLive() && Build.VERSION.SDK_INT >= 33 && !allowed(Manifest.permission.POST_NOTIFICATIONS)) {
                    missing.add(Manifest.permission.POST_NOTIFICATIONS)
                }
                if (missing.isEmpty()) begin() else permissions.launch(missing.toTypedArray())
            }
        }
    }

    val talking by com.phoneuse.app.ReadAloud.speaking.collectAsState()
    val aiSpeaking = geminiActive && (geminiUi.orbState == LiveOrbState.SPEAKING || geminiUi.speakerRms > 0.025f)
    val stateLabel = when {
        geminiActive -> when {
            geminiUi.connectionState == LiveConnectionState.CONNECTING -> "Connecting"
            geminiUi.connectionState == LiveConnectionState.RECONNECTING -> "Reconnecting"
            aiSpeaking -> "Speaking"
            geminiUi.orbState == LiveOrbState.THINKING -> "Thinking"
            else -> "Listening"
        }
        talking && phase == "Working" -> "Speaking"
        else -> phase
    }
    val orbMode = when {
        geminiActive -> when {
            geminiUi.connectionState == LiveConnectionState.CONNECTING ||
                geminiUi.connectionState == LiveConnectionState.RECONNECTING -> "connecting"
            aiSpeaking -> "speaking"
            geminiUi.orbState == LiveOrbState.THINKING -> "thinking"
            else -> "listening"
        }
        talking && phase == "Working" -> "speaking"
        phase == "Working" -> "thinking"
        classicActive -> "listening"
        else -> "idle"
    }
    val orbRms = when {
        aiSpeaking -> maxOf(geminiUi.speakerRms, 0.36f)
        geminiActive -> geminiUi.micRms
        talking -> 0.58f
        classicActive -> 0.35f
        else -> 0f
    }

    val accent = Color(coreConfig.accentHex)
    val bgHex = if (c.dark) coreConfig.stageBgHex else "050c18"
    val labelText = if (active) "$stateLabel · End voice" else "Start voice"

    // Smooth 520ms morph parameters (single WebGL2 orb scales up & glides into center!)
    val morphSpec = tween<Float>(durationMillis = 520, easing = FastOutSlowInEasing)
    val expandFraction by animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = morphSpec,
        label = "orbExpand",
    )
    val heroAlpha by animateFloatAsState(
        targetValue = if (active) 0f else 1f,
        animationSpec = tween(durationMillis = 280),
        label = "heroAlpha",
    )
    val blurDp by animateFloatAsState(
        targetValue = if (transcriptExpanded && active) 16f else 0f,
        animationSpec = tween(durationMillis = 320, easing = FastOutSlowInEasing),
        label = "coreBlur",
    )

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        // FIXED WebView layout size + GPU-only scaleX/scaleY/translationY = silky 60-120fps expand/collapse!
        // (Previously animating Modifier.size resized the WebGL2 framebuffer every frame, dropping to 10-20fps.)
        val idleSize = 184.dp
        val maxStageSize = minOf(maxWidth, (maxHeight - 170.dp).coerceAtLeast(240.dp))
        val idleScale = (idleSize / maxStageSize).coerceIn(0.32f, 1f)
        val curScale = idleScale + (1f - idleScale) * expandFraction

        val density = LocalDensity.current
        // Vertical shift from centered active stage down to the resting idle slot above `Start voice`.
        val idleCenterYFromBottom = 88.dp + (idleSize / 2f)
        val activeCenterYFromBottom = maxHeight / 2f
        val shiftDownPx = with(density) { (activeCenterYFromBottom - idleCenterYFromBottom).toPx() }
        val curTranslationY = shiftDownPx * (1f - expandFraction)

        // 1. SINGLE persistent Aether Core (drawn FIRST so Show dashboard always stays tappable above it!)
        // GPU-only scaleX/scaleY/translationY = locked 60-120fps smooth expand/collapse (zero WebGL resize!).
        AetherOrbView(
            model = aetherModel,
            orbState = orbMode,
            rms = orbRms,
            config = coreConfig,
            bgHex = bgHex,
            compact = true,
            expanded = expandFraction > 0.65f,
            blurDp = blurDp,
            onClick = null,
            modifier = Modifier
                .align(Alignment.Center)
                .size(maxStageSize)
                .graphicsLayer {
                    scaleX = curScale
                    scaleY = curScale
                    translationY = curTranslationY
                },
        )

        // Exact-sized tap target for the orb (184dp when idle so it never blocks Show dashboard!)
        if (active || available) {
            Box(
                modifier = Modifier
                    .align(if (active) Alignment.Center else Alignment.BottomCenter)
                    .padding(bottom = if (active) 0.dp else 88.dp)
                    .size(if (active) maxStageSize else idleSize)
                    .clickable(
                        interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                        indication = null,
                    ) { if (transcriptExpanded) transcriptExpanded = false else toggle() },
            )
        }

        // 2. Hero title block (drawn ABOVE orb so Show dashboard is always clickable when idle)
        if (heroAlpha > 0.01f) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(bottom = 170.dp, start = 24.dp, end = 24.dp)
                    .alpha(heroAlpha),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Luimas", color = c.text, fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
                Text("Your Voice. Your Control.", color = c.textSub, fontSize = 15.sp)
                Text(
                    "Show dashboard",
                    modifier = Modifier
                        .clip(RoundedCornerShape(24.dp))
                        .background(if (c.dark) accent.copy(alpha = 0.16f) else c.accentSoft)
                        .clickable(enabled = !active, onClick = onShowDashboard)
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    color = if (c.dark) accent else c.accentText,
                )
            }
        }

        // 3. Compact top transcript banner (with in-place `Full view` toggle!)
        AnimatedVisibility(
            visible = geminiActive && !transcriptExpanded,
            enter = fadeIn(tween(260)),
            exit = fadeOut(tween(180)),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            val ttsBadge = geminiUi.activeVoiceLabel.ifBlank { livePrefs.voiceMode.label }
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(c.surface.copy(alpha = 0.80f))
                    .border(1.dp, accent.copy(alpha = 0.25f), RoundedCornerShape(14.dp))
                    .clickable { transcriptExpanded = true }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${geminiUi.activeModel.ifBlank { "gemini-3.8-live" }} · TTS: $ttsBadge",
                        color = c.textSub,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                    )
                    Text(
                        "Full view",
                        color = accent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { transcriptExpanded = true }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                if (geminiUi.userTranscript.isNotBlank()) {
                    Text("You: ${geminiUi.userTranscript}", color = c.textSub, fontSize = 12.sp, maxLines = 2)
                }
                Text(
                    geminiUi.assistantTranscript.ifBlank { "Listening… speak naturally in Bengali, Hindi or English." },
                    color = c.text,
                    fontSize = 13.sp,
                    maxLines = 3,
                )
            }
        }

        // 4. Expanded IN-PLACE frosted conversation overlay right over the blurred Aether Core!
        AnimatedVisibility(
            visible = geminiActive && transcriptExpanded,
            enter = fadeIn(tween(260)),
            exit = fadeOut(tween(200)),
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxSize()
                .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 92.dp),
        ) {
            val listState = rememberLazyListState()
            LaunchedEffect(turns.size, geminiUi.assistantTranscript, geminiUi.userTranscript) {
                if (turns.isNotEmpty()) listState.animateScrollToItem(turns.lastIndex)
            }
            val ttsBadge = geminiUi.activeVoiceLabel.ifBlank { livePrefs.voiceMode.label }
            Column(
                Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(coreConfig.stageBgColorLong).copy(alpha = 0.62f))
                    .border(1.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(20.dp))
                    .padding(14.dp),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { transcriptExpanded = false }
                        .padding(bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${geminiUi.activeModel.ifBlank { "gemini-3.8-live" }} · TTS: $ttsBadge",
                        color = c.textSub,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                    )
                    Text(
                        "Small view ▾",
                        color = accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(accent.copy(alpha = 0.14f))
                            .clickable { transcriptExpanded = false }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }

                if (turns.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(
                            "Listening… speak naturally in Bengali, Hindi or English.",
                            color = c.text,
                            fontSize = 15.sp,
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(turns, key = { it.id }) { turn ->
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = if (turn.isUser) Arrangement.End else Arrangement.Start,
                            ) {
                                Column(
                                    Modifier
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(
                                            if (turn.isUser) accent.copy(alpha = 0.20f)
                                            else c.surface.copy(alpha = 0.80f),
                                        )
                                        .border(
                                            1.dp,
                                            if (turn.isUser) accent.copy(alpha = 0.45f) else c.line,
                                            RoundedCornerShape(16.dp),
                                        )
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                ) {
                                    Text(
                                        if (turn.isUser) "You" else "Luimas",
                                        color = if (turn.isUser) accent else c.textSub,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        turn.text,
                                        color = c.text,
                                        fontSize = 15.sp,
                                        lineHeight = 22.sp,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 5. Bottom controls cluster: `Start voice` / `Listening · End voice`, `Prism`/`Ember` pills, `Mute`/`Stop AI`
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(bottom = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                labelText,
                color = if (active || c.dark) accent else c.accentText,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                fontSize = if (active) 14.sp else 13.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .clickable(enabled = active || available, role = Role.Button, onClickLabel = labelText) { toggle() }
                    .padding(horizontal = 14.dp, vertical = 4.dp),
            )

            if (!active) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AetherModel.entries.forEach { option ->
                        val selected = option == aetherModel
                        val dotColor = if (option == AetherModel.PRISM) Color(0xFF19D9ED) else Color(0xFFFFBF2C)
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (selected) dotColor.copy(alpha = 0.16f) else Color.Transparent)
                                .border(
                                    1.dp,
                                    if (selected) dotColor.copy(alpha = 0.7f) else c.line.copy(alpha = 0.55f),
                                    RoundedCornerShape(12.dp),
                                )
                                .clickable {
                                    livePrefs.aetherCoreModel = option.id
                                    livePrefs.companionId = "aether_${option.id}"
                                }
                                .padding(horizontal = 10.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(Modifier.size(6.dp).clip(RoundedCornerShape(3.dp)).background(dotColor))
                            Text(
                                if (option == AetherModel.PRISM) "Prism" else "Ember",
                                color = if (selected) c.text else c.textSub,
                                fontSize = 10.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                }
            } else if (geminiActive) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = { HomeGeminiLiveSession.setMuted(!geminiUi.muted) },
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 5.dp),
                    ) {
                        Text(if (geminiUi.muted) "Unmute" else "Mute", color = c.text, fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = { HomeGeminiLiveSession.interruptPlayback() },
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 5.dp),
                    ) {
                        Text("Stop AI", color = c.text, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}
