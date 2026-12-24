package com.phoneuse.bridge

import android.content.Context
import com.phoneuse.app.ReadAloud
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

enum class AutonomousLoopState {
    IDLE,
    PLANNING,
    AWAITING_CHATGPT,
    VALIDATING,
    CORRECTING,
    RESTORING_TARGET,
    EXECUTING,
    VERIFYING,
    AWAITING_CONFIRMATION,
    RETURNING_RESULT,
    COMPLETED,
    CANCELLED,
    FAILED,
}

data class LoopCheckpoint(
    val stepIndex: Int,
    val requestId: String,
    val taskId: String,
    val action: String,
    val status: String,
    val verified: Boolean?,
    val summary: String,
    val targetPackage: String? = null,
    val timestampMs: Long = System.currentTimeMillis(),
)

data class PendingConfirmation(
    val category: String,
    val reason: String,
    val command: BridgeCommand,
    val action: BridgeAction,
)

data class AutonomousLoopSnapshot(
    val state: AutonomousLoopState = AutonomousLoopState.IDLE,
    val parentTaskId: String = "",
    val activeRequestId: String = "",
    val stepIndex: Int = 0,
    val maxSteps: Int = 8,
    val userCommand: String = "",
    val lastAction: String = "",
    val lastResult: String = "",
    val lastError: String = "",
    val aiCyclesCompleted: Int = 0,
    val correctionAttempts: Int = 0,
    val activeTargetPackage: String? = null,
    val checkpoints: List<LoopCheckpoint> = emptyList(),
    val pendingConfirmation: PendingConfirmation? = null,
)

/**
 * Stateful Phase 2.1 continuous bidirectional communication loop:
 *
 * User command → deterministic fast-path check OR schema-aware ChatGPT request (unique request_id)
 * → observe correlated non-duplicate LUIMAS_V1 JSON → validate strictly
 * → on recoverable protocol error: send exact error + valid schema (max 2 corrections/step)
 * → security/confirmation gate → restore active target app (never inspect/scroll ChatGPT accidentally)
 * → execute semantically → verify actual state → capture redacted target screen summary
 * → return result to ChatGPT → repeat until task_complete / task_failed / cancel / max steps / loop detection.
 */
