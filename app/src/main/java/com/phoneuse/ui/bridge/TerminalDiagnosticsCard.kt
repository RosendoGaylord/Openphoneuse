package com.phoneuse.ui.bridge

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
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
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.bridge.BridgeEventLog
import com.phoneuse.bridge.BridgeGraph
import com.phoneuse.bridge.ShellCapability
import com.phoneuse.bridge.ShizukuStatusSnapshot
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Phase 2.4 separate Terminal & Hybrid Backend Diagnostics section.
 * Exposes ONLY allowlisted read-only presets — never arbitrary shell execution.
 */
@Composable
fun TerminalDiagnosticsCard(
    graph: BridgeGraph,
    shizukuStatus: ShizukuStatusSnapshot,
    modifier: Modifier = Modifier,
) {
    val c = pu
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var expanded by remember { mutableStateOf(false) }
    var runningJob by remember { mutableStateOf<Job?>(null) }
    var lastOutput by remember { mutableStateOf("") }
    var lastMeta by remember { mutableStateOf("") }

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
                Text("Terminal & Hybrid Diagnostics", color = c.text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text(
                    "Native API: ON · Shizuku Shell: ${if (shizukuStatus.isUsable) "READY (UID ${shizukuStatus.serverUid ?: "?"})" else shizukuStatus.state.label} · Termux: ${if (termuxInstalled) "Installed" else "Not found"}",
                    color = c.textSub,
                    fontSize = 11.sp,
                )
            }
            TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "Hide" else "Open", color = c.accentText, fontSize = 13.sp)
            }
        }

        if (expanded) {
            Spacer(Modifier.height(6.dp))
            Text(
                "Allowlisted read-only presets (no arbitrary shell execution). Shell output is untrusted data.",
                color = c.textSub,
                fontSize = 11.sp,
            )
            Spacer(Modifier.height(8.dp))

            // Native Android API presets (zero shell, zero AI)
            Text("Native Android API (Fast)", color = c.text, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(4.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(
                    "Battery" to "get_battery_info",
                    "RAM" to "get_memory_info",
                    "Storage" to "get_storage_info",
                    "Device" to "get_device_info",
                    "Network" to "get_network_info",
                ).forEach { (label, cap) ->
                    OutlinedButton(
                        enabled = runningJob == null,
                        onClick = {
                            runningJob = scope.launch {
                                try {
                                    val r = graph.actionExecutor.runDeviceInfo(cap)
                                    lastMeta = "backend=${r.source} · ok=${r.ok} · ${r.durationMs}ms"
                                    lastOutput = buildString {
                                        appendLine(r.summary)
                                        r.fields.forEach { (k, v) -> appendLine("  $k = $v") }
                                    }.trim()
                                } finally {
                                    runningJob = null
                                }
                            }
                        },
                    ) { Text(label, fontSize = 12.sp) }
                }
            }

            Spacer(Modifier.height(8.dp))
            // Shizuku Allowlisted Shell presets
            Text("Shizuku Shell (Allowlisted UID 2000)", color = c.text, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(4.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ShellCapability.entries.forEach { cap ->
                    OutlinedButton(
                        enabled = runningJob == null && shizukuStatus.isUsable,
                        onClick = {
                            runningJob = scope.launch {
                                try {
                                    val r = graph.structuredShellBackend.execute(cap)
                                    lastMeta = "backend=shizuku_shell · exit=${r.exitCode} · ok=${r.ok} · ${r.durationMs}ms" +
                                        (if (r.timedOut) " · TIMEOUT" else "") +
                                        (if (r.truncated) " · TRUNCATED" else "")
                                    lastOutput = buildString {
                                        appendLine(r.summary)
                                        if (r.parsedFields.isNotEmpty()) {
                                            r.parsedFields.forEach { (k, v) -> appendLine("  $k = $v") }
                                        }
                                        if (r.stderrPreview.isNotBlank()) appendLine("stderr: ${r.stderrPreview}")
                                    }.trim()
                                } finally {
                                    runningJob = null
                                }
                            }
                        },
                    ) { Text(cap.label, fontSize = 11.sp) }
                }
            }

            if (runningJob != null || lastOutput.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (runningJob != null) "Executing…" else lastMeta,
                        color = c.textSub,
                        fontSize = 11.sp,
                        modifier = Modifier.weight(1f),
                    )
                    if (runningJob != null) {
                        TextButton(onClick = {
                            runningJob?.cancel()
                            runningJob = null
                            graph.shizukuExecutor.cancelActive()
                            lastMeta = "CANCELLED"
                        }) { Text("Cancel", color = c.danger, fontSize = 12.sp) }
                    } else {
                        TextButton(onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val sanitized = BridgeEventLog.redact("$lastMeta\n$lastOutput")
                            cm.setPrimaryClip(ClipData.newPlainText("Luimas Diagnostics", sanitized))
                            Toast.makeText(context, "Copied sanitized diagnostics", Toast.LENGTH_SHORT).show()
                        }) { Text("Copy", color = c.accentText, fontSize = 12.sp) }
                    }
                }
                if (lastOutput.isNotEmpty()) {
                    Text(
                        BridgeEventLog.redact(lastOutput),
                        color = c.text,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(c.bg)
                            .padding(8.dp),
                    )
                }
            }
        }
    }
}
