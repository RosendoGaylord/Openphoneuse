package com.phoneuse.ui.bridge

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.bridge.BridgeGraph
import com.phoneuse.bridge.ExecutionMode
import com.phoneuse.bridge.freeai.FreeAiCommandOutcome
import com.phoneuse.bridge.freeai.FreeAiModelInfo
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.launch

/**
 * Separate optional FreeAi background worker configuration + Phase 3.1 Execution Mode selector.
 * Keeps original Luimas chat/provider settings completely untouched.
 */
@Composable
fun FreeAiSetupCard(
    graph: BridgeGraph,
    selectedMode: ExecutionMode,
    onModeChanged: (ExecutionMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = pu
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = graph.freeAiPrefs

    var expanded by remember { mutableStateOf(false) }
    var enabled by remember { mutableStateOf(prefs.enabled) }
    var privacyAck by remember { mutableStateOf(prefs.privacyAcknowledged) }
    var portInput by remember { mutableStateOf(prefs.port.toString()) }
    var tokenInput by remember { mutableStateOf(prefs.authToken) }
    var modelInput by remember { mutableStateOf(prefs.selectedModel) }
    var reuseConv by remember { mutableStateOf(prefs.reuseConversation) }
    var allowFallback by remember { mutableStateOf(prefs.allowFallbackToChatGpt) }
    var busy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("Not checked yet (Termux worker not tested on device)") }
    var lastLatencyMs by remember { mutableStateOf(0L) }
    var models by remember { mutableStateOf<List<FreeAiModelInfo>>(emptyList()) }

    val termuxInstalled = remember(context) {
        runCatching { context.packageManager.getPackageInfo("com.termux", 0) != null }.getOrDefault(false)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(c.surface)
            .border(1.dp, c.line, RoundedCornerShape(14.dp))
            .padding(12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("AI Provider Routing & FreeAi (Optional)", color = c.text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text(
                    "Mode: ${selectedMode.label} · FreeAi: ${if (enabled && privacyAck) "Enabled" else "Off"} · Termux: ${if (termuxInstalled) "Installed" else "Not found"}",
                    color = c.textSub,
                    fontSize = 11.sp,
                )
            }
            TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "Hide" else "Configure", color = c.accentText, fontSize = 13.sp)
            }
        }

        if (expanded) {
            Spacer(Modifier.height(6.dp))
            Text("Execution Mode", color = c.text, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(4.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ExecutionMode.entries.forEach { mode ->
                    if (mode == selectedMode) {
                        Button(onClick = { onModeChanged(mode) }) { Text(mode.label, fontSize = 11.sp) }
                    } else {
                        OutlinedButton(onClick = { onModeChanged(mode) }) { Text(mode.label, fontSize = 11.sp) }
                    }
                }
            }
            Text(selectedMode.description, color = c.textSub, fontSize = 11.sp)

            Spacer(Modifier.height(10.dp))
            // Privacy disclosure banner
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0x22B06000))
                    .border(1.dp, Color(0xFFB06000), RoundedCornerShape(10.dp))
                    .padding(10.dp),
            ) {
                Text("Third-Party Online Service Disclosure", color = Color(0xFFB06000), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                Text(
                    "Even though the FreeAi worker runs locally in Termux on your phone, prompts are sent to https://www.yiaho.com (a third-party website). Model labels are website labels, not independently verified official APIs. Sensitive tasks are never silently routed here.",
                    color = c.text,
                    fontSize = 11.sp,
                )
            }

            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Acknowledge third-party privacy notice", color = c.text, fontSize = 12.sp, modifier = Modifier.weight(1f))
                Switch(checked = privacyAck, onCheckedChange = {
                    privacyAck = it
                    prefs.privacyAcknowledged = it
                })
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Enable FreeAi background provider", color = c.text, fontSize = 12.sp, modifier = Modifier.weight(1f))
                Switch(checked = enabled, onCheckedChange = {
                    enabled = it
                    prefs.enabled = it
                })
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Reuse conversation", color = c.text, fontSize = 12.sp, modifier = Modifier.weight(1f))
                Switch(checked = reuseConv, onCheckedChange = {
                    reuseConv = it
                    prefs.reuseConversation = it
                })
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Allow ChatGPT fallback in Auto mode", color = c.text, fontSize = 12.sp, modifier = Modifier.weight(1f))
                Switch(checked = allowFallback, onCheckedChange = {
                    allowFallback = it
                    prefs.allowFallbackToChatGpt = it
                })
            }

            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = portInput,
                    onValueChange = { v ->
                        portInput = v.filter { it.isDigit() }.take(5)
                        portInput.toIntOrNull()?.let { if (it in 1024..65535) prefs.port = it }
                    },
                    label = { Text("Loopback Port", fontSize = 11.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = modelInput,
                    onValueChange = {
                        modelInput = it.trim()
                        prefs.selectedModel = modelInput
                    },
                    label = { Text("Model ID", fontSize = 11.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(6.dp))
            var revealToken by remember { mutableStateOf(false) }
            OutlinedTextField(
                value = tokenInput,
                onValueChange = {
                    tokenInput = it.trim()
                    prefs.authToken = tokenInput
                },
                label = { Text("Bearer Token (from .freeai-token, never logged)", fontSize = 11.sp) },
                singleLine = true,
                visualTransformation = if (revealToken) {
                    androidx.compose.ui.text.input.VisualTransformation.None
                } else {
                    androidx.compose.ui.text.input.PasswordVisualTransformation()
                },
                trailingIcon = {
                    TextButton(onClick = { revealToken = !revealToken }) {
                        Text(if (revealToken) "Hide" else "Show", fontSize = 11.sp, color = c.accentText)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            try {
                                val h = graph.freeAiProvider.client.health()
                                lastLatencyMs = h.latencyMs
                                statusText = if (h.ok) {
                                    "HEALTHY (${h.latencyMs}ms) · browser=${h.browserRunning} · busy=${h.busy} · model=${h.activeModel}"
                                } else {
                                    "UNAVAILABLE (${h.errorCode}): ${h.message}"
                                }
                                if (h.ok) {
                                    val (list, _) = graph.freeAiProvider.client.models()
                                    models = list
                                }
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text("Test Connection", fontSize = 12.sp) }

                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            try {
                                when (val res = graph.freeAiProvider.runRoundTripTest()) {
                                    is FreeAiCommandOutcome.ValidCommand -> {
                                        lastLatencyMs = res.latencyMs
                                        statusText = "JSON PASS (${res.latencyMs}ms): action=${res.parsed.action.wireName} via ${res.source}"
                                    }
                                    is FreeAiCommandOutcome.ProtocolError -> {
                                        lastLatencyMs = res.latencyMs
                                        statusText = "JSON ERROR (${res.errorCode}): ${res.reason}"
                                    }
                                    is FreeAiCommandOutcome.ProviderFailure -> {
                                        lastLatencyMs = res.latencyMs
                                        statusText = "PROVIDER ERROR (${res.errorCode}): ${res.message}"
                                    }
                                }
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text("Test JSON Round Trip", fontSize = 12.sp) }
            }

            if (models.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    models.forEach { m ->
                        OutlinedButton(onClick = {
                            modelInput = m.id
                            prefs.selectedModel = m.id
                            scope.launch {
                                val (ok, msg) = graph.freeAiProvider.client.selectModel(m.id)
                                statusText = if (ok) "Selected model: $msg" else "Model switch error: $msg"
                            }
                        }) { Text(m.id, fontSize = 11.sp) }
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            Text(
                "Status: $statusText" + (if (lastLatencyMs > 0) " · ${lastLatencyMs}ms" else ""),
                color = c.textSub,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Termux setup (non-destructive): run install-termux.sh from freeai-worker/, then `cd ~/luimas-freeai-worker && node freeai-worker.js` and paste `.freeai-token` above.",
                color = c.textSub,
                fontSize = 10.sp,
            )
        }
    }
}
