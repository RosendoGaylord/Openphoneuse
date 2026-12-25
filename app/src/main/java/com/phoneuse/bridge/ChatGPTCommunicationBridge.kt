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
 * Implements:
 * - T01–T12 diagnostic suite with honest PASS / FAIL / BLOCKED / NOT_TESTED statuses.
 * - Independent stage statuses for Insertion, Insertion Verification, Sending,
 *   Response Extraction, and JSON Parsing.
 * - Manual-send diagnostic mode (and observe-only mode) to test response extraction independently.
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
    private val prefs: BridgePrefs? = null,
) {
    private val runCounter = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    var activeTestRunId: String? = null
        private set

    private val _results = MutableStateFlow<Map<DiagnosticTestId, DiagnosticTestResult>>(
        DiagnosticTestId.entries.associateWith {
            DiagnosticTestResult(it, DiagnosticStatus.NOT_TESTED, "Not run yet")
        },
    )
    val diagnosticResults: StateFlow<Map<DiagnosticTestId, DiagnosticTestResult>> = _results.asStateFlow()

    private val _stages = MutableStateFlow<Map<RoundTripStage, StageReport>>(
        RoundTripStage.entries.associateWith {
            StageReport(it, StageStatus.PENDING, "Not run")
        },
    )
    val stageReports: StateFlow<Map<RoundTripStage, StageReport>> = _stages.asStateFlow()

    fun resetStages() {
        _stages.value = RoundTripStage.entries.associateWith {
            StageReport(it, StageStatus.PENDING, "Pending")
        }
    }

    private fun updateStage(
        stage: RoundTripStage,
        status: StageStatus,
        summary: String,
        details: String = "",
        durationMs: Long = 0L,
    ): StageReport {
        val report = StageReport(stage, status, summary, details, durationMs)
        _stages.value = _stages.value.toMutableMap().apply { put(stage, report) }
        BridgeEventLog.record(
            level = if (status == StageStatus.FAIL) "WARN" else "INFO",
            tag = "Stage",
            message = "${stage.label} -> $status: $summary" + if (details.isNotBlank()) " ($details)" else "",
        )
        return report
    }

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

    /** Opens the official ChatGPT app via standard launcher intent and waits for foreground. */
    suspend fun openChatGPT(): BridgeActionOutcome {
        if (accessibilityExecutor.isAvailable()) {
            val res = accessibilityExecutor.openApp(BridgeConstants.CHATGPT_PACKAGE)
            return res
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
        val state = accessibilityExecutor.readFreshSnapshot()
        return ChatGPTNodeInspector.inspect(state?.snapshot)
    }

    /**
     * Captures live Accessibility + optional Shizuku UIAutomator diagnostic dump of `com.openai.chatgpt`
     * without typing or modifying anything. Useful when ChatGPT UI semantics change across releases.
     */
    suspend fun captureChatGPTLiveComparison(launchIfNeeded: Boolean = false): String {
        if (launchIfNeeded) {
            ensureChatGPTForeground(launchIfNeeded = true, timeoutMs = 5_000L)
            accessibilityExecutor.awaitChatGPTComposer(timeoutMs = 3_000L)
        }
        val a11yDump = accessibilityExecutor.captureLiveChatGPTNodeReport()
        val shizukuNote = if (shizukuExecutor.isAvailable()) {
            val (xml, src) = shizukuExecutor.dumpUiXml()
            if (xml != null) {
                val editableMatches = Regex("""<node[^>]*?(?:EditText|password="false"[^>]*focusable="true")[^>]*>""").findAll(xml)
                    .map { it.value.take(180) }
                    .take(8)
                    .toList()
                val totalNodes = Regex("""<node\s""").findAll(xml).count()
                "Shizuku UIAutomator (src=$src, nodes=$totalNodes, editables=${editableMatches.size}):\n" +
                    editableMatches.joinToString("\n") { "  $it" }
            } else {
                "Shizuku UIAutomator dump unavailable: $src"
            }
        } else {
            "Shizuku not active/authorized (optional comparison skipped)"
        }
        val full = "$a11yDump\n$shizukuNote"
        BridgeEventLog.info("LiveTreeDump", full)
        return full
    }

    /**
     * Brings ChatGPT to foreground, opening the optional dedicated Luimas conversation URL if
     * configured in [BridgePrefs], otherwise reusing the existing conversation.
     */
    suspend fun ensureDedicatedOrExistingChatGPT(timeoutMs: Long = 5_000L): ForegroundWindowReport {
        val dedicated = prefs?.dedicatedConversationId.orEmpty()
        if (dedicated.isNotBlank()) {
            val opened = openConversationDeepLink(dedicated)
            if (opened) {
                return accessibilityExecutor.awaitForegroundPackage(BridgeConstants.CHATGPT_PACKAGE, timeoutMs)
            }
        }
        return ensureChatGPTForeground(launchIfNeeded = true, timeoutMs = timeoutMs)
    }

    /** Returns Luimas to the foreground after orchestrated diagnostic tests complete. */
    fun returnToLuimas(): Boolean = try {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        context.startActivity(intent)
        true
    } catch (_: Throwable) {
        false
    }

    /** Ensures ChatGPT is in the foreground (launching if requested) using bounded event-driven waiting. */
    private suspend fun ensureChatGPTForeground(launchIfNeeded: Boolean, timeoutMs: Long = 5_000L): ForegroundWindowReport {
        val current = accessibilityExecutor.inspectForegroundWindow()
        if (current.packageName == BridgeConstants.CHATGPT_PACKAGE) return current
        if (!launchIfNeeded) return current
        val dedicated = prefs?.dedicatedConversationId.orEmpty()
        if (dedicated.isNotBlank() && openConversationDeepLink(dedicated)) {
            return accessibilityExecutor.awaitForegroundPackage(BridgeConstants.CHATGPT_PACKAGE, timeoutMs)
        }
        val launched = openChatGPT()
        if (!launched.ok) return current.copy(detail = "${current.detail}; launch failed: ${launched.message}")
        return accessibilityExecutor.awaitForegroundPackage(BridgeConstants.CHATGPT_PACKAGE, timeoutMs)
    }

    /**
     * Inserts [message] using the existing verified `AndroidTextEntry` path (preserved unchanged),
     * then re-verifies with a fresh node snapshot if `AndroidTextEntry` returned false due to
     * Compose re-layout / stale node / bounds change. Never blindly re-types!
     */
    suspend fun insertAndVerifyMessage(
        message: String,
        launchIfNeeded: Boolean = true,
    ): Triple<BridgeActionOutcome, TextVerificationResult, ChatGPTInspection?> {
        if (securityManager.isEmergencyStopped) {
            val denied = BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "Emergency stop active", "EMERGENCY_STOPPED")
            updateStage(RoundTripStage.INSERTION, StageStatus.BLOCKED, denied.message)
            updateStage(RoundTripStage.INSERTION_VERIFICATION, StageStatus.SKIPPED, "Emergency stop active")
            return Triple(denied, TextVerificationResult(TextVerificationStatus.WRONG_FOREGROUND, false, detail = denied.message), null)
        }
        if (!accessibilityExecutor.isAvailable()) {
            val off = BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "Accessibility Service not enabled", "ACCESSIBILITY_OFF")
            updateStage(RoundTripStage.INSERTION, StageStatus.BLOCKED, off.message)
            updateStage(RoundTripStage.INSERTION_VERIFICATION, StageStatus.SKIPPED, "Accessibility Service off")
            return Triple(off, TextVerificationResult(TextVerificationStatus.STALE_OR_MISSING_TREE, false, detail = off.message), null)
        }

        val fg = ensureChatGPTForeground(launchIfNeeded = launchIfNeeded, timeoutMs = 5_000L)
        if (fg.packageName != BridgeConstants.CHATGPT_PACKAGE) {
            val label = formatForegroundLabel(fg)
            val err = BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "ChatGPT not in foreground ($label)", "NOT_FOREGROUND")
            updateStage(RoundTripStage.INSERTION, StageStatus.BLOCKED, err.message, fg.detail)
            updateStage(RoundTripStage.INSERTION_VERIFICATION, StageStatus.SKIPPED, "ChatGPT not foreground")
            return Triple(err, TextVerificationResult(TextVerificationStatus.WRONG_FOREGROUND, false, detail = fg.detail), null)
        }

        // Wait (event-driven, bounded) for ChatGPT's Compose composer to mount after foreground transition.
        updateStage(RoundTripStage.INSERTION, StageStatus.RUNNING, "Waiting for ChatGPT composer node")
        val inspection = accessibilityExecutor.awaitChatGPTComposer(timeoutMs = 4_500L)
        if (inspection.isVoiceModeLikely) {
            val err = BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "ChatGPT is in Voice Mode (no text composer)", "VOICE_MODE_ACTIVE")
            updateStage(RoundTripStage.INSERTION, StageStatus.BLOCKED, err.message)
            updateStage(RoundTripStage.INSERTION_VERIFICATION, StageStatus.SKIPPED, "Voice Mode active")
            return Triple(err, TextVerificationResult(TextVerificationStatus.FIELD_NOT_FOUND, false, detail = err.message), inspection)
        }

        val field = inspection.inputField
        val insertOutcome = if (field != null) {
            // Stage 1: Insertion via existing preserved AndroidTextEntry path.
            updateStage(RoundTripStage.INSERTION, StageStatus.RUNNING, "Inserting ${message.length} chars via AndroidTextEntry (${inspection.inputFieldReason})")
            accessibilityExecutor.setTextOnNode(field, message)
        } else {
            // Fallback: check direct rootInActiveWindow.findFocus(FOCUS_INPUT) before giving up.
            val directAttempt = accessibilityExecutor.setTextOnDirectFocusedChatGPTNode(message)
            if (directAttempt.errorCode == "FIELD_NOT_FOUND") {
                val diagDump = captureChatGPTLiveComparison(launchIfNeeded = false)
                val err = BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "ChatGPT input field not found", "COMPOSER_NOT_FOUND")
                updateStage(
                    RoundTripStage.INSERTION,
                    StageStatus.FAIL,
                    err.message,
                    (inspection.notes + "see LiveTreeDump in logs").joinToString("; "),
                )
                updateStage(RoundTripStage.INSERTION_VERIFICATION, StageStatus.SKIPPED, "No composer node (insertion not attempted)")
                return Triple(
                    err,
                    TextVerificationResult(
                        TextVerificationStatus.FIELD_NOT_FOUND,
                        false,
                        detail = "${inspection.notes.joinToString("; ")} | ${diagDump.take(400)}",
                    ),
                    inspection,
                )
            }
            directAttempt
        }

        val insertionStageOk = insertOutcome.ok || insertOutcome.errorCode == "SET_TEXT_UNVERIFIED"
        updateStage(
            RoundTripStage.INSERTION,
            if (insertionStageOk) StageStatus.PASS else StageStatus.FAIL,
            if (insertOutcome.ok) "Inserted ${message.length} chars" else "Insertion dispatched (AndroidTextEntry returned false; checking fresh node)",
            "errorCode=${insertOutcome.errorCode ?: "none"} ${inspection.inputFieldReason}".trim(),
            insertOutcome.durationMs,
        )

        // Stage 2: Fresh-node verification (never relies on stale node reference!).
        updateStage(RoundTripStage.INSERTION_VERIFICATION, StageStatus.RUNNING, "Reacquiring fresh ChatGPT composer node")
        var verification = if (insertOutcome.ok) {
            val quickCheck = accessibilityExecutor.verifyTextInFreshComposer(message, timeoutMs = 1_500L)
            if (quickCheck.verified) quickCheck else quickCheck.copy(
                detail = "AndroidTextEntry verified; fresh check=${quickCheck.status} (${quickCheck.detail})",
            )
        } else {
            accessibilityExecutor.verifyTextInFreshComposer(message, timeoutMs = 2_400L)
        }
        var recoveryMethod = if (insertOutcome.ok) "primary_android_text_entry" else "primary_fresh_verify"
        var recoveryAttempts = 0

        // Stage 2b: Bounded composer insertion recovery ONLY for recoverable empty/partial/mismatch/missing-field states.
        // Never retry if the message was already sent, foreground left ChatGPT, or Voice Mode is active.
        val recoverableStatuses = setOf(
            TextVerificationStatus.EMPTY_FIELD,
            TextVerificationStatus.PARTIAL_MATCH,
            TextVerificationStatus.MISMATCH,
            TextVerificationStatus.FIELD_NOT_FOUND,
        )
        while (!verification.verified && verification.status in recoverableStatuses && recoveryAttempts < 2 && !securityManager.isEmergencyStopped) {
            val checkSnap = inspectChatGPTScreen()
            if (!checkSnap.isChatGPTForeground || checkSnap.isVoiceModeLikely) break
            if (ChatGPTNodeInspector.isProbeVisibleInChat(checkSnap, message)) {
                BridgeEventLog.warn("BridgeRecovery", "Aborting composer retry: prompt already appears in chat history (duplicate prevented)")
                break
            }
            recoveryAttempts++
            val recoveryOutcome = if (recoveryAttempts == 1) {
                recoveryMethod = "recovery_focus_set_text"
                BridgeEventLog.info("BridgeRecovery", "Composer ${verification.status} (obs=${verification.observedLength}/${message.length}); retry #$recoveryAttempts via fresh focus + ACTION_SET_TEXT")
                accessibilityExecutor.performFocusAndSetTextOnChatGPT(message)
            } else {
                // Only use guarded clipboard paste for non-sensitive prompts.
                if (securityManager.looksLikeSensitiveSecret(message)) {
                    BridgeEventLog.warn("BridgeRecovery", "Skipping clipboard paste recovery: prompt contains sensitive data")
                    break
                }
                recoveryMethod = "recovery_guarded_paste"
                BridgeEventLog.info("BridgeRecovery", "Composer ${verification.status} (obs=${verification.observedLength}/${message.length}); retry #$recoveryAttempts via guarded clipboard paste")
                accessibilityExecutor.pasteTextOnChatGPTComposer(context, message)
            }
            if (!recoveryOutcome.ok) {
                BridgeEventLog.warn("BridgeRecovery", "Recovery #$recoveryAttempts dispatch failed: ${recoveryOutcome.errorCode ?: recoveryOutcome.message}")
            }
            verification = accessibilityExecutor.verifyTextInFreshComposer(message, timeoutMs = 2_400L)
        }

        updateStage(
            RoundTripStage.INSERTION_VERIFICATION,
            if (verification.verified) StageStatus.PASS else StageStatus.FAIL,
            "${verification.status.name} (len=${verification.observedLength}/${verification.expectedLength}, tries=${verification.attempts}, rec=$recoveryAttempts:$recoveryMethod)",
            verification.detail,
            verification.elapsedMs,
        )

        val finalOutcome = if (verification.verified) {
            BridgeActionOutcome(
                ok = true,
                backend = ExecutionBackend.ACCESSIBILITY,
                message = when {
                    recoveryAttempts > 0 -> "Inserted and verified via $recoveryMethod (recovery #$recoveryAttempts, ${verification.status.name})"
                    insertOutcome.ok -> "Inserted and verified (${verification.status.name})"
                    else -> "Inserted and verified via fresh node (${verification.status.name}) after stale AndroidTextEntry check"
                },
                durationMs = insertOutcome.durationMs + verification.elapsedMs,
                data = mapOf("recovery_attempts" to recoveryAttempts.toString(), "recovery_method" to recoveryMethod),
            )
        } else {
            BridgeActionOutcome(
                ok = false,
                backend = ExecutionBackend.ACCESSIBILITY,
                message = "Insertion verification failed: ${verification.status.name} (observed=${verification.observedLength}/${verification.expectedLength}, recoveryAttempts=$recoveryAttempts)",
                errorCode = "VERIFY_${verification.status.name}",
                durationMs = insertOutcome.durationMs + verification.elapsedMs,
                data = mapOf("recovery_attempts" to recoveryAttempts.toString(), "recovery_method" to recoveryMethod),
            )
        }

        return Triple(finalOutcome, verification, inspectChatGPTScreen())
    }

    suspend fun sendMessageToChatGPT(message: String, autoSubmit: Boolean = false): BridgeActionOutcome {
        val (insertRes, verification, _) = insertAndVerifyMessage(message, launchIfNeeded = true)
        if (!verification.verified && !insertRes.ok) return insertRes
        if (!autoSubmit) {
            return insertRes.copy(message = "${insertRes.message} (awaiting manual Send)")
        }

        val sendOutcome = activateSendAndVerify(message, allowCoordFallback = true)
        return sendOutcome
    }

    private suspend fun activateSendAndVerify(probeText: String, allowCoordFallback: Boolean): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        updateStage(RoundTripStage.SENDING, StageStatus.RUNNING, "Locating Send button in fresh tree")
        val fg = accessibilityExecutor.inspectForegroundWindow()
        if (fg.packageName != BridgeConstants.CHATGPT_PACKAGE) {
            val msg = "ChatGPT not in foreground (${formatForegroundLabel(fg)})"
            updateStage(RoundTripStage.SENDING, StageStatus.BLOCKED, msg, fg.detail)
            return BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, msg, "NOT_FOREGROUND")
        }

        // Wait briefly for Send button to appear/enable after text insertion.
        var sendBtn = inspectChatGPTScreen().sendButton
        var sendReason = inspectChatGPTScreen().sendButtonReason
        if (sendBtn == null) {
            val waitStart = System.currentTimeMillis()
            ChatGPTResponseObserver.beginSession()
            try {
                while (sendBtn == null && System.currentTimeMillis() - waitStart < 1_800L) {
                    ChatGPTResponseObserver.awaitEventOrTimeout(280L)
                    val fresh = inspectChatGPTScreen()
                    sendBtn = fresh.sendButton
                    sendReason = fresh.sendButtonReason
                }
            } finally {
                ChatGPTResponseObserver.endSession()
            }
        }

        val target = sendBtn ?: run {
            val msg = "Send button not located (composer non-empty check + explicit labels failed)"
            updateStage(RoundTripStage.SENDING, StageStatus.FAIL, msg, durationMs = System.currentTimeMillis() - start)
            return BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, msg, "SEND_BUTTON_NOT_FOUND")
        }

        val clicked = accessibilityExecutor.clickSendWithFallback(target, allowCoordFallback = allowCoordFallback)
        if (!clicked.ok) {
            updateStage(RoundTripStage.SENDING, StageStatus.FAIL, "Send click failed: ${clicked.message}", sendReason, System.currentTimeMillis() - start)
            return clicked
        }

        // Explicitly verify the message was actually sent before proceeding!
        var sentCheck = accessibilityExecutor.waitForMessageSent(
            probeText = probeText,
            timeoutMs = 5_500L,
            isCancelled = { securityManager.isEmergencyStopped },
        )
        if (!sentCheck.verified) {
            val recheck = inspectChatGPTScreen()
            if (ChatGPTNodeInspector.isProbeVisibleInChat(recheck, probeText) || recheck.isStreamingLikely) {
                sentCheck = sentCheck.copy(
                    verified = true,
                    probeVisibleInChat = true,
                    streamingStarted = recheck.isStreamingLikely,
                    detail = "Send confirmed on post-check (prompt visible in chat or streaming active; duplicate prevented)",
                )
            }
        }
        updateStage(
            RoundTripStage.SENDING,
            if (sentCheck.verified) StageStatus.PASS else StageStatus.FAIL,
            if (sentCheck.verified) sentCheck.detail else "Send clicked, but delivery not verified",
            "$sendReason | cleared=${sentCheck.composerCleared} inChat=${sentCheck.probeVisibleInChat} streaming=${sentCheck.streamingStarted}",
            System.currentTimeMillis() - start,
        )
        return if (sentCheck.verified) {
            BridgeActionOutcome(true, ExecutionBackend.ACCESSIBILITY, sentCheck.detail, durationMs = System.currentTimeMillis() - start)
        } else {
            BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, sentCheck.detail, "SEND_NOT_VERIFIED", System.currentTimeMillis() - start)
        }
    }

    private fun extractAndParseResponse(obs: StreamObservation): Pair<CommandParseResult, String?> {
        val candidates = buildList {
            obs.assistantText?.let { if (!ChatGPTNodeInspector.isDiagProbeText(it)) add(it) }
            for (p in obs.candidatePayloads) {
                if (!ChatGPTNodeInspector.isDiagProbeText(p) && p !in this) add(p)
            }
        }
        var lastRejected: CommandParseResult.Rejected? = null
        for (c in candidates) {
            when (val res = CommandParser.parseFirst(c)) {
                is CommandParseResult.Success -> return res to c
                is CommandParseResult.Rejected -> lastRejected = res
                is CommandParseResult.NotFound -> Unit
            }
        }
        return (lastRejected ?: CommandParseResult.NotFound("No valid LUIMAS_V1 JSON found in ${candidates.size} assistant payload(s)")) to candidates.firstOrNull()
    }

    /** Starts a fresh test run ID and clears previous results for the requested tests so stale results are never mistaken for current ones. */
    private fun beginTestRun(prefix: String, idsToReset: Collection<DiagnosticTestId>): String {
        val runId = "${prefix}_${runCounter.incrementAndGet()}_${System.currentTimeMillis() % 100_000}"
        activeTestRunId = runId
        _results.value = _results.value.toMutableMap().apply {
            for (id in idsToReset) {
                put(id, DiagnosticTestResult(id, DiagnosticStatus.NOT_TESTED, "Pending ($runId)", testRunId = runId))
            }
        }
        return runId
    }

    /**
     * Proper orchestrated diagnostic flow for T01–T07 and T12:
     * 1. Generates unique `testRunId` and clears stale results.
     * 2. Launches ChatGPT (or dedicated conversation if configured).
     * 3. Waits for confirmed foreground activity & composer mount.
     * 4. Obtains one fresh accessibility snapshot (`MAX_NODES = 3000`).
     * 5. Executes T01–T07 and T12 against that live ChatGPT screen.
     * 6. Returns to Luimas when complete.
     */
    suspend fun runOrchestratedDiagnostics(returnWhenDone: Boolean = true): String {
        val targets = listOf(
            DiagnosticTestId.T01, DiagnosticTestId.T02, DiagnosticTestId.T03, DiagnosticTestId.T04,
            DiagnosticTestId.T05, DiagnosticTestId.T06, DiagnosticTestId.T07, DiagnosticTestId.T12,
        )
        val runId = beginTestRun("orch", targets)
        BridgeEventLog.info("BridgeDiagnostics", "Starting orchestrated diagnostics ($runId)")
        try {
            val fg = ensureDedicatedOrExistingChatGPT(timeoutMs = 6_000L)
            if (fg.packageName == BridgeConstants.CHATGPT_PACKAGE) {
                accessibilityExecutor.awaitChatGPTComposer(timeoutMs = 4_500L)
            }
            runT01()
            val inspection = runT02()
            runT03(inspection)
            runT04(inspection)
            runT05(inspection)
            runT06(inspection)
            runT07(inspection)
            runT12(inspection)
            return runId
        } finally {
            if (returnWhenDone) {
                delay(250L)
                returnToLuimas()
            }
        }
    }

    /** Runs safe non-destructive read-only diagnostics on whichever screen is currently visible (T01–T07, T12). */
    suspend fun runReadOnlyDiagnostics() {
        val targets = listOf(
            DiagnosticTestId.T01, DiagnosticTestId.T02, DiagnosticTestId.T03, DiagnosticTestId.T04,
            DiagnosticTestId.T05, DiagnosticTestId.T06, DiagnosticTestId.T07, DiagnosticTestId.T12,
        )
        val runId = beginTestRun("ro", targets)
        val pkgInfo = queryChatGPTPackage()
        BridgeEventLog.info(
            "BridgeDiagnostics",
            "Starting read-only diagnostics ($runId, chatgptInstalled=${pkgInfo.installed}, v=${pkgInfo.versionName ?: "?"})",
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

    /**
     * Manual-send diagnostic mode (Requirement 12):
     * 1. Opens ChatGPT and inserts `LUIMAS_DIAG_PROBE` (records Insertion + Insertion Verification).
     * 2. Does NOT click Send — keeps ChatGPT in foreground for the user to tap Send manually.
     * 3. Detects manual Send (`SENDING`), waits for assistant response (`RESPONSE_EXTRACTION`),
     *    and strictly validates returned `LUIMAS_V1` JSON (`JSON_PARSING`).
     */
    suspend fun runManualSendDiagnostic(): DiagnosticTestResult {
        val start = System.currentTimeMillis()
        resetStages()
        val session = sessionManager.startSession("Manual-Send Diagnostic", userAuthorized = true, maxSteps = 2)
        val baseline = inspectChatGPTScreen().lastAssistantMessage?.text
        val (insertRes, verifyRes, _) = insertAndVerifyMessage(BridgeConstants.DIAG_PROBE_MESSAGE, launchIfNeeded = true)

        putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T08,
                status = if (verifyRes.verified) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = insertRes.message,
                details = verifyRes.detail,
                durationMs = verifyRes.elapsedMs,
            ),
        )
        if (!verifyRes.verified) {
            val failedAtInsert = insertRes.errorCode == "COMPOSER_NOT_FOUND" ||
                insertRes.errorCode == "NOT_FOREGROUND" ||
                insertRes.errorCode == "VOICE_MODE_ACTIVE" ||
                insertRes.errorCode == "ACCESSIBILITY_OFF" ||
                insertRes.errorCode == "EMERGENCY_STOPPED"
            val stageLabel = if (failedAtInsert) "insertion" else "insertion verify"
            sessionManager.cancelActive("Manual-send aborted: $stageLabel failed")
            return putResult(
                DiagnosticTestResult(
                    DiagnosticTestId.T11, DiagnosticStatus.FAIL,
                    "Manual-send stopped at $stageLabel: ${if (failedAtInsert) insertRes.errorCode else verifyRes.status.name}",
                    verifyRes.detail,
                    durationMs = System.currentTimeMillis() - start,
                ),
            )
        }

        // Wait for user to press Send manually while keeping ChatGPT in foreground.
        updateStage(RoundTripStage.SENDING, StageStatus.RUNNING, "Waiting for manual Send tap in ChatGPT (90s)")
        val sentCheck = accessibilityExecutor.waitForMessageSent(
            probeText = BridgeConstants.DIAG_PROBE_MESSAGE,
            timeoutMs = BridgeConstants.DEFAULT_MANUAL_SEND_TIMEOUT_MS,
            isCancelled = { securityManager.isEmergencyStopped || !session.isActive },
        )
        if (!sentCheck.verified) {
            updateStage(RoundTripStage.SENDING, StageStatus.FAIL, sentCheck.detail, durationMs = sentCheck.elapsedMs)
            sessionManager.cancelActive("Manual send timed out")
            return putResult(
                DiagnosticTestResult(
                    DiagnosticTestId.T11, DiagnosticStatus.FAIL,
                    "Manual Send not detected within timeout",
                    sentCheck.detail,
                    durationMs = System.currentTimeMillis() - start,
                ),
            )
        }
        updateStage(RoundTripStage.SENDING, StageStatus.PASS, "Manual send detected: ${sentCheck.detail}", durationMs = sentCheck.elapsedMs)
        putResult(DiagnosticTestResult(DiagnosticTestId.T09, DiagnosticStatus.PASS, "Manual send verified", sentCheck.detail))

        val result = observeExtractAndParse(baseline, session, start, modeLabel = "Manual-send")
        sessionManager.completeActive()
        return result
    }

    /**
     * Observe-only response diagnostic: for when the user has already opened ChatGPT and
     * sent the probe manually. Keeps ChatGPT in foreground and runs Extraction + JSON Parsing.
     */
    suspend fun observeOnlyManualResponse(): DiagnosticTestResult {
        val start = System.currentTimeMillis()
        resetStages()
        updateStage(RoundTripStage.INSERTION, StageStatus.SKIPPED, "Observe-only mode (user sent manually)")
        updateStage(RoundTripStage.INSERTION_VERIFICATION, StageStatus.SKIPPED, "Observe-only mode")
        updateStage(RoundTripStage.SENDING, StageStatus.SKIPPED, "Observe-only mode")
        val session = sessionManager.startSession("Observe-Only Response Diagnostic", userAuthorized = true, maxSteps = 1)
        val fg = ensureChatGPTForeground(launchIfNeeded = true, timeoutMs = 5_000L)
        if (fg.packageName != BridgeConstants.CHATGPT_PACKAGE) {
            sessionManager.cancelActive("ChatGPT not foreground")
            val msg = "ChatGPT not in foreground (${formatForegroundLabel(fg)})"
            updateStage(RoundTripStage.RESPONSE_EXTRACTION, StageStatus.BLOCKED, msg, fg.detail)
            return putResult(DiagnosticTestResult(DiagnosticTestId.T10, DiagnosticStatus.BLOCKED, msg, fg.detail))
        }
        val result = observeExtractAndParse(baselineAssistantText = null, session = session, startMs = start, modeLabel = "Observe-only")
        sessionManager.completeActive()
        return result
    }

    private suspend fun observeExtractAndParse(
        baselineAssistantText: String?,
        session: TaskSession,
        startMs: Long,
        modeLabel: String,
    ): DiagnosticTestResult {
        val obsStart = System.currentTimeMillis()
        updateStage(RoundTripStage.RESPONSE_EXTRACTION, StageStatus.RUNNING, "Observing ChatGPT for next non-probe assistant reply")
        val obs = ChatGPTResponseObserver.awaitNextResponse(
            baselineAssistantText = baselineAssistantText,
            inspectNow = { inspectChatGPTScreen() },
            isCancelled = { securityManager.isEmergencyStopped || !session.isActive },
            timeoutMs = BridgeConstants.DEFAULT_RESPONSE_TIMEOUT_MS,
        )
        val extractedOk = obs.state == BridgeResponseState.COMPLETED && !obs.assistantText.isNullOrBlank()
        updateStage(
            RoundTripStage.RESPONSE_EXTRACTION,
            if (extractedOk) StageStatus.PASS else StageStatus.FAIL,
            "State=${obs.state}, isStreaming=${obs.isCurrentlyStreaming}, sawStream=${obs.wasStreamingObserved}, events=${obs.eventsSeen}, leftFG=${obs.leftChatGPTForeground}",
            obs.assistantText?.take(220) ?: obs.reason,
            System.currentTimeMillis() - obsStart,
        )
        putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T10,
                status = if (extractedOk) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = "State=${obs.state}, isStreaming=${obs.isCurrentlyStreaming}, sawStream=${obs.wasStreamingObserved}, events=${obs.eventsSeen}",
                details = obs.assistantText?.take(220) ?: obs.reason,
                durationMs = System.currentTimeMillis() - obsStart,
            ),
        )
        if (!extractedOk) {
            updateStage(RoundTripStage.JSON_PARSING, StageStatus.SKIPPED, "No completed assistant reply to parse")
            return putResult(
                DiagnosticTestResult(
                    DiagnosticTestId.T11, DiagnosticStatus.FAIL,
                    "$modeLabel stopped at response extraction: ${obs.reason}",
                    obs.assistantText?.take(200) ?: "",
                    durationMs = System.currentTimeMillis() - startMs,
                ),
            )
        }

        val parseStart = System.currentTimeMillis()
        val (parsed, matchedPayload) = extractAndParseResponse(obs)
        val parseOk = parsed is CommandParseResult.Success
        val parseSummary = when (parsed) {
            is CommandParseResult.Success -> "Valid LUIMAS_V1 JSON (task_id=${parsed.command.taskId}, action=${parsed.command.action})"
            is CommandParseResult.Rejected -> "Rejected (${parsed.errorCode}): ${parsed.reason}"
            is CommandParseResult.NotFound -> parsed.reason
        }
        updateStage(
            RoundTripStage.JSON_PARSING,
            if (parseOk) StageStatus.PASS else StageStatus.FAIL,
            parseSummary,
            matchedPayload?.take(220).orEmpty(),
            System.currentTimeMillis() - parseStart,
        )
        putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T06,
                status = if (parseOk) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = parseSummary,
                details = matchedPayload?.take(220).orEmpty(),
            ),
        )
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T11,
                status = if (parseOk) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = if (parseOk) "$modeLabel round trip PASS ($parseSummary)" else "$modeLabel JSON parse FAIL ($parseSummary)",
                details = matchedPayload?.take(220) ?: obs.reason,
                durationMs = System.currentTimeMillis() - startMs,
            ),
        )
    }

    private fun formatForegroundLabel(fg: ForegroundWindowReport): String = when {
        fg.ownAppInFront -> "Luimas (${fg.packageName ?: "self"}) in foreground — switch to ChatGPT"
        fg.packageName != null -> fg.packageName
        else -> "none (${fg.detail})"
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
        val a11yReport = if (accessibilityExecutor.isAvailable()) accessibilityExecutor.inspectForegroundWindow() else null
        val shizukuFg = if (shizukuExecutor.isAvailable()) shizukuExecutor.foregroundPackage() else null
        val fg = when {
            a11yReport?.packageName == BridgeConstants.CHATGPT_PACKAGE -> a11yReport.packageName
            shizukuFg == BridgeConstants.CHATGPT_PACKAGE -> shizukuFg
            a11yReport?.packageName != null -> a11yReport.packageName
            else -> shizukuFg
        }
        val backend = if (a11yReport?.packageName == fg && fg != null) ExecutionBackend.ACCESSIBILITY else ExecutionBackend.SHIZUKU
        val ok = fg == BridgeConstants.CHATGPT_PACKAGE
        val summary = when {
            ok -> "Detected ${BridgeConstants.CHATGPT_PACKAGE} in foreground (${backend.displayName})"
            a11yReport?.ownAppInFront == true -> "Luimas (${a11yReport.packageName}) is in foreground — switch to ChatGPT first"
            else -> "Observed foreground: ${fg ?: "none"}"
        }
        val details = buildString {
            a11yReport?.let { append("A11y: ${it.detail} | ") }
            append("Shizuku: ${shizukuFg ?: "unavailable"}")
        }
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T01,
                status = if (ok) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = summary,
                details = details,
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
        val fg = accessibilityExecutor.inspectForegroundWindow()
        val state = accessibilityExecutor.readFreshSnapshot()
        val inspection = ChatGPTNodeInspector.inspect(state?.snapshot)
        val ok = state != null && state.nodeCount > 0 && inspection.isChatGPTForeground
        val summary = when {
            ok -> "Retrieved ${inspection.totalNodeCount} nodes (truncated=${state?.truncated})"
            fg.ownAppInFront -> "Luimas is in foreground (own window intentionally skipped; open ChatGPT first)"
            else -> "Tree empty or wrong app (nodes=${inspection.totalNodeCount}, pkg=${fg.packageName ?: "null"})"
        }
        putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T02,
                status = if (ok) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = summary,
                details = (inspection.notes + fg.detail).distinct().joinToString("; "),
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
        val best = ChatGPTNodeInspector.bestAssistantResponseText(inspection)
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T03,
                status = if (best != null) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = if (best != null) "Extracted non-probe assistant text (${best.length} chars)"
                else "No non-probe assistant response text detected on screen",
                details = best?.take(220) ?: inspection.notes.joinToString("; "),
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
                summary = "User=$hasUser Assistant=$hasAssistant (total candidates=${inspection.messages.size})",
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
                details = "Live streaming-to-completed transition is verified during T10/T11/Manual-Send.",
            ),
        )
    }

    private fun runT06(inspection: ChatGPTInspection?): DiagnosticTestResult {
        val sample = """{"protocol":"LUIMAS_V1","task_id":"diag_001","action":"open_app","parameters":{"package":"com.android.settings"}}"""
        val selfCheck = CommandParser.parseSingle(sample) is CommandParseResult.Success
        val payloads = if (inspection != null && inspection.isChatGPTForeground) {
            ChatGPTNodeInspector.extractAssistantPayloads(inspection)
        } else emptyList()
        var liveParse: CommandParseResult? = null
        for (p in payloads) {
            val r = CommandParser.parseFirst(p)
            if (r is CommandParseResult.Success) { liveParse = r; break }
            if (r is CommandParseResult.Rejected) liveParse = r
        }
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T06,
                status = if (selfCheck) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = when (liveParse) {
                    is CommandParseResult.Success -> "Parser OK + live non-probe command parsed (${liveParse.command.action})"
                    is CommandParseResult.Rejected -> "Parser OK + live candidate rejected (${liveParse.errorCode})"
                    else -> "Parser self-check=${if (selfCheck) "OK" else "FAIL"}; no live non-probe LUIMAS_V1 block on screen"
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
                details = f?.let { "bounds=(${it.bounds.left},${it.bounds.top},${it.bounds.right},${it.bounds.bottom}) hint=${it.hint ?: it.contentDescription ?: "none"} textLen=${it.text?.length ?: 0}" } ?: "",
            ),
        )
    }

    private suspend fun runT08InsertProbe(autoSubmit: Boolean): DiagnosticTestResult {
        val start = System.currentTimeMillis()
        resetStages()
        val (insertOutcome, verify, _) = insertAndVerifyMessage(BridgeConstants.DIAG_PROBE_MESSAGE, launchIfNeeded = true)
        if (!verify.verified) {
            return putResult(
                DiagnosticTestResult(
                    id = DiagnosticTestId.T08,
                    status = DiagnosticStatus.FAIL,
                    summary = insertOutcome.message,
                    details = verify.detail,
                    backend = insertOutcome.backend,
                    durationMs = System.currentTimeMillis() - start,
                ),
            )
        }
        if (!autoSubmit) {
            updateStage(RoundTripStage.SENDING, StageStatus.SKIPPED, "T08 is insert-only")
            return putResult(
                DiagnosticTestResult(
                    id = DiagnosticTestId.T08,
                    status = DiagnosticStatus.PASS,
                    summary = insertOutcome.message,
                    details = verify.detail,
                    backend = insertOutcome.backend,
                    durationMs = System.currentTimeMillis() - start,
                ),
            )
        }
        val sent = activateSendAndVerify(BridgeConstants.DIAG_PROBE_MESSAGE, allowCoordFallback = true)
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T08,
                status = DiagnosticStatus.PASS,
                summary = "${insertOutcome.message} | Send=${if (sent.ok) "PASS" else "FAIL"}",
                details = "${verify.detail} | ${sent.message}",
                backend = insertOutcome.backend,
                durationMs = System.currentTimeMillis() - start,
            ),
        )
    }

    private suspend fun runT09SendProbe(): DiagnosticTestResult {
        val start = System.currentTimeMillis()
        val fg = ensureChatGPTForeground(launchIfNeeded = true, timeoutMs = 5_000L)
        if (fg.packageName != BridgeConstants.CHATGPT_PACKAGE) {
            val msg = "ChatGPT not in foreground (${formatForegroundLabel(fg)})"
            updateStage(RoundTripStage.SENDING, StageStatus.BLOCKED, msg, fg.detail)
            return putResult(DiagnosticTestResult(DiagnosticTestId.T09, DiagnosticStatus.BLOCKED, msg, fg.detail))
        }
        val sent = activateSendAndVerify(BridgeConstants.DIAG_PROBE_MESSAGE, allowCoordFallback = true)
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T09,
                status = if (sent.ok) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = sent.message,
                details = "errorCode=${sent.errorCode ?: "none"}",
                durationMs = System.currentTimeMillis() - start,
            ),
        )
    }

    private suspend fun runT10ObserveResponse(): DiagnosticTestResult {
        val start = System.currentTimeMillis()
        val session = sessionManager.startSession("T10 Observe Response", userAuthorized = true, maxSteps = 1)
        val fg = ensureChatGPTForeground(launchIfNeeded = true, timeoutMs = 5_000L)
        if (fg.packageName != BridgeConstants.CHATGPT_PACKAGE) {
            sessionManager.cancelActive("ChatGPT not foreground")
            val msg = "ChatGPT not in foreground (${formatForegroundLabel(fg)})"
            return putResult(DiagnosticTestResult(DiagnosticTestId.T10, DiagnosticStatus.BLOCKED, msg, fg.detail))
        }
        val before = inspectChatGPTScreen()
        val obs = ChatGPTResponseObserver.awaitNextResponse(
            baselineAssistantText = before.lastAssistantMessage?.text,
            inspectNow = { inspectChatGPTScreen() },
            isCancelled = { securityManager.isEmergencyStopped || !session.isActive },
            timeoutMs = BridgeConstants.DEFAULT_RESPONSE_TIMEOUT_MS,
        )
        sessionManager.completeActive()
        val ok = obs.state == BridgeResponseState.COMPLETED && !obs.assistantText.isNullOrBlank()
        return putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T10,
                status = if (ok) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = "State=${obs.state}, isStreaming=${obs.isCurrentlyStreaming}, sawStream=${obs.wasStreamingObserved}, events=${obs.eventsSeen}, leftFG=${obs.leftChatGPTForeground}",
                details = obs.assistantText?.take(220) ?: obs.reason,
                durationMs = System.currentTimeMillis() - start,
            ),
        )
    }

    private suspend fun runT11RoundTrip(): DiagnosticTestResult {
        val start = System.currentTimeMillis()
        resetStages()
        val session = sessionManager.startSession("Diagnostic T11 Round Trip", userAuthorized = true, maxSteps = 2)
        val fg = ensureChatGPTForeground(launchIfNeeded = true, timeoutMs = 5_000L)
        if (fg.packageName != BridgeConstants.CHATGPT_PACKAGE) {
            sessionManager.cancelActive("ChatGPT not foreground")
            return putResult(
                DiagnosticTestResult(
                    DiagnosticTestId.T11, DiagnosticStatus.BLOCKED,
                    "ChatGPT not in foreground (${formatForegroundLabel(fg)})",
                    fg.detail,
                    durationMs = System.currentTimeMillis() - start,
                ),
            )
        }
        val before = inspectChatGPTScreen().lastAssistantMessage?.text
        val (insertRes, verifyRes, _) = insertAndVerifyMessage(BridgeConstants.DIAG_PROBE_MESSAGE, launchIfNeeded = false)
        putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T08,
                status = if (verifyRes.verified) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = insertRes.message,
                details = verifyRes.detail,
                durationMs = verifyRes.elapsedMs,
            ),
        )
        if (!verifyRes.verified) {
            val failedAtInsert = insertRes.errorCode == "COMPOSER_NOT_FOUND" ||
                insertRes.errorCode == "NOT_FOREGROUND" ||
                insertRes.errorCode == "VOICE_MODE_ACTIVE" ||
                insertRes.errorCode == "ACCESSIBILITY_OFF" ||
                insertRes.errorCode == "EMERGENCY_STOPPED"
            val stageLabel = if (failedAtInsert) "insertion" else "insertion verify"
            sessionManager.cancelActive("T08 $stageLabel failed")
            return putResult(
                DiagnosticTestResult(
                    DiagnosticTestId.T11, DiagnosticStatus.FAIL,
                    "Round trip stopped at $stageLabel: ${if (failedAtInsert) insertRes.errorCode else verifyRes.status.name}",
                    verifyRes.detail,
                    durationMs = System.currentTimeMillis() - start,
                ),
            )
        }

        val sent = activateSendAndVerify(BridgeConstants.DIAG_PROBE_MESSAGE, allowCoordFallback = true)
        putResult(
            DiagnosticTestResult(
                id = DiagnosticTestId.T09,
                status = if (sent.ok) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                summary = sent.message,
                details = "errorCode=${sent.errorCode ?: "none"}",
            ),
        )
        if (!sent.ok) {
            sessionManager.cancelActive("T09 send verification failed")
            return putResult(
                DiagnosticTestResult(
                    DiagnosticTestId.T11, DiagnosticStatus.FAIL,
                    "Round trip stopped at send stage: ${sent.message}",
                    durationMs = System.currentTimeMillis() - start,
                ),
            )
        }

        val res = observeExtractAndParse(before, session, start, modeLabel = "T11 Auto")
        sessionManager.completeActive()
        return res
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
        val stamped = if (result.testRunId == null && activeTestRunId != null) {
            result.copy(testRunId = activeTestRunId)
        } else {
            result
        }
        _results.value = _results.value.toMutableMap().apply { put(stamped.id, stamped) }
        val runTag = stamped.testRunId?.let { " [run=$it]" }.orEmpty()
        BridgeEventLog.record(
            level = if (stamped.status == DiagnosticStatus.FAIL) "WARN" else "INFO",
            tag = "Diagnostic",
            message = "${stamped.id.code} ${stamped.status}$runTag: ${stamped.summary}" + if (stamped.details.isNotBlank()) " | ${stamped.details.take(240)}" else "",
            testId = stamped.id.code,
            backend = stamped.backend,
        )
        return stamped
    }
}
