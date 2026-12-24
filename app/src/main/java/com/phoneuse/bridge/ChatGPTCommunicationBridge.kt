package com.phoneuse.bridge

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.phoneuse.bridge.shizuku.ShizukuManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ChatGPTPackageInfo(
    val installed: Boolean,
    val versionName: String? = null,
    val versionCode: Long? = null,
    val hasLauncherIntent: Boolean = false,
    val supportsHttpsConversationLink: Boolean = false,
)

/**
 * Coordinates official non-root communication paths with `com.openai.chatgpt`.
 * Never modifies ChatGPT APK, never intercepts private traffic, never reads private storage,
 * and never extracts auth tokens.
 *
 * Implements the live diagnostic tester for T01–T12, honestly reporting PASS / FAIL / BLOCKED / NOT_TESTED.
 */
class ChatGPTCommunicationBridge(
    private val context: Context,
    val accessibilityExecutor: AccessibilityExecutor,
    val shizukuManager: ShizukuManager,
    val shizukuExecutor: ShizukuExecutor,
    val visionFallbackExecutor: VisionFallbackExecutor,
    val securityManager: SecurityManager,
    val sessionManager: TaskSessionManager,
    val errorRecoveryManager: ErrorRecoveryManager,
) {
    private val _results = MutableStateFlow<Map<DiagnosticTestId, DiagnosticTestResult>>(
        DiagnosticTestId.entries.associateWith {
            DiagnosticTestResult(it, DiagnosticStatus.NOT_TESTED, "Not run yet")
        },
    )
    val diagnosticResults: StateFlow<Map<DiagnosticTestId, DiagnosticTestResult>> = _results.asStateFlow()

    fun queryChatGPTPackage(): ChatGPTPackageInfo {
        val pm = context.packageManager
        return try {
            val info = pm.getPackageInfo(BridgeConstants.CHATGPT_PACKAGE, 0)
            val launch = pm.getLaunchIntentForPackage(BridgeConstants.CHATGPT_PACKAGE) != null
            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://chatgpt.com/c/example"))
                .setPackage(BridgeConstants.CHATGPT_PACKAGE)
            val supportsDeepLink = pm.queryIntentActivities(viewIntent, 0).isNotEmpty()
            ChatGPTPackageInfo(
                installed = true,
                versionName = info.versionName,
                versionCode = info.longVersionCode,
                hasLauncherIntent = launch,
                supportsHttpsConversationLink = supportsDeepLink,
            )
        } catch (_: PackageManager.NameNotFoundException) {
            ChatGPTPackageInfo(installed = false)
        } catch (_: RuntimeException) {
            ChatGPTPackageInfo(installed = false)
        }
    }

    /** Opens the official ChatGPT app via standard launcher intent. */
    suspend fun openChatGPT(): BridgeActionOutcome {
        if (accessibilityExecutor.isAvailable()) {
            return accessibilityExecutor.openApp(BridgeConstants.CHATGPT_PACKAGE)
        }
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(BridgeConstants.CHATGPT_PACKAGE)
                ?: return BridgeActionOutcome(false, ExecutionBackend.NONE, "ChatGPT app not installed or no launch intent", "CHATGPT_MISSING")
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            delay(500L)
            BridgeActionOutcome(true, ExecutionBackend.NONE, "Launched ChatGPT via standard Android intent")
        } catch (t: Throwable) {
            BridgeActionOutcome(false, ExecutionBackend.NONE, t.message ?: "Failed to launch ChatGPT", "LAUNCH_FAILED")
        }
    }

    /**
     * Opens an existing conversation via ChatGPT's supported https://chatgpt.com/c/<id> App Link.
     * Note: No public intent injects prompt text directly into the composer.
     */
    fun openConversationDeepLink(conversationId: String): Boolean {
        val clean = conversationId.trim()
        if (!Regex("""^[a-zA-Z0-9\-]{6,128}$""").matches(clean)) return false
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://chatgpt.com/c/$clean")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                setPackage(BridgeConstants.CHATGPT_PACKAGE)
            }
            context.startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun inspectChatGPTScreen(): ChatGPTInspection {
        val state = accessibilityExecutor.readScreen(maxNodes = 1200)
        return ChatGPTNodeInspector.inspect(state?.snapshot)
    }

    suspend fun sendMessageToChatGPT(message: String, autoSubmit: Boolean = false): BridgeActionOutcome {
        if (securityManager.isEmergencyStopped) {
            return BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "Emergency stop active", "EMERGENCY_STOPPED")
        }
        if (!accessibilityExecutor.isAvailable()) {
            return BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "Accessibility Service not enabled", "ACCESSIBILITY_OFF")
        }
        val currentPkg = accessibilityExecutor.foregroundPackage()
        if (currentPkg != BridgeConstants.CHATGPT_PACKAGE) {
            val launched = openChatGPT()
            if (!launched.ok) return launched
            delay(900L)
        }
        val inspection = inspectChatGPTScreen()
        if (!inspection.isChatGPTForeground) {
            return BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "ChatGPT is not in foreground", "NOT_FOREGROUND")
        }
        if (inspection.isVoiceModeLikely) {
            return BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "ChatGPT is in Voice Mode (no text composer)", "VOICE_MODE_ACTIVE")
        }
        val field = inspection.inputField
            ?: return BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "ChatGPT input field not found", "COMPOSER_NOT_FOUND")
        val typed = accessibilityExecutor.setTextOnNode(field, message)
        if (!typed.ok) return typed

        if (!autoSubmit) {
            return typed.copy(message = "Inserted message into ChatGPT input field (awaiting user Send)")
        }
        delay(250L)
        val afterType = inspectChatGPTScreen()
        val sendBtn = afterType.sendButton
            ?: return BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "Send button not located after typing", "SEND_BUTTON_NOT_FOUND")
        val clicked = accessibilityExecutor.clickNode(sendBtn)
        return if (clicked.ok) {
            BridgeActionOutcome(true, ExecutionBackend.ACCESSIBILITY, "Message inserted and Send button activated")
        } else {
            clicked
        }
    }

    /** Runs safe non-destructive read-only diagnostics (T01–T07, T12). */
    suspend fun runReadOnlyDiagnostics() {
        val pkgInfo = queryChatGPTPackage()
        BridgeEventLog.info(
            "BridgeDiagnostics",
            "Starting read-only diagnostics (chatgptInstalled=${pkgInfo.installed}, v=${pkgInfo.versionName ?: "?"})",
        )
        runT01()
        val inspection = runT02()
        runT03(inspection)
        runT04(inspection)
        runT05(inspection)
        runT06(inspection)
        runT07(inspection)
        runT12(inspection)
    }

    /** Runs a single diagnostic test by ID. Interactive tests (T08–T11) must be explicitly triggered by user. */
    suspend fun runSingleTest(id: DiagnosticTestId): DiagnosticTestResult {
        if (securityManager.isEmergencyStopped) {
            return putResult(DiagnosticTestResult(id, DiagnosticStatus.BLOCKED, "Emergency stop is active"))
        }
        return when (id) {
            DiagnosticTestId.T01 -> runT01()
            DiagnosticTestId.T02 -> { runT02(); _results.value.getValue(id) }
            DiagnosticTestId.T03 -> runT03(inspectChatGPTScreen())
            DiagnosticTestId.T04 -> runT04(inspectChatGPTScreen())
            DiagnosticTestId.T05 -> runT05(inspectChatGPTScreen())
            DiagnosticTestId.T06 -> runT06(inspectChatGPTScreen())
            DiagnosticTestId.T07 -> runT07(inspectChatGPTScreen())
            DiagnosticTestId.T08 -> runT08InsertProbe(autoSubmit = false)
            DiagnosticTestId.T09 -> runT09SendProbe()
            DiagnosticTestId.T10 -> runT10ObserveResponse()
            DiagnosticTestId.T11 -> runT11RoundTrip()
            DiagnosticTestId.T12 -> runT12(inspectChatGPTScreen())
        }
    }

    private suspend fun runT01(): DiagnosticTestResult {
        val start = System.currentTimeMillis()
        if (!accessibilityExecutor.isAvailable() && !shizukuExecutor.isAvailable()) {
            return putResult(
                DiagnosticTestResult(
                    DiagnosticTestId.T01, DiagnosticStatus.BLOCKED,
                    "Enable Accessibility Service (or optional Shizuku) first",
                    durationMs = System.currentTimeMillis() - start,
                ),
            )
        }
        val fgA11y = if (accessibilityExecutor.isAvailable()) accessibilityExecutor.foregroundPackage() else null
        val fgShizuku = if (fgA11y == null && shizukuExecutor.isAvailable()) shizukuExecutor.foregroundPackage() else null
        val fg = fgA11y ?: fgShizuku
        val backend = if (fgA11y != null) ExecutionBackend.ACCESSIBILITY else ExecutionBackend.SHIZUKU
        val ok = fg == BridgeConstants.CHATGPT_PACKAGE
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T01,
                status = if (ok) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = if (ok) "Detected ${BridgeConstants.CHATGPT_PACKAGE} in foreground" else "Observed foreground: ${fg ?: "none"}",
                details = "Bring official ChatGPT app to foreground before running T01–T07, or use 'Open ChatGPT' first.",
                backend = backend,
                durationMs = System.currentTimeMillis() - start,
            ),
        )
    }

    private suspend fun runT02(): ChatGPTInspection? {
        val start = System.currentTimeMillis()
        if (!accessibilityExecutor.isAvailable()) {
            putResult(
                DiagnosticTestResult(
                    DiagnosticTestId.T02, DiagnosticStatus.BLOCKED,
                    "Accessibility Service is not enabled",
                    durationMs = System.currentTimeMillis() - start,
                ),
            )
            return null
        }
        val state = accessibilityExecutor.readScreen(maxNodes = 1200)
        val inspection = ChatGPTNodeInspector.inspect(state?.snapshot)
        val ok = state != null && state.nodeCount > 0 && inspection.isChatGPTForeground
        val status = when {
            ok -> DiagnosticStatus.PASS
            state != null && !inspection.isChatGPTForeground -> DiagnosticStatus.FAIL
            else -> DiagnosticStatus.FAIL
        }
        putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T02,
                status = status,
                summary = if (ok) "Retrieved ${inspection.totalNodeCount} nodes (truncated=${state?.truncated})"
                else "Tree empty or wrong app (nodes=${inspection.totalNodeCount}, pkg=${state?.packageName ?: "null"})",
                details = inspection.notes.joinToString("; "),
                backend = ExecutionBackend.ACCESSIBILITY,
                durationMs = System.currentTimeMillis() - start,
            ),
        )
        return inspection
    }

    private fun runT03(inspection: ChatGPTInspection?): DiagnosticTestResult {
        if (inspection == null || !inspection.isChatGPTForeground) {
            return putResult(DiagnosticTestResult(DiagnosticTestId.T03, DiagnosticStatus.BLOCKED, "ChatGPT not in foreground / no tree"))
        }
        val msg = inspection.lastAssistantMessage
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T03,
                status = if (msg != null) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = if (msg != null) "Extracted assistant text (${msg.text.length} chars, conf=${"%.2f".format(msg.confidence)})"
                else "No assistant response text detected on screen",
                details = msg?.text?.take(200) ?: inspection.notes.joinToString("; "),
            ),
        )
    }

    private fun runT04(inspection: ChatGPTInspection?): DiagnosticTestResult {
        if (inspection == null || !inspection.isChatGPTForeground) {
            return putResult(DiagnosticTestResult(DiagnosticTestId.T04, DiagnosticStatus.BLOCKED, "ChatGPT not in foreground / no tree"))
        }
        val hasUser = inspection.lastUserMessage != null
        val hasAssistant = inspection.lastAssistantMessage != null
        val ok = hasUser && hasAssistant
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T04,
                status = if (ok) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = "User=${hasUser} Assistant=${hasAssistant} (total candidates=${inspection.messages.size})",
                details = buildString {
                    inspection.lastUserMessage?.let { append("User(${it.reason}): ${it.text.take(80)}\n") }
                    inspection.lastAssistantMessage?.let { append("Assistant(${it.reason}): ${it.text.take(80)}") }
                }.trim(),
            ),
        )
    }

    private fun runT05(inspection: ChatGPTInspection?): DiagnosticTestResult {
        if (inspection == null || !inspection.isChatGPTForeground) {
            return putResult(DiagnosticTestResult(DiagnosticTestId.T05, DiagnosticStatus.BLOCKED, "ChatGPT not in foreground / no tree"))
        }
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T05,
                status = DiagnosticStatus.PASS,
                summary = "Streaming=${inspection.isStreamingLikely} (StopBtn=${inspection.stopButton != null}, events=${ChatGPTResponseObserver.eventsSeen})",
                details = "Live streaming-to-completed transition is verified during T10/T11.",
            ),
        )
    }

    private fun runT06(inspection: ChatGPTInspection?): DiagnosticTestResult {
        val sample = """{"protocol":"LUIMAS_V1","task_id":"diag_001","action":"open_app","parameters":{"package":"com.android.settings"}}"""
        val selfCheck = CommandParser.parseSingle(sample) is CommandParseResult.Success
        val liveText = inspection?.lastAssistantMessage?.text.orEmpty()
        val liveParse = if (liveText.isNotEmpty()) CommandParser.parseFirst(liveText) else null
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T06,
                status = if (selfCheck) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = when (liveParse) {
                    is CommandParseResult.Success -> "Parser OK + live command parsed (${liveParse.command.action})"
                    is CommandParseResult.Rejected -> "Parser OK + live candidate rejected (${liveParse.errorCode})"
                    else -> "Parser self-check=${if (selfCheck) "OK" else "FAIL"}; no live LUIMAS_V1 block on screen"
                },
                details = if (liveParse is CommandParseResult.Rejected) liveParse.reason else "",
            ),
        )
    }

    private fun runT07(inspection: ChatGPTInspection?): DiagnosticTestResult {
        if (inspection == null || !inspection.isChatGPTForeground) {
            return putResult(DiagnosticTestResult(DiagnosticTestId.T07, DiagnosticStatus.BLOCKED, "ChatGPT not in foreground / no tree"))
        }
        val f = inspection.inputField
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T07,
                status = if (f != null) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = if (f != null) "Located composer (${f.className ?: "node"}, id=${f.viewId ?: "none"})"
                else "Composer field not found",
                details = f?.let { "bounds=(${it.bounds.left},${it.bounds.top},${it.bounds.right},${it.bounds.bottom}) hint=${it.hint ?: it.contentDescription ?: "none"}" } ?: "",
            ),
        )
    }

    private suspend fun runT08InsertProbe(autoSubmit: Boolean): DiagnosticTestResult {
        val start = System.currentTimeMillis()
        val probe = "LUIMAS_DIAG_PROBE: Reply ONLY with {\"protocol\":\"LUIMAS_V1\",\"task_id\":\"diag_rt_01\",\"action\":\"noop\",\"parameters\":{\"reason\":\"ok\"}}"
        val outcome = sendMessageToChatGPT(probe, autoSubmit = autoSubmit)
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T08,
                status = if (outcome.ok) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = outcome.message,
                details = "errorCode=${outcome.errorCode ?: "none"}",
                backend = outcome.backend,
                durationMs = System.currentTimeMillis() - start,
            ),
        )
    }

    private suspend fun runT09SendProbe(): DiagnosticTestResult {
        val start = System.currentTimeMillis()
        val inspection = inspectChatGPTScreen()
        if (!inspection.isChatGPTForeground) {
            return putResult(DiagnosticTestResult(DiagnosticTestId.T09, DiagnosticStatus.BLOCKED, "ChatGPT is not in foreground"))
        }
        val sendBtn = inspection.sendButton
            ?: return putResult(
                DiagnosticTestResult(
                    DiagnosticTestId.T09, DiagnosticStatus.FAIL,
                    "Send button not located (type text first or check Voice button separation)",
                    durationMs = System.currentTimeMillis() - start,
                ),
            )
        val clicked = accessibilityExecutor.clickNode(sendBtn)
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T09,
                status = if (clicked.ok) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = if (clicked.ok) "Send button clicked" else clicked.message,
                details = "desc=${sendBtn.contentDescription ?: "none"} id=${sendBtn.viewId ?: "none"}",
                durationMs = System.currentTimeMillis() - start,
            ),
        )
    }

    private suspend fun runT10ObserveResponse(): DiagnosticTestResult {
        val start = System.currentTimeMillis()
        val before = inspectChatGPTScreen()
        if (!before.isChatGPTForeground) {
            return putResult(DiagnosticTestResult(DiagnosticTestId.T10, DiagnosticStatus.BLOCKED, "ChatGPT is not in foreground"))
        }
        val obs = ChatGPTResponseObserver.awaitNextResponse(
            baselineAssistantText = before.lastAssistantMessage?.text,
            inspectNow = { inspectChatGPTScreen() },
            isCancelled = { securityManager.isEmergencyStopped },
            timeoutMs = BridgeConstants.DEFAULT_RESPONSE_TIMEOUT_MS,
        )
        val ok = obs.state == BridgeResponseState.COMPLETED && !obs.assistantText.isNullOrBlank()
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T10,
                status = if (ok) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = "State=${obs.state}, streaming=${obs.streamingDetected}, events=${obs.eventsSeen}",
                details = obs.assistantText?.take(200) ?: obs.reason,
                durationMs = System.currentTimeMillis() - start,
            ),
        )
    }

    private suspend fun runT11RoundTrip(): DiagnosticTestResult {
        val start = System.currentTimeMillis()
        val session = sessionManager.startSession("Diagnostic T11 Round Trip", userAuthorized = true, maxSteps = 2)
        val before = inspectChatGPTScreen()
        val sent = runT08InsertProbe(autoSubmit = true)
        if (sent.status != DiagnosticStatus.PASS) {
            sessionManager.cancelActive("T08/T09 failed")
            return putResult(
                DiagnosticTestResult(
                    DiagnosticTestId.T11, DiagnosticStatus.FAIL,
                    "Round trip failed at insert/send stage: ${sent.summary}",
                    durationMs = System.currentTimeMillis() - start,
                ),
            )
        }
        putResult(DiagnosticTestResult(DiagnosticTestId.T09, DiagnosticStatus.PASS, "Send activated during T11"))
        val obs = ChatGPTResponseObserver.awaitNextResponse(
            baselineAssistantText = before.lastAssistantMessage?.text,
            inspectNow = { inspectChatGPTScreen() },
            isCancelled = { securityManager.isEmergencyStopped || !session.isActive },
            timeoutMs = BridgeConstants.DEFAULT_RESPONSE_TIMEOUT_MS,
        )
        val parsed = obs.assistantText?.let { CommandParser.parseFirst(it) }
        val ok = obs.state == BridgeResponseState.COMPLETED && parsed is CommandParseResult.Success
        sessionManager.completeActive()
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T11,
                status = if (ok) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = if (ok) "Bidirectional round trip PASS (parsed ${(parsed as CommandParseResult.Success).command.action})"
                else "Round trip incomplete: state=${obs.state}, parsed=${parsed?.javaClass?.simpleName ?: "none"}",
                details = obs.assistantText?.take(200) ?: obs.reason,
                durationMs = System.currentTimeMillis() - start,
            ),
        )
    }

    private fun runT12(inspection: ChatGPTInspection?): DiagnosticTestResult {
        if (inspection == null || !inspection.isChatGPTForeground) {
            return putResult(DiagnosticTestResult(DiagnosticTestId.T12, DiagnosticStatus.BLOCKED, "ChatGPT not in foreground / no tree"))
        }
        val voiceMode = inspection.isVoiceModeLikely
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T12,
                status = DiagnosticStatus.PASS,
                summary = if (voiceMode) "Voice Mode active — text composer absent (direct text injection unavailable)"
                else "Text mode active (Voice cues: ${inspection.voiceModeIndicators.ifEmpty { listOf("none") }.joinToString()})",
                details = "Voice Mode is audio-first and does not expose structured text tokens via public Accessibility APIs.",
            ),
        )
    }

    private fun putResult(result: DiagnosticTestResult): DiagnosticTestResult {
        _results.value = _results.value.toMutableMap().apply { put(result.id, result) }
        BridgeEventLog.record(
            level = if (result.status == DiagnosticStatus.FAIL) "WARN" else "INFO",
            tag = "Diagnostic",
            message = "${result.id.code} ${result.status}: ${result.summary}",
            testId = result.id.code,
            backend = result.backend,
        )
        return result
    }
}
