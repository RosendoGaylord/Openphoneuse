package com.phoneuse.ui.bridge

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.bridge.BridgeConstants
import com.phoneuse.bridge.BridgeEventLog
import com.phoneuse.bridge.BridgeGraph
import com.phoneuse.bridge.DiagnosticStatus
import com.phoneuse.bridge.DiagnosticTestId
import com.phoneuse.bridge.PrototypeTask
import com.phoneuse.bridge.RoundTripStage
import com.phoneuse.bridge.ShizukuState
import com.phoneuse.bridge.StageStatus
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.launch

/**
 * Experimental diagnostics & test console for the official ChatGPT Android bridge,
 * optional Shizuku backend, LUIMAS_V1 protocol, and Phase 6 prototype tasks.
 */
@Composable
fun ChatGPTBridgeScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = pu
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val graph = remember(context) { BridgeGraph.get(context) }

    val a11yConnected by PhoneUseAccessibilityService.connected.collectAsState()
    val shizukuStatus by graph.shizukuManager.status.collectAsState()
    val testResults by graph.bridge.diagnosticResults.collectAsState()
    val stageReports by graph.bridge.stageReports.collectAsState()
    val logs by BridgeEventLog.flow.collectAsState()

    var chatGptInfo by remember { mutableStateOf(graph.bridge.queryChatGPTPackage()) }
    var busyLabel by remember { mutableStateOf<String?>(null) }
    var emergencyStopped by remember { mutableStateOf(graph.securityManager.isEmergencyStopped) }
    var safeTestText by remember { mutableStateOf("") }
    var shizukuProbeOutput by remember { mutableStateOf("") }
    var sendFeedbackToChatGpt by remember { mutableStateOf(false) }

    DisposableEffect(graph) {
        graph.shizukuManager.refreshStatus()
        onDispose { }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(c.bg)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        // Header
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) {
                Text("‹ Back", color = c.accentText, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
            Spacer(Modifier.weight(1f))
            Text(
                "ChatGPT Bridge",
                color = c.text,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.weight(1f))
            TextButton(onClick = {
                chatGptInfo = graph.bridge.queryChatGPTPackage()
                graph.shizukuManager.refreshStatus()
            }) {
                Text("Refresh", color = c.accentText, fontSize = 14.sp)
            }
        }

        Spacer(Modifier.height(6.dp))
        Text(
            "Experimental · Non-root · Official com.openai.chatgpt (unmodified)",
            color = c.textSub,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(12.dp))

        // Emergency stop bar
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(if (emergencyStopped) Color(0x33D93025) else c.surface)
                .border(1.dp, if (emergencyStopped) c.danger else c.line, RoundedCornerShape(14.dp))
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (emergencyStopped) "Emergency Stop ACTIVE" else "Safety & Emergency Stop",
                    color = if (emergencyStopped) c.danger else c.text,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                )
                Text(
                    busyLabel?.let { "Running: $it" } ?: "Idle · User authorization required for tasks",
                    color = c.textSub,
                    fontSize = 12.sp,
                )
            }
            if (emergencyStopped) {
                OutlinedButton(onClick = {
                    graph.securityManager.clearEmergencyStop()
                    emergencyStopped = false
                }) {
                    Text("Reset", color = c.text, fontSize = 13.sp)
                }
            } else {
                Button(
                    onClick = {
                        graph.securityManager.triggerEmergencyStop("Emergency Stop pressed in Bridge UI")
                        graph.sessionManager.cancelActive("Emergency Stop")
                        graph.accessibilityExecutor.cancelActive()
                        graph.shizukuExecutor.cancelActive()
                        emergencyStopped = true
                        busyLabel = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = c.danger),
                ) {
                    Text("STOP", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // Status Card
        SectionTitle("Environment Status")
        CardBox {
            StatusRow("Accessibility Service", if (a11yConnected) "Connected" else "Off", a11yConnected)
            StatusRow(
                "ChatGPT (${BridgeConstants.CHATGPT_PACKAGE})",
                if (chatGptInfo.installed) "v${chatGptInfo.versionName ?: "?"} · DeepLink=${chatGptInfo.supportsHttpsConversationLink}" else "Not installed",
                chatGptInfo.installed,
            )
            StatusRow(
                "Shizuku (optional)",
                shizukuStatus.state.label + (shizukuStatus.serverUid?.let { " (UID $it)" } ?: ""),
                shizukuStatus.isUsable,
            )
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val res = graph.bridge.openChatGPT()
                            Toast.makeText(context, res.message, Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Open ChatGPT", fontSize = 12.sp, color = c.text)
                }
                if (shizukuStatus.state == ShizukuState.PERMISSION_REQUIRED) {
                    Button(
                        onClick = { graph.shizukuManager.requestPermission() },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Grant Shizuku", fontSize = 12.sp)
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            busyLabel = "Shizuku Probe"
                            scope.launch {
                                shizukuProbeOutput = graph.shizukuExecutor.runProbeReport()
                                BridgeEventLog.info("ShizukuProbe", shizukuProbeOutput)
                                busyLabel = null
                            }
                        },
                        enabled = busyLabel == null,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Probe Shizuku", fontSize = 12.sp, color = c.text)
                    }
                }
            }
            if (shizukuProbeOutput.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    shizukuProbeOutput,
                    color = c.textSub,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        // Safe local test field (Prototype Task #4)
        SectionTitle("Safe Local Test Field (Task 4)")
        CardBox {
            OutlinedTextField(
                value = safeTestText,
                onValueChange = { safeTestText = it },
                label = { Text("Safe test field") },
                placeholder = { Text("Non-sensitive text for typing verification") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = "Safe test field" },
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Used only for verifying LUIMAS_V1 text entry safely inside Luimas.",
                color = c.textSub,
                fontSize = 11.sp,
            )
        }

        Spacer(Modifier.height(16.dp))

        // Round-Trip Stage Breakdown & Manual-Send Diagnostic Mode
        SectionTitle("Round-Trip Stages & Manual-Send Mode")
        CardBox {
            Text(
                "Note: When running T01/T02 directly here, Luimas itself is in foreground. Use 'Open ChatGPT' or the modes below to test ChatGPT while keeping it in front.",
                color = c.textSub,
                fontSize = 11.sp,
            )
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        busyLabel = "Manual-Send Mode"
                        Toast.makeText(context, "Opening ChatGPT — press Send manually after probe is inserted", Toast.LENGTH_LONG).show()
                        scope.launch {
                            val res = graph.bridge.runManualSendDiagnostic()
                            Toast.makeText(context, "${res.status}: ${res.summary}", Toast.LENGTH_LONG).show()
                            busyLabel = null
                        }
                    },
                    enabled = busyLabel == null && !emergencyStopped,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Manual Send Mode", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = {
                        busyLabel = "Observe Reply Only"
                        Toast.makeText(context, "Opening ChatGPT to observe next reply", Toast.LENGTH_SHORT).show()
                        scope.launch {
                            val res = graph.bridge.observeOnlyManualResponse()
                            Toast.makeText(context, "${res.status}: ${res.summary}", Toast.LENGTH_LONG).show()
                            busyLabel = null
                        }
                    },
                    enabled = busyLabel == null && !emergencyStopped,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Observe Reply", fontSize = 12.sp, color = c.text)
                }
            }
            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = {
                    busyLabel = "Live Tree Dump"
                    Toast.makeText(context, "Opening ChatGPT to capture live node diagnostics…", Toast.LENGTH_SHORT).show()
                    scope.launch {
                        graph.bridge.captureChatGPTLiveComparison(launchIfNeeded = true)
                        Toast.makeText(context, "Live tree dump added to Diagnostic Logs", Toast.LENGTH_LONG).show()
                        busyLabel = null
                    }
                },
                enabled = busyLabel == null && !emergencyStopped,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Capture Live ChatGPT Tree (A11y + Shizuku)", fontSize = 12.sp, color = c.text)
            }
            Spacer(Modifier.height(10.dp))
            for (stage in RoundTripStage.entries) {
                val report = stageReports[stage]
                val st = report?.status ?: StageStatus.PENDING
                val stColor = when (st) {
                    StageStatus.PASS -> Color(0xFF1E8E3E)
                    StageStatus.FAIL -> c.danger
                    StageStatus.RUNNING -> Color(0xFF1A73E8)
                    StageStatus.BLOCKED -> Color(0xFFB06000)
                    StageStatus.PENDING, StageStatus.SKIPPED -> c.textSub
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stage.label, color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(report?.summary ?: "Not run", color = c.textSub, fontSize = 11.sp)
                    }
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(stColor.copy(alpha = 0.14f))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(st.name, color = stColor, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // Communication Tester (T01–T12)
        SectionTitle("Communication Tester (T01–T12)")
        CardBox {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        busyLabel = "Read-only T01–T07, T12"
                        scope.launch {
                            graph.bridge.runReadOnlyDiagnostics()
                            busyLabel = null
                        }
                    },
                    enabled = busyLabel == null && !emergencyStopped,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Run Safe Tests", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = {
                        busyLabel = "T11 Round Trip"
                        scope.launch {
                            graph.bridge.runSingleTest(DiagnosticTestId.T11)
                            busyLabel = null
                        }
                    },
                    enabled = busyLabel == null && !emergencyStopped,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Run T11 Trip", fontSize = 12.sp, color = c.text)
                }
            }
            Spacer(Modifier.height(8.dp))
            for (id in DiagnosticTestId.entries) {
                val r = testResults[id]
                val status = r?.status ?: DiagnosticStatus.NOT_TESTED
                val badgeColor = when (status) {
                    DiagnosticStatus.PASS -> Color(0xFF1E8E3E)
                    DiagnosticStatus.FAIL -> c.danger
                    DiagnosticStatus.BLOCKED -> Color(0xFFB06000)
                    DiagnosticStatus.NOT_TESTED -> c.textSub
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${id.code} · ${id.title}",
                            color = c.text,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            r?.summary ?: "Not run yet",
                            color = c.textSub,
                            fontSize = 11.sp,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(badgeColor.copy(alpha = 0.14f))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(
                            status.name.replace('_', ' '),
                            color = badgeColor,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    TextButton(
                        onClick = {
                            busyLabel = id.code
                            scope.launch {
                                graph.bridge.runSingleTest(id)
                                busyLabel = null
                            }
                        },
                        enabled = busyLabel == null && !emergencyStopped,
                    ) {
                        Text("Run", fontSize = 11.sp, color = c.accentText)
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // Phase 6 Prototype Tasks
        SectionTitle("Prototype Tasks (1–6)")
        CardBox {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Insert result back into ChatGPT", color = c.text, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Switch(checked = sendFeedbackToChatGpt, onCheckedChange = { sendFeedbackToChatGpt = it })
            }
            Spacer(Modifier.height(6.dp))
            for (task in PrototypeTask.entries) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("${task.number}. ${task.title}", color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(task.description, color = c.textSub, fontSize = 11.sp)
                    }
                    OutlinedButton(
                        onClick = {
                            busyLabel = task.title
                            scope.launch {
                                val res = graph.prototypeRunner.execute(
                                    task = task,
                                    sendToChatGPT = sendFeedbackToChatGpt,
                                    safeFieldWriter = if (task == PrototypeTask.SAFE_TYPE) {
                                        { value -> safeTestText = value; safeTestText == value }
                                    } else null,
                                )
                                Toast.makeText(context, "${res.status}: ${res.result}", Toast.LENGTH_LONG).show()
                                busyLabel = null
                            }
                        },
                        enabled = busyLabel == null && !emergencyStopped,
                    ) {
                        Text("Run", fontSize = 12.sp, color = c.text)
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // Diagnostic Logs
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SectionTitle("Diagnostic Logs (${logs.size})")
            Spacer(Modifier.weight(1f))
            TextButton(onClick = {
                val cm = context.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("Luimas Bridge Diagnostics", BridgeEventLog.exportText()))
                Toast.makeText(context, "Diagnostic logs copied", Toast.LENGTH_SHORT).show()
            }) {
                Text("Copy", fontSize = 12.sp, color = c.accentText)
            }
            TextButton(onClick = { BridgeEventLog.clear() }) {
                Text("Clear", fontSize = 12.sp, color = c.danger)
            }
        }
        CardBox {
            if (logs.isEmpty()) {
                Text("No diagnostic entries yet.", color = c.textSub, fontSize = 12.sp)
            } else {
                val tail = logs.takeLast(40).joinToString("\n") { it.formatLine() }
                Text(
                    tail,
                    color = c.textSub,
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        Text(
            "Attributions: OpenPhoneUse (MIT), Minitap mobile-use architectural patterns (Apache 2.0), Shizuku-API (MIT / Apache 2.0).",
            color = c.textSub,
            fontSize = 10.sp,
        )
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        color = pu.text,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(bottom = 6.dp, start = 2.dp),
    )
}

@Composable
private fun CardBox(content: @Composable () -> Unit) {
    val c = pu
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(c.surface)
            .border(1.dp, c.line, RoundedCornerShape(14.dp))
            .padding(12.dp),
    ) {
        content()
    }
}

@Composable
private fun StatusRow(label: String, value: String, ok: Boolean) {
    val c = pu
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(if (ok) Color(0xFF1E8E3E) else Color(0xFFB06000)),
        )
        Spacer(Modifier.width(8.dp))
        Text(label, color = c.text, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text(value, color = c.textSub, fontSize = 12.sp)
    }
}