class AutonomousBridgeLoop(
    private val context: Context,
    private val bridge: ChatGPTCommunicationBridge,
    private val actionExecutor: BridgeActionExecutor,
    private val prefs: BridgePrefs,
) {
    private val _snapshot = MutableStateFlow(AutonomousLoopSnapshot())
    val snapshot: StateFlow<AutonomousLoopSnapshot> = _snapshot.asStateFlow()

    private val requestCounter = AtomicInteger(0)
    private val processedResponseFingerprints = LinkedHashSet<String>()
    private val sentRequestIds = LinkedHashSet<String>()

    @Volatile
    private var cancelRequested = false

    @Volatile
    private var confirmDeferred: CompletableDeferred<Boolean>? = null

    fun cancel(reason: String = "Cancelled by user") {
        cancelRequested = true
        confirmDeferred?.complete(false)
        confirmDeferred = null
        bridge.sessionManager.cancelActive(reason)
        _snapshot.value = _snapshot.value.copy(
            state = AutonomousLoopState.CANCELLED,
            lastError = reason,
            pendingConfirmation = null,
        )
        BridgeEventLog.warn("AutonomousLoop", "Cancelled: $reason")
    }

    fun answerConfirmation(approved: Boolean) {
        val d = confirmDeferred ?: return
        _snapshot.value = _snapshot.value.copy(pendingConfirmation = null)
        d.complete(approved)
    }

    /**
     * Checks whether a simple user command can execute locally without wasting a ChatGPT round trip.
     */
    fun tryDeterministicCommand(rawCommand: String): Pair<BridgeAction, BridgeCommand>? {
        val low = rawCommand.trim().lowercase(Locale.ROOT)
        val id = nextId("local")
        return when {
            low == "open settings" || low == "open android settings" ->
                BridgeAction.OPEN_APP to BridgeCommand("LUIMAS_V1", id, "open_app", buildJsonObject { put("package", BridgeConstants.SETTINGS_PACKAGE) })
            low == "open calculator" -> {
                val pkg = actionExecutor.findCalculatorPackage() ?: return null
                BridgeAction.OPEN_APP to BridgeCommand("LUIMAS_V1", id, "open_app", buildJsonObject { put("package", pkg) })
            }
            low == "go back" || low == "back" ->
                BridgeAction.GO_BACK to BridgeCommand("LUIMAS_V1", id, "go_back")
            low == "go home" || low == "home" ->
                BridgeAction.GO_HOME to BridgeCommand("LUIMAS_V1", id, "go_home")
            low == "scroll down" ->
                BridgeAction.SCROLL to BridgeCommand("LUIMAS_V1", id, "scroll", buildJsonObject { put("direction", "down") })
            low == "scroll up" ->
                BridgeAction.SCROLL to BridgeCommand("LUIMAS_V1", id, "scroll", buildJsonObject { put("direction", "up") })
            low == "read screen" || low == "read this screen" ->
                BridgeAction.READ_SCREEN to BridgeCommand("LUIMAS_V1", id, "read_screen")
            else -> null
        }
    }

    /**
     * Runs a user goal through deterministic fast-path (when eligible) or continuous multi-cycle
     * ChatGPT ↔ Luimas execution with schema-aware prompts, bounded correction retries, and
     * target-app context restoration across ChatGPT round trips.
     */
    suspend fun runGoal(
        userGoal: String,
        forceChatGPTLoop: Boolean = false,
        maxSteps: Int = prefs.maxAutonomousSteps,
        minCyclesExpected: Int = 1,
        maxCorrectionAttemptsPerStep: Int = DEFAULT_MAX_CORRECTIONS_PER_STEP,
        speakUpdates: Boolean = prefs.speakProgress,
    ): AutonomousLoopSnapshot {
        cancelRequested = false
        processedResponseFingerprints.clear()
        sentRequestIds.clear()

        val parentTaskId = "pt_${UUID.randomUUID().toString().take(8)}"
        val session = bridge.sessionManager.startSession("Autonomous: ${userGoal.take(60)}", userAuthorized = true, maxSteps = maxSteps)
        val checkpoints = ArrayList<LoopCheckpoint>()
        var cycles = 0
        var totalCorrections = 0
        var activeTargetPackage: String? = null
        var lastTargetScreenSummary: String? = null

        _snapshot.value = AutonomousLoopSnapshot(
            state = AutonomousLoopState.PLANNING,
            parentTaskId = parentTaskId,
            maxSteps = maxSteps,
            userCommand = userGoal,
        )

        if (!forceChatGPTLoop) {
            tryDeterministicCommand(userGoal)?.let { (action, cmd) ->
                when (val admission = bridge.sessionManager.admitCommand(cmd)) {
                    is AdmissionResult.Rejected -> {
                        return failLoop(checkpoints, "Deterministic action rejected (${admission.errorCode}): ${admission.reason}")
                    }
                    is AdmissionResult.Accepted -> Unit
                }
                _snapshot.value = _snapshot.value.copy(state = AutonomousLoopState.EXECUTING, lastAction = action.wireName)
                val (res, _) = actionExecutor.execute(cmd, action, session)
                val cp = LoopCheckpoint(1, "local", cmd.taskId, action.wireName, res.status, res.verified, res.result, targetPackage = res.data?.strField("foreground_package"))
                checkpoints.add(cp)
                if (speakUpdates) safeSpeak(res.result)
                bridge.sessionManager.completeActive()
                val done = _snapshot.value.copy(
                    state = if (res.status == BridgeResult.STATUS_SUCCESS) AutonomousLoopState.COMPLETED else AutonomousLoopState.FAILED,
                    stepIndex = 1,
                    lastResult = res.result,
                    lastError = if (res.status == BridgeResult.STATUS_SUCCESS) "" else res.result,
                    activeTargetPackage = cp.targetPackage,
                    checkpoints = checkpoints.toList(),
                )
                _snapshot.value = done
                return done
            }
        }

        if (speakUpdates) safeSpeak("Starting task with ChatGPT.")

        var lastResultJson = ""
        for (step in 1..maxSteps) {
            if (isStopped(session)) return finishCancelled(checkpoints, "Stopped before step $step")

            var correctionAttempt = 0
            var pendingCorrection: PendingCorrection? = null
            var validatedCmd: BridgeCommand? = null
            var validatedAction: BridgeAction? = null
            var stepReqId = ""

            while (validatedCmd == null) {
                if (isStopped(session)) return finishCancelled(checkpoints, "Stopped before step $step request")

                val reqId = nextId("req")
                if (reqId in sentRequestIds) {
                    return failLoop(checkpoints, "Duplicate request_id prevented: $reqId")
                }
                sentRequestIds.add(reqId)
                stepReqId = reqId

                val prompt = when {
                    pendingCorrection != null -> buildCorrectionPrompt(
                        parentTaskId = parentTaskId,
                        reqId = reqId,
                        step = step,
                        correctionAttempt = correctionAttempt,
                        maxCorrections = maxCorrectionAttemptsPerStep,
                        errorCode = pendingCorrection.errorCode,
                        errorReason = pendingCorrection.reason,
                        expectedSchema = pendingCorrection.expectedSchema,
                        executedSummary = summarizeExecutedActions(checkpoints),
                    )
                    step == 1 -> buildInitialPrompt(parentTaskId, reqId, userGoal, maxSteps, minCyclesExpected)
                    else -> buildFollowUpPrompt(
                        parentTaskId = parentTaskId,
                        reqId = reqId,
                        step = step,
                        goal = userGoal,
                        lastResultJson = lastResultJson,
                        activeTargetPackage = activeTargetPackage,
                        targetScreenSummary = lastTargetScreenSummary,
                    )
                }

                _snapshot.value = _snapshot.value.copy(
                    state = if (pendingCorrection != null) AutonomousLoopState.CORRECTING else AutonomousLoopState.AWAITING_CHATGPT,
                    activeRequestId = reqId,
                    stepIndex = step,
                    correctionAttempts = totalCorrections,
                    activeTargetPackage = activeTargetPackage,
                )

                // Ensure ChatGPT is foreground and snapshot baseline BEFORE sending so stale responses are rejected.
                val beforeFg = bridge.ensureDedicatedOrExistingChatGPT()
                if (beforeFg.packageName != BridgeConstants.CHATGPT_PACKAGE) {
                    return failLoop(checkpoints, "ChatGPT could not be brought to foreground (${beforeFg.detail})")
                }
                val baselineAssistant = bridge.inspectChatGPTScreen().lastAssistantMessage?.text

                val sendRes = bridge.sendMessageToChatGPT(prompt, autoSubmit = true)
                if (!sendRes.ok) {
                    return failLoop(checkpoints, "Step $step send failed: ${sendRes.message}")
                }

                val obs = ChatGPTResponseObserver.awaitNextResponse(
                    baselineAssistantText = baselineAssistant,
                    inspectNow = { bridge.inspectChatGPTScreen() },
                    isCancelled = { isStopped(session) },
                    timeoutMs = prefs.responseTimeoutMs,
                    quietWindowMs = prefs.streamQuietMs,
                    ignoredFingerprints = processedResponseFingerprints,
                    expectedUserPromptPrefix = "LUIMAS_REQ $reqId",
                )
                if (obs.state == BridgeResponseState.CANCELLED || isStopped(session)) {
                    return finishCancelled(checkpoints, "Cancelled while awaiting ChatGPT response")
                }
                if (obs.state != BridgeResponseState.COMPLETED || obs.assistantText.isNullOrBlank()) {
                    return failLoop(checkpoints, "Step $step response failed (${obs.state}): ${obs.reason}")
                }
                obs.responseFingerprint?.let { fp ->
                    if (fp in processedResponseFingerprints) {
                        return failLoop(checkpoints, "Rejected duplicate previously processed assistant response")
                    }
                    processedResponseFingerprints.add(fp)
                }
                cycles++

                _snapshot.value = _snapshot.value.copy(state = AutonomousLoopState.VALIDATING, aiCyclesCompleted = cycles)
                val parsed = parseFromObservation(obs)
                if (parsed is CommandParseResult.Success) {
                    val hasRealActionExecuted = checkpoints.any { it.status == BridgeResult.STATUS_SUCCESS && it.action != BridgeAction.TASK_COMPLETE.wireName && it.action != BridgeAction.FINISH.wireName }
                    if ((parsed.action == BridgeAction.TASK_COMPLETE || parsed.action == BridgeAction.FINISH) &&
                        minCyclesExpected >= 2 && !hasRealActionExecuted
                    ) {
                        if (correctionAttempt < maxCorrectionAttemptsPerStep) {
                            correctionAttempt++
                            totalCorrections++
                            pendingCorrection = PendingCorrection(
                                errorCode = "PREMATURE_COMPLETE",
                                reason = "task_complete was returned before any device action executed (at least 1 device action is required).",
                                expectedSchema = BridgeActionRegistry.schemaHintForError(BridgeAction.OPEN_APP),
                            )
                            BridgeEventLog.warn("AutonomousLoop", "Step $step premature completion; requesting correction $correctionAttempt/$maxCorrectionAttemptsPerStep", taskId = reqId)
                            continue
                        }
                        return failLoop(checkpoints, "Step $step stopped: premature task_complete before any verified action")
                    }

                    validatedCmd = parsed.command.copy(
                        parentTaskId = parsed.command.parentTaskId ?: parentTaskId,
                        requestId = parsed.command.requestId ?: reqId,
                        stepIndex = parsed.command.stepIndex ?: step,
                    )
                    validatedAction = parsed.action
                } else {
                    val (errCode, errReason, errSchema) = when (parsed) {
                        is CommandParseResult.Rejected -> Triple(
                            parsed.errorCode,
                            parsed.reason,
                            parsed.expectedSchema ?: BridgeActionRegistry.schemaHintForError(parsed.action),
                        )
                        is CommandParseResult.NotFound -> Triple(
                            "NO_LUIMAS_JSON",
                            parsed.reason,
                            BridgeActionRegistry.compactPromptCatalog(),
                        )
                    }
                    if (!isRecoverableProtocolError(errCode)) {
                        return failLoop(checkpoints, "Step $step rejected non-recoverable error ($errCode): $errReason")
                    }
                    if (correctionAttempt >= maxCorrectionAttemptsPerStep) {
                        return failLoop(
                            checkpoints,
                            "Step $step failed after $maxCorrectionAttemptsPerStep correction attempt(s): $errCode: $errReason",
                        )
                    }
                    correctionAttempt++
                    totalCorrections++
                    pendingCorrection = PendingCorrection(errCode, errReason, errSchema)
                    BridgeEventLog.warn(
                        "AutonomousLoop",
                        "Step $step protocol error ($errCode); sending correction $correctionAttempt/$maxCorrectionAttemptsPerStep",
                        taskId = reqId,
                    )
                }
            }

            val cmd = validatedCmd
            val action = validatedAction ?: continue

            // Admit validated command through TaskSessionManager (duplicate task_id, step cap, loop detection, accurate step count).
            when (val admission = bridge.sessionManager.admitCommand(cmd)) {
                is AdmissionResult.Rejected -> {
                    return failLoop(checkpoints, "Step $step rejected (${admission.errorCode}): ${admission.reason}")
                }
                is AdmissionResult.Accepted -> Unit
            }

            // Handle terminal actions.
            if (action.isTerminal) {
                val summary = cmd.parameters["summary"]?.toString()?.trim('"')
                    ?: cmd.parameters["reason"]?.toString()?.trim('"')
                    ?: action.wireName
                val cp = LoopCheckpoint(step, stepReqId, cmd.taskId, action.wireName, if (action == BridgeAction.TASK_FAILED) "error" else "success", true, summary, targetPackage = activeTargetPackage)
                checkpoints.add(cp)
                bridge.sessionManager.completeActive()
                if (speakUpdates) safeSpeak(summary)
                val finalState = if (action == BridgeAction.TASK_FAILED) AutonomousLoopState.FAILED else AutonomousLoopState.COMPLETED
                val done = _snapshot.value.copy(
                    state = finalState,
                    lastAction = action.wireName,
                    lastResult = summary,
                    aiCyclesCompleted = cycles,
                    correctionAttempts = totalCorrections,
                    activeTargetPackage = activeTargetPackage,
                    checkpoints = checkpoints.toList(),
                )
                _snapshot.value = done
                return done
            }

            // Restore target application before executing device-scoped actions so we never accidentally
            // inspect or scroll ChatGPT instead of the intended target app!
            var result: BridgeResult
            if (requiresTargetApp(action)) {
                val targetPkg = activeTargetPackage
                if (targetPkg == null) {
                    val fgPkg = bridge.accessibilityExecutor.foregroundPackage()
                    if (fgPkg == null || fgPkg == BridgeConstants.CHATGPT_PACKAGE) {
                        result = BridgeResult.failure(
                            taskId = cmd.taskId,
                            status = BridgeResult.STATUS_ERROR,
                            result = "No target app is open (foreground is ChatGPT). Call open_app first before '${action.wireName}'.",
                            errorCode = "TARGET_APP_NOT_OPEN",
                            parentTaskId = parentTaskId,
                            requestId = stepReqId,
                            stepIndex = step,
                        )
                        checkpoints.add(LoopCheckpoint(step, stepReqId, cmd.taskId, action.wireName, result.status, false, result.result, targetPackage = activeTargetPackage))
                        lastResultJson = bridge.securityManager.redactSensitiveScreenText(result.toJson(pretty = false))
                        continue
                    }
                } else {
                    _snapshot.value = _snapshot.value.copy(state = AutonomousLoopState.RESTORING_TARGET, activeTargetPackage = targetPkg)
                    val restored = actionExecutor.restoreTargetApp(targetPkg)
                    if (!restored.ok) {
                        result = BridgeResult.failure(
                            taskId = cmd.taskId,
                            status = BridgeResult.STATUS_ERROR,
                            result = "Failed to restore target app '$targetPkg' before '${action.wireName}': ${restored.message}",
                            errorCode = "TARGET_RESTORE_FAILED",
                            parentTaskId = parentTaskId,
                            requestId = stepReqId,
                            stepIndex = step,
                        )
                        checkpoints.add(LoopCheckpoint(step, stepReqId, cmd.taskId, action.wireName, result.status, false, result.result, targetPackage = targetPkg))
                        lastResultJson = bridge.securityManager.redactSensitiveScreenText(result.toJson(pretty = false))
                        continue
                    }
                }
            }

            // Execute & verify (handling explicit confirmation pauses cleanly).
            _snapshot.value = _snapshot.value.copy(state = AutonomousLoopState.EXECUTING, lastAction = action.wireName)
            var (execRes, _) = actionExecutor.execute(cmd, action, session, userConfirmedSensitive = false)

            if (execRes.status == BridgeResult.STATUS_NEEDS_CONFIRMATION) {
                val deferred = CompletableDeferred<Boolean>()
                confirmDeferred = deferred
                val pending = PendingConfirmation(
                    category = execRes.result.substringBefore(":").trim(),
                    reason = execRes.result,
                    command = cmd,
                    action = action,
                )
                _snapshot.value = _snapshot.value.copy(
                    state = AutonomousLoopState.AWAITING_CONFIRMATION,
                    pendingConfirmation = pending,
                )
                if (speakUpdates) safeSpeak("Confirmation required: ${pending.reason}")
                val approved = deferred.await()
                confirmDeferred = null
                if (!approved || isStopped(session)) {
                    return finishCancelled(checkpoints, "User declined confirmation for ${action.wireName}")
                }
                execRes = if (action == BridgeAction.REQUEST_CONFIRMATION) {
                    BridgeResult.success(cmd.taskId, "User approved confirmation", parentTaskId = parentTaskId, requestId = stepReqId, stepIndex = step)
                } else {
                    actionExecutor.execute(cmd, action, session, userConfirmedSensitive = true).first
                }
            }
            result = execRes

            // Update active target app context and capture a concise redacted screen summary before switching back to ChatGPT.
            val observedPkg = result.data?.strField("foreground_package")
            when (action) {
                BridgeAction.OPEN_APP -> {
                    val requestedPkg = cmd.parameters.strField("package")
                    if (result.status == BridgeResult.STATUS_SUCCESS && !requestedPkg.isNullOrBlank() && requestedPkg != BridgeConstants.CHATGPT_PACKAGE) {
                        activeTargetPackage = if (!observedPkg.isNullOrBlank() && observedPkg != BridgeConstants.CHATGPT_PACKAGE) observedPkg else requestedPkg
                    }
                }
                BridgeAction.SEARCH_WEB -> {
                    if (result.status == BridgeResult.STATUS_SUCCESS && !observedPkg.isNullOrBlank() && observedPkg != BridgeConstants.CHATGPT_PACKAGE) {
                        activeTargetPackage = observedPkg
                    }
                }
                BridgeAction.GO_HOME, BridgeAction.HOME -> activeTargetPackage = null
                else -> Unit
            }

            val previewText = result.data?.strField("screen_preview")?.takeIf { it.isNotBlank() }
            if (previewText != null) {
                lastTargetScreenSummary = bridge.securityManager.redactSensitiveScreenText(previewText).take(500)
            } else if (activeTargetPackage != null && action in captureSummaryActions) {
                val targetSnap = bridge.accessibilityExecutor.readFreshSnapshot(80)
                if (targetSnap != null && targetSnap.packageName == activeTargetPackage) {
                    lastTargetScreenSummary = bridge.securityManager.redactSensitiveScreenText(targetSnap.compressedText).take(500)
                }
            }

            _snapshot.value = _snapshot.value.copy(
                state = AutonomousLoopState.RETURNING_RESULT,
                lastResult = result.result,
                aiCyclesCompleted = cycles,
                correctionAttempts = totalCorrections,
                activeTargetPackage = activeTargetPackage,
            )
            checkpoints.add(
                LoopCheckpoint(
                    stepIndex = step,
                    requestId = stepReqId,
                    taskId = cmd.taskId,
                    action = action.wireName,
                    status = result.status,
                    verified = result.verified,
                    summary = result.result,
                    targetPackage = activeTargetPackage,
                ),
            )
            _snapshot.value = _snapshot.value.copy(checkpoints = checkpoints.toList())
            lastResultJson = bridge.securityManager.redactSensitiveScreenText(result.toJson(pretty = false))

            // Brief settle before sending result back to ChatGPT (reduced to avoid unnecessary latency).
            delay(250L)
        }

        bridge.sessionManager.completeActive()
        return failLoop(checkpoints, "Reached max autonomous steps ($maxSteps) without task_complete")
    }

    private data class PendingCorrection(
        val errorCode: String,
        val reason: String,
        val expectedSchema: String,
    )

    private fun parseFromObservation(obs: StreamObservation): CommandParseResult {
        val candidates = buildList {
            obs.assistantText?.let(::add)
            obs.candidatePayloads.forEach { if (it !in this) add(it) }
        }
        var lastRejected: CommandParseResult.Rejected? = null
        for (c in candidates) {
            if (ChatGPTNodeInspector.isDiagProbeText(c)) continue
            when (val res = CommandParser.parseFirst(c)) {
                is CommandParseResult.Success -> return res
                is CommandParseResult.Rejected -> lastRejected = res
                is CommandParseResult.NotFound -> Unit
            }
        }
        return lastRejected ?: CommandParseResult.NotFound("No valid LUIMAS_V1 JSON found in response")
    }

    private fun isStopped(session: TaskSession): Boolean =
        cancelRequested || bridge.securityManager.isEmergencyStopped || !session.isActive

    private fun finishCancelled(checkpoints: List<LoopCheckpoint>, reason: String): AutonomousLoopSnapshot {
        val snap = _snapshot.value.copy(
            state = AutonomousLoopState.CANCELLED,
            lastError = reason,
            checkpoints = checkpoints.toList(),
            pendingConfirmation = null,
        )
        _snapshot.value = snap
        return snap
    }

    private fun failLoop(checkpoints: List<LoopCheckpoint>, reason: String): AutonomousLoopSnapshot {
        bridge.sessionManager.cancelActive(reason)
        BridgeEventLog.warn("AutonomousLoop", "Failed: $reason")
        val snap = _snapshot.value.copy(
            state = AutonomousLoopState.FAILED,
            lastError = reason,
            checkpoints = checkpoints.toList(),
            pendingConfirmation = null,
        )
        _snapshot.value = snap
        return snap
    }

    private fun safeSpeak(text: String) {
        val _ignored = runCatching {
            ReadAloud.speak(context, bridge.securityManager.redactSensitiveScreenText(text), prefs.voiceLanguageTag)
        }
    }

    private fun nextId(prefix: String): String =
        "${prefix}_${requestCounter.incrementAndGet()}_${UUID.randomUUID().toString().take(4)}"

    private fun kotlinx.serialization.json.JsonObject.strField(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    companion object {
        const val DEFAULT_MAX_CORRECTIONS_PER_STEP = 2

        private val nonRecoverableErrorCodes = setOf(
            "FORBIDDEN_ACTION",
            "PAYLOAD_TOO_LARGE",
        )

        private val captureSummaryActions = setOf(
            BridgeAction.OPEN_APP,
            BridgeAction.CLICK_ELEMENT,
            BridgeAction.TAP,
            BridgeAction.ENTER_TEXT,
            BridgeAction.TYPE_TEXT,
            BridgeAction.SCROLL,
            BridgeAction.GO_BACK,
            BridgeAction.BACK,
            BridgeAction.SEARCH_WEB,
        )

        private val targetAppActions = setOf(
            BridgeAction.READ_SCREEN,
            BridgeAction.INSPECT_SCREEN,
            BridgeAction.SCROLL,
            BridgeAction.CLICK_ELEMENT,
            BridgeAction.TAP,
            BridgeAction.TYPE_TEXT,
            BridgeAction.ENTER_TEXT,
            BridgeAction.BACK,
            BridgeAction.GO_BACK,
        )

        fun requiresTargetApp(action: BridgeAction): Boolean = action in targetAppActions

        /** Only protocol/schema formatting errors may be auto-corrected; security violations stop immediately. */
        fun isRecoverableProtocolError(errorCode: String): Boolean =
            errorCode !in nonRecoverableErrorCodes

        fun summarizeExecutedActions(checkpoints: List<LoopCheckpoint>): String {
            if (checkpoints.isEmpty()) return "none"
            return checkpoints.takeLast(6).joinToString(", ") {
                "step${it.stepIndex}:${it.action}(${it.status})"
            }
        }

        fun buildInitialPrompt(
            parentTaskId: String,
            reqId: String,
            goal: String,
            maxSteps: Int,
            minCycles: Int,
        ): String {
            val cycleHint = if (minCycles >= 2) " Execute at least one verified device action before task_complete." else ""
            return "LUIMAS_REQ $reqId (parent_task_id=$parentTaskId, request_id=$reqId, step=1/$maxSteps). " +
                "Goal: $goal. " +
                "Reply with ONLY ONE strict LUIMAS_V1 JSON object.$cycleHint " +
                BridgeActionRegistry.compactPromptCatalog()
        }

        fun buildFollowUpPrompt(
            parentTaskId: String,
            reqId: String,
            step: Int,
            goal: String,
            lastResultJson: String,
            activeTargetPackage: String? = null,
            targetScreenSummary: String? = null,
        ): String = buildString {
            append("LUIMAS_REQ $reqId (parent_task_id=$parentTaskId, request_id=$reqId, step=$step). ")
            append("Goal: $goal. ")
            if (!activeTargetPackage.isNullOrBlank()) {
                append("Active target app: $activeTargetPackage (Luimas will restore it before device actions). ")
            }
            append("Previous result: ${lastResultJson.take(900)}. ")
            if (!targetScreenSummary.isNullOrBlank()) {
                append("Target screen preview (redacted): ${targetScreenSummary.take(400)}. ")
            }
            append("Reply with ONLY ONE next LUIMAS_V1 JSON action (exact schema keys only; no extra keys), or task_complete/task_failed.")
        }

        fun buildCorrectionPrompt(
            parentTaskId: String,
            reqId: String,
            step: Int,
            correctionAttempt: Int,
            maxCorrections: Int,
            errorCode: String,
            errorReason: String,
            expectedSchema: String,
            executedSummary: String,
        ): String = buildString {
            append("LUIMAS_REQ $reqId (parent_task_id=$parentTaskId, request_id=$reqId, step=$step, correction=$correctionAttempt/$maxCorrections). ")
            append("Your previous JSON was NOT executed. Validation error: $errorCode — $errorReason. ")
            append("$expectedSchema ")
            append("Already executed (do NOT repeat): $executedSummary. ")
            append("Reply with ONLY ONE corrected LUIMAS_V1 JSON object using a unique task_id.")
        }
    }
}
