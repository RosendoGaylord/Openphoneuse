package com.phoneuse.bridge

import android.content.Context
import com.phoneuse.app.ReadAloud
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
    PARTIALLY_COMPLETED,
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
    val verificationStage: String? = null,
    val backend: String? = null,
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
    val finalForegroundPackage: String? = null,
    val totalDurationMs: Long = 0L,
    val budgetExtensions: Int = 0,
    val executionMode: String = "",
    val activeProvider: String = "",
    val selectionReason: String = "",
    val freeAiRequests: Int = 0,
    val chatGptRequests: Int = 0,
    val fallbackCount: Int = 0,
    val lastFallbackReason: String = "",
    val requestedSubgoals: Int = 0,
    val recognizedSubgoals: Int = 0,
    val completedSubgoals: Int = 0,
    val verifiedSubgoals: Int = 0,
    val failedSubgoals: Int = 0,
    val unresolvedSubgoals: Int = 0,
    val checkpoints: List<LoopCheckpoint> = emptyList(),
    val pendingConfirmation: PendingConfirmation? = null,
    val observability: RoutingObservabilitySnapshot = RoutingObservabilitySnapshot(),
)

data class AiTurnRequest(
    val parentTaskId: String,
    val requestId: String,
    val step: Int,
    val prompt: String,
    val timeoutMs: Long,
    val isCancelled: () -> Boolean,
)

sealed interface AiTurnResult {
    data class Reply(
        val provider: SelectedAiProvider,
        val rawText: String,
        val candidatePayloads: List<String> = emptyList(),
        val fingerprint: String? = null,
        val latencyMs: Long = 0L,
    ) : AiTurnResult

    data class Failure(
        val provider: SelectedAiProvider,
        val errorCode: String,
        val message: String,
        val retryable: Boolean = false,
        val cancelled: Boolean = false,
        val latencyMs: Long = 0L,
    ) : AiTurnResult
}

/**
 * Provider-independent AI turn transport used by [AutonomousBridgeLoop].
 * Decouples orchestration from ChatGPT Accessibility or FreeAi HTTP so the selected
 * provider strictly controls every AI cycle (planning, follow-ups, corrections, completion).
 */
fun interface AutonomousAiTransport {
    suspend fun sendTurn(request: AiTurnRequest): AiTurnResult
}

/**
 * Stateful continuous bidirectional communication loop honoring [ExecutionMode] and [AiProviderRouter]:
 *
 * User command → deterministic fast-path (when eligible & allowed)
 * → route via [AiProviderRouter] (LOCAL_ONLY / ORIGINAL_LUIMAS / CHATGPT_BRIDGE / FREEAI_BACKGROUND / INTELLIGENT_AUTO)
 * → send every AI cycle (initial, follow-up, correction) to the selected provider ONLY
 * → observe correlated non-duplicate LUIMAS_V1 JSON → validate strictly
 * → bounded correction retries → security/confirmation gate → execute semantically
 * → verify actual state with [VerificationStage] → capture target preview
 * → repeat until task_complete / task_failed / cancel / budget.
 */
class AutonomousBridgeLoop(
    private val context: Context,
    private val bridge: ChatGPTCommunicationBridge,
    private val actionExecutor: BridgeActionExecutor,
    private val prefs: BridgePrefs,
    private val appResolver: BridgeAppResolver = actionExecutor.appResolver,
    private val freeAiProvider: com.phoneuse.bridge.freeai.FreeAiProvider? = null,
    private val providerRouter: AiProviderRouter = AiProviderRouter(),
    private val chatGptTransport: AutonomousAiTransport? = null,
    private val freeAiTransport: AutonomousAiTransport? = null,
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

    @Volatile
    private var activeFreeAiRequestId: String? = null

    fun cancel(reason: String = "Cancelled by user") {
        cancelRequested = true
        confirmDeferred?.complete(false)
        confirmDeferred = null
        activeFreeAiRequestId = null
        freeAiProvider?.cancelActive()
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
     * Reuses [BridgeAppResolver] so "open calculator" resolves `com.oneplus.calculator` directly.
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
     * ChatGPT ↔ Luimas execution with schema-aware prompts, installed-app hints, adaptive step budget,
     * bounded correction retries, target-app context restoration, and final target restoration.
     */
    suspend fun runGoal(
        userGoal: String,
        forceChatGPTLoop: Boolean = false,
        maxSteps: Int = prefs.maxAutonomousSteps,
        minCyclesExpected: Int = 1,
        maxCorrectionAttemptsPerStep: Int = DEFAULT_MAX_CORRECTIONS_PER_STEP,
        speakUpdates: Boolean = prefs.speakProgress,
        executionMode: ExecutionMode = prefs.executionMode,
    ): AutonomousLoopSnapshot {
        val runStartMs = System.currentTimeMillis()
        cancelRequested = false
        processedResponseFingerprints.clear()
        sentRequestIds.clear()
        activeFreeAiRequestId = null

        val parentTaskId = "pt_${UUID.randomUUID().toString().take(8)}"
        val hardMax = maxSteps.coerceAtLeast(10).coerceAtMost(20)
        val overallTimeout = if (executionMode == ExecutionMode.FREEAI_BACKGROUND || executionMode == ExecutionMode.INTELLIGENT_AUTO) {
            180_000L
        } else {
            120_000L
        }
        val budget = AdaptiveBudget(
            initialSteps = maxSteps.coerceIn(4, 10),
            hardMaxSteps = hardMax,
            extensionStep = 2,
            maxNoProgressSteps = 3,
            overallTimeoutMs = overallTimeout,
        )
        val session = bridge.sessionManager.startSession("Autonomous: ${userGoal.take(60)}", userAuthorized = true, maxSteps = hardMax)
        val checkpoints = ArrayList<LoopCheckpoint>()
        val targetTracker = TargetNavigationTracker()
        var cycles = 0
        var totalCorrections = 0
        var freeAiReqs = 0
        var chatGptReqs = 0
        var fallbackCount = 0
        var lastFallbackReason = ""
        var totalAiResponseMs = 0L
        var activeTargetPackage: String? = null
        var lastTargetScreenSummary: String? = null
        var lastObservedScreenHash = 0

        _snapshot.value = AutonomousLoopSnapshot(
            state = AutonomousLoopState.PLANNING,
            parentTaskId = parentTaskId,
            maxSteps = budget.currentLimit,
            userCommand = userGoal,
            executionMode = executionMode.name,
            activeProvider = SelectedAiProvider.NONE_LOCAL.wireName,
        )

        // ORIGINAL_LUIMAS stays independent and untouched; never hijack it into bridge AI loops.
        if (executionMode == ExecutionMode.ORIGINAL_LUIMAS) {
            return failLoop(
                checkpoints,
                "ORIGINAL_LUIMAS mode is active: use the Home Screen chat/voice assistant (bridge loop did not call ChatGPT or FreeAi).",
                activeTargetPackage, runStartMs, budget,
            ).also {
                BridgeEventLog.info("ProviderRouter", "Blocked bridge loop because executionMode=ORIGINAL_LUIMAS")
            }
        }

        // `forceChatGPTLoop` is preserved ONLY as "skip local fast-path" — it MUST NOT silently override
        // explicit FREEAI_BACKGROUND or LOCAL_ONLY modes!
        val skipLocalFastPath = forceChatGPTLoop && executionMode != ExecutionMode.LOCAL_ONLY
        if (forceChatGPTLoop && executionMode == ExecutionMode.FREEAI_BACKGROUND) {
            BridgeEventLog.info("ProviderRouter", "skip-local flag active; keeping explicit provider FREEAI_BACKGROUND (no ChatGPT override)")
        }

        var effectiveGoalForAi = userGoal
        var completedLocalNotes = emptyList<String>()
        var localCompletedCount = 0
        var localVerifiedCount = 0
        var localFailedCount = 0
        var requestedSubgoalCount = 0
        var recognizedSubgoalCount = 0
        var unresolvedSubgoalCount = 0

        if (!skipLocalFastPath) {
            val multiPlan = MultiIntentPlanner.plan(
                rawGoal = userGoal,
                resolveCalculator = { actionExecutor.findCalculatorPackage() },
                resolveChrome = { actionExecutor.findChromePackage() },
                nextId = { nextId("local") },
            )
            requestedSubgoalCount = multiPlan.intents.size
            recognizedSubgoalCount = multiPlan.supportedIntents.size
            unresolvedSubgoalCount = multiPlan.unresolvedIntents.size

            if (multiPlan.isFullyLocal) {
                executeMultiIntentLocalPlan(
                    plan = multiPlan,
                    executionMode = executionMode,
                    session = session,
                    parentTaskId = parentTaskId,
                    checkpoints = checkpoints,
                    runStartMs = runStartMs,
                    speakUpdates = speakUpdates,
                )?.let { return it }
            } else if (multiPlan.hasPartialLocal) {
                // Execute supported local intents ONCE; never repeat them when escalating unresolved clauses to AI.
                val partialExec = executeSupportedSubIntents(
                    plan = multiPlan,
                    executionMode = executionMode,
                    session = session,
                    parentTaskId = parentTaskId,
                    checkpoints = checkpoints,
                )
                completedLocalNotes = partialExec.notes
                localCompletedCount = partialExec.completed
                localVerifiedCount = partialExec.verified
                localFailedCount = partialExec.failed
                activeTargetPackage = partialExec.lastTargetPackage
                if (executionMode == ExecutionMode.LOCAL_ONLY) {
                    val finalState = if (partialExec.completed > 0) AutonomousLoopState.PARTIALLY_COMPLETED else AutonomousLoopState.FAILED
                    val summary = buildString {
                        if (partialExec.notes.isNotEmpty()) append(partialExec.notes.joinToString("; "))
                        if (multiPlan.unresolvedIntents.isNotEmpty()) {
                            if (isNotEmpty()) append(" | ")
                            append("Unresolved in LOCAL_ONLY mode: ")
                            append(multiPlan.unresolvedIntents.joinToString("; ") { it.rawText })
                        }
                    }
                    if (finalState == AutonomousLoopState.FAILED) bridge.sessionManager.failActive(summary)
                    else bridge.sessionManager.completeActive()
                    if (speakUpdates && summary.isNotBlank()) safeSpeak(summary)
                    val done = _snapshot.value.copy(
                        state = finalState,
                        stepIndex = checkpoints.size,
                        lastResult = summary,
                        lastError = if (finalState == AutonomousLoopState.FAILED) summary else "Unresolved subgoals: $unresolvedSubgoalCount",
                        activeProvider = SelectedAiProvider.NONE_LOCAL.wireName,
                        selectionReason = "Mixed local/unresolved command in LOCAL_ONLY mode (zero external AI calls)",
                        activeTargetPackage = activeTargetPackage,
                        finalForegroundPackage = partialExec.lastForegroundPackage,
                        totalDurationMs = System.currentTimeMillis() - runStartMs,
                        requestedSubgoals = requestedSubgoalCount,
                        recognizedSubgoals = recognizedSubgoalCount,
                        completedSubgoals = localCompletedCount,
                        verifiedSubgoals = localVerifiedCount,
                        failedSubgoals = localFailedCount,
                        unresolvedSubgoals = unresolvedSubgoalCount,
                        checkpoints = checkpoints.toList(),
                    )
                    _snapshot.value = done
                    return done
                }
                val unresolvedText = multiPlan.unresolvedIntents.joinToString("; ") { it.rawText }
                effectiveGoalForAi = "$unresolvedText (Already completed locally — do NOT repeat: ${partialExec.notes.joinToString("; ")})"
            }
        }

        // Resolve the authoritative AI provider via shared AutonomousTurnCoordinator.
        val freeAiConfigured = freeAiTransport != null || (freeAiProvider?.prefs?.isConfigured() == true)
        val freeAiEnabled = freeAiTransport != null || (freeAiProvider?.prefs?.enabled == true)
        val freeAiAck = freeAiTransport != null || (freeAiProvider?.prefs?.privacyAcknowledged == true)
        val chatGptReady = chatGptTransport != null || bridge.accessibilityExecutor.isAvailable()
        val route = AutonomousTurnCoordinator.resolveRoute(
            mode = executionMode,
            goal = userGoal,
            forceSkipLocal = forceChatGPTLoop,
            isDeterministicLocal = false,
            freeAiEnabled = freeAiEnabled,
            freeAiPrivacyAck = freeAiAck,
            freeAiReady = freeAiConfigured,
            chatGptReady = chatGptReady,
            allowFallbackToChatGpt = freeAiProvider?.prefs?.allowFallbackToChatGpt == true,
            router = providerRouter,
        )
        BridgeEventLog.info(
            "ProviderRouter",
            "mode=$executionMode -> provider=${route.activeProvider.wireName} fallback=${route.fallbackProvider?.wireName ?: "none"} (${route.selectionReason})",
        )
        if (route.shouldAbort) {
            _snapshot.value = _snapshot.value.copy(
                activeProvider = route.activeProvider.wireName,
                selectionReason = route.selectionReason,
            )
            return failLoop(checkpoints, route.abortReason, activeTargetPackage, runStartMs, budget)
        }

        var activeProvider = route.activeProvider
        var fallbackProvider = route.fallbackProvider
        var selectionReason = route.selectionReason
        _snapshot.value = _snapshot.value.copy(
            executionMode = executionMode.name,
            activeProvider = activeProvider.wireName,
            selectionReason = selectionReason,
        )

        val relevantAppsHint = BridgeAppResolver.formatPromptHint(appResolver.relevantAppsForGoal(userGoal))
        if (speakUpdates) {
            val spokenName = if (activeProvider == SelectedAiProvider.FREEAI_BACKGROUND) "FreeAi" else "ChatGPT"
            safeSpeak("Starting task with $spokenName.")
        }

        var lastResultJson = ""
        var step = 0
        while (budget.canContinue()) {
            step++
            if (isStopped(session)) return finishCancelled(checkpoints, "Stopped before step $step", activeTargetPackage, runStartMs, budget)

            var correctionAttempt = 0
            var pendingCorrection: PendingCorrection? = null
            var validatedCmd: BridgeCommand? = null
            var validatedAction: BridgeAction? = null
            var stepReqId = ""

            while (validatedCmd == null) {
                if (isStopped(session)) return finishCancelled(checkpoints, "Stopped before step $step request", activeTargetPackage, runStartMs, budget)
                if (budget.isTimedOut()) return failLoop(checkpoints, budget.stopReason(), activeTargetPackage, runStartMs, budget)

                val reqId = nextId("req")
                if (reqId in sentRequestIds) {
                    return failLoop(checkpoints, "Duplicate request_id prevented: $reqId", activeTargetPackage, runStartMs, budget)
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
                    step == 1 -> buildInitialPrompt(
                        parentTaskId = parentTaskId,
                        reqId = reqId,
                        goal = effectiveGoalForAi,
                        maxSteps = budget.currentLimit,
                        minCycles = minCyclesExpected,
                        installedAppsHint = relevantAppsHint,
                    )
                    else -> buildFollowUpPrompt(
                        parentTaskId = parentTaskId,
                        reqId = reqId,
                        step = step,
                        goal = effectiveGoalForAi,
                        lastResultJson = lastResultJson,
                        activeTargetPackage = activeTargetPackage,
                        targetScreenSummary = lastTargetScreenSummary,
                        isFinalStep = budget.isFinalReservedStep(),
                    )
                }

                _snapshot.value = _snapshot.value.copy(
                    state = if (pendingCorrection != null) AutonomousLoopState.CORRECTING else AutonomousLoopState.AWAITING_CHATGPT,
                    activeRequestId = reqId,
                    stepIndex = step,
                    maxSteps = budget.currentLimit,
                    correctionAttempts = totalCorrections,
                    activeTargetPackage = activeTargetPackage,
                    budgetExtensions = budget.extensionsUsed,
                )

                val turnTimeout = when (activeProvider) {
                    SelectedAiProvider.FREEAI_BACKGROUND ->
                        (freeAiProvider?.prefs?.timeoutMs ?: FreeAiTimeoutDefault).coerceAtMost(budget.remainingMs().coerceAtLeast(15_000L))
                    else -> prefs.responseTimeoutMs.coerceAtMost(budget.remainingMs().coerceAtLeast(10_000L))
                }
                val turnReq = AiTurnRequest(
                    parentTaskId = parentTaskId,
                    requestId = reqId,
                    step = step,
                    prompt = prompt,
                    timeoutMs = turnTimeout,
                    isCancelled = { isStopped(session) },
                )

                val turnOut = AutonomousTurnCoordinator.dispatchTurnWithFallback(
                    initialProvider = activeProvider,
                    fallbackProvider = fallbackProvider,
                    initialSelectionReason = selectionReason,
                    request = turnReq,
                    router = providerRouter,
                    freeAiTransport = { r -> freeAiTransport?.sendTurn(r) ?: defaultFreeAiTurn(r) },
                    chatGptTransport = { r -> chatGptTransport?.sendTurn(r) ?: defaultChatGptTurn(r) },
                )
                freeAiReqs += turnOut.freeAiDelta
                chatGptReqs += turnOut.chatGptDelta
                if (turnOut.fallbackTriggered) {
                    fallbackCount++
                    lastFallbackReason = turnOut.fallbackReason
                    BridgeEventLog.warn("ProviderRouter", "Fallback #$fallbackCount: $lastFallbackReason (no previously executed actions replayed)")
                    activeProvider = turnOut.activeProvider
                    fallbackProvider = turnOut.remainingFallback
                    selectionReason = turnOut.selectionReason
                    _snapshot.value = _snapshot.value.copy(
                        activeProvider = activeProvider.wireName,
                        selectionReason = selectionReason,
                        freeAiRequests = freeAiReqs,
                        chatGptRequests = chatGptReqs,
                        fallbackCount = fallbackCount,
                        lastFallbackReason = lastFallbackReason,
                    )
                }
                val turnResult = turnOut.result

                if (turnResult is AiTurnResult.Failure) {
                    totalAiResponseMs += turnResult.latencyMs
                    if (turnResult.cancelled || isStopped(session)) {
                        return finishCancelled(checkpoints, "Cancelled while awaiting ${activeProvider.wireName} response", activeTargetPackage, runStartMs, budget)
                    }
                    providerRouter.recordFailure(activeProvider)
                    _snapshot.value = _snapshot.value.copy(
                        activeProvider = activeProvider.wireName,
                        freeAiRequests = freeAiReqs,
                        chatGptRequests = chatGptReqs,
                        fallbackCount = fallbackCount,
                        lastFallbackReason = lastFallbackReason,
                    )
                    return failLoop(
                        checkpoints,
                        "Step $step ${activeProvider.wireName} failed (${turnResult.errorCode}): ${turnResult.message}",
                        activeTargetPackage,
                        runStartMs,
                        budget,
                    )
                }

                val reply = turnResult as AiTurnResult.Reply
                totalAiResponseMs += reply.latencyMs
                providerRouter.recordSuccess(reply.provider)
                reply.fingerprint?.let { fp ->
                    if (fp in processedResponseFingerprints) {
                        return failLoop(checkpoints, "Rejected duplicate previously processed ${reply.provider.wireName} response", activeTargetPackage, runStartMs, budget)
                    }
                    processedResponseFingerprints.add(fp)
                }
                cycles++

                _snapshot.value = _snapshot.value.copy(
                    state = AutonomousLoopState.VALIDATING,
                    aiCyclesCompleted = cycles,
                    activeProvider = activeProvider.wireName,
                    freeAiRequests = freeAiReqs,
                    chatGptRequests = chatGptReqs,
                    fallbackCount = fallbackCount,
                    lastFallbackReason = lastFallbackReason,
                )
                val parsed = parseFromReply(reply)
                if (parsed is CommandParseResult.Success) {
                    val hasRealActionExecuted = checkpoints.any {
                        it.status == BridgeResult.STATUS_SUCCESS &&
                            it.action != BridgeAction.TASK_COMPLETE.wireName &&
                            it.action != BridgeAction.FINISH.wireName
                    }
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
                            continue
                        }
                        return failLoop(checkpoints, "Step $step stopped: premature task_complete before any verified action", activeTargetPackage, runStartMs, budget)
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
                        return failLoop(checkpoints, "Step $step rejected non-recoverable error ($errCode): $errReason", activeTargetPackage, runStartMs, budget)
                    }
                    if (correctionAttempt >= maxCorrectionAttemptsPerStep) {
                        return failLoop(
                            checkpoints,
                            "Step $step failed after $maxCorrectionAttemptsPerStep correction attempt(s): $errCode: $errReason",
                            activeTargetPackage,
                            runStartMs,
                            budget,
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

            when (val admission = bridge.sessionManager.admitCommand(cmd)) {
                is AdmissionResult.Rejected -> {
                    return failLoop(checkpoints, "Step $step rejected (${admission.errorCode}): ${admission.reason}", activeTargetPackage, runStartMs, budget)
                }
                is AdmissionResult.Accepted -> Unit
            }

            // Terminal actions: restore target app cleanly when appropriate so phone isn't stranded in ChatGPT.
            if (action.isTerminal) {
                val aiSummary = cmd.parameters["summary"]?.toString()?.trim('"')
                    ?: cmd.parameters["reason"]?.toString()?.trim('"')
                    ?: action.wireName
                val summary = if (completedLocalNotes.isNotEmpty()) {
                    (completedLocalNotes + aiSummary).joinToString("; ")
                } else aiSummary
                val cp = LoopCheckpoint(
                    step, stepReqId, cmd.taskId, action.wireName,
                    if (action == BridgeAction.TASK_FAILED) "error" else "success",
                    true, summary, targetPackage = activeTargetPackage,
                    verificationStage = VerificationStage.TARGET_STATE_ACHIEVED.name, backend = "none",
                )
                checkpoints.add(cp)
                // Do not interrupt active speech (e.g., an ongoing screen description) when completing the task!
                if (speakUpdates && !ReadAloud.speaking.value) safeSpeak(summary)
                val finalFg = maybeRestoreTargetOnExit(targetTracker)
                val finalState = when {
                    action == BridgeAction.TASK_FAILED && localCompletedCount > 0 -> {
                        bridge.sessionManager.failActive(summary)
                        AutonomousLoopState.PARTIALLY_COMPLETED
                    }
                    action == BridgeAction.TASK_FAILED -> {
                        bridge.sessionManager.failActive(summary)
                        AutonomousLoopState.FAILED
                    }
                    else -> {
                        bridge.sessionManager.completeActive()
                        AutonomousLoopState.COMPLETED
                    }
                }
                val totalMs = System.currentTimeMillis() - runStartMs
                val totalCompleted = localCompletedCount + if (action != BridgeAction.TASK_FAILED) 1 else 0
                val totalVerified = localVerifiedCount + if (action != BridgeAction.TASK_FAILED) 1 else 0
                val totalFailed = localFailedCount + if (action == BridgeAction.TASK_FAILED) 1 else 0
                val obsSnap = RoutingObservabilitySnapshot(
                    selectedProvider = activeProvider.wireName,
                    selectionReason = selectionReason,
                    executionBackend = checkpoints.lastOrNull { it.backend != "none" }?.backend.orEmpty(),
                    usedAi = cycles > 0,
                    aiCycles = cycles,
                    corrections = totalCorrections,
                    fallbacks = fallbackCount,
                    aiResponseMs = totalAiResponseMs,
                    totalDurationMs = totalMs,
                    finalForeground = finalFg,
                    finalStatus = finalState.name,
                    verificationStage = cp.verificationStage.orEmpty(),
                )
                ActionDiagnosticRecord(
                    sessionId = session.sessionId,
                    parentTaskId = parentTaskId,
                    requestId = stepReqId,
                    step = step,
                    executionMode = executionMode.name,
                    selectedProvider = activeProvider.wireName,
                    selectionReason = selectionReason,
                    recognizedIntents = recognizedSubgoalCount,
                    unresolvedIntents = unresolvedSubgoalCount,
                    action = action.wireName,
                    backend = "none",
                    targetPackage = activeTargetPackage,
                    observedForeground = finalFg,
                    execStatus = cp.status,
                    verificationStage = cp.verificationStage.orEmpty(),
                    budgetLabel = budget.budgetLabel(),
                    budgetExtensionReason = budget.lastExtensionReason,
                    aiResponseDurationMs = totalAiResponseMs,
                    completedSubgoals = totalCompleted,
                    failedSubgoals = totalFailed,
                    unresolvedSubgoals = if (finalState == AutonomousLoopState.COMPLETED) 0 else unresolvedSubgoalCount,
                    finalStatus = finalState.name,
                ).emit()
                val done = _snapshot.value.copy(
                    state = finalState,
                    lastAction = action.wireName,
                    lastResult = summary,
                    aiCyclesCompleted = cycles,
                    correctionAttempts = totalCorrections,
                    activeTargetPackage = activeTargetPackage,
                    finalForegroundPackage = finalFg,
                    totalDurationMs = totalMs,
                    budgetExtensions = budget.extensionsUsed,
                    executionMode = executionMode.name,
                    activeProvider = activeProvider.wireName,
                    selectionReason = selectionReason,
                    freeAiRequests = freeAiReqs,
                    chatGptRequests = chatGptReqs,
                    fallbackCount = fallbackCount,
                    lastFallbackReason = lastFallbackReason,
                    requestedSubgoals = requestedSubgoalCount,
                    recognizedSubgoals = recognizedSubgoalCount,
                    completedSubgoals = totalCompleted,
                    verifiedSubgoals = totalVerified,
                    failedSubgoals = totalFailed,
                    unresolvedSubgoals = if (finalState == AutonomousLoopState.COMPLETED) 0 else unresolvedSubgoalCount,
                    checkpoints = checkpoints.toList(),
                    observability = obsSnap,
                )
                _snapshot.value = done
                return done
            }

            // Restore target application (with non-launcher/parent fallback!) before device-scoped actions.
            var result: BridgeResult
            var verification: VerificationOutcome? = null
            if (requiresTargetApp(action)) {
                val targetPkg = activeTargetPackage
                if (targetPkg == null) {
                    val fgPkg = bridge.accessibilityExecutor.foregroundPackage()
                    if (fgPkg == null || fgPkg == BridgeConstants.CHATGPT_PACKAGE) {
                        result = BridgeResult.failure(
                            taskId = cmd.taskId,
                            status = BridgeResult.STATUS_ERROR,
                            result = "No target app is open (foreground=${fgPkg ?: "unknown"}). Call open_app first before '${action.wireName}'.",
                            errorCode = "TARGET_APP_NOT_OPEN",
                            parentTaskId = parentTaskId,
                            requestId = stepReqId,
                            stepIndex = step,
                        )
                        checkpoints.add(LoopCheckpoint(step, stepReqId, cmd.taskId, action.wireName, result.status, false, result.result, targetPackage = activeTargetPackage, verificationStage = VerificationStage.FAILED.name))
                        lastResultJson = bridge.securityManager.redactSensitiveScreenText(result.toJson(pretty = false))
                        budget.recordStep(madeProgress = false)
                        continue
                    }
                } else {
                    _snapshot.value = _snapshot.value.copy(state = AutonomousLoopState.RESTORING_TARGET, activeTargetPackage = targetPkg)
                    val restored = actionExecutor.restoreTargetApp(
                        packageName = targetPkg,
                        activityComponent = targetTracker.activeTargetActivity,
                        fallbackPackages = targetTracker.restorationCandidates(),
                    )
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
                        checkpoints.add(LoopCheckpoint(step, stepReqId, cmd.taskId, action.wireName, result.status, false, result.result, targetPackage = targetPkg, verificationStage = VerificationStage.FAILED.name))
                        lastResultJson = bridge.securityManager.redactSensitiveScreenText(result.toJson(pretty = false))
                        budget.recordStep(madeProgress = false)
                        continue
                    }
                    restored.data["restored_package"]?.takeIf { it.isNotBlank() && it != targetPkg }?.let { alt ->
                        BridgeEventLog.info("TargetTracker", "Restored via parent task '$alt' instead of '$targetPkg'")
                        activeTargetPackage = alt
                    }
                }
            }

            _snapshot.value = _snapshot.value.copy(state = AutonomousLoopState.EXECUTING, lastAction = action.wireName)
            var (execRes, execVer) = actionExecutor.execute(
                cmd, action, session,
                userConfirmedSensitive = false,
                expectedTargetPackage = activeTargetPackage,
            )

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
                    return finishCancelled(checkpoints, "User declined confirmation for ${action.wireName}", activeTargetPackage, runStartMs, budget)
                }
                if (action == BridgeAction.REQUEST_CONFIRMATION) {
                    execRes = BridgeResult.success(cmd.taskId, "User approved confirmation", parentTaskId = parentTaskId, requestId = stepReqId, stepIndex = step)
                    execVer = VerificationOutcome(VerificationVerdict.VERIFIED, "User approved", stage = VerificationStage.TARGET_STATE_ACHIEVED)
                } else {
                    val pair = actionExecutor.execute(
                        cmd, action, session,
                        userConfirmedSensitive = true,
                        expectedTargetPackage = activeTargetPackage,
                    )
                    execRes = pair.first
                    execVer = pair.second
                }
            }
            result = execRes
            verification = execVer

            // Navigation-aware dynamic target tracking (handles e.g. com.android.settings -> com.oplus.battery!).
            val observedPkg = result.data?.strField("foreground_package")
            val capturedPkg = result.data?.strField("captured_package")?.takeIf { it.isNotBlank() } ?: observedPkg
            val targetLabel = cmd.parameters.strField("target_text") ?: cmd.parameters.strField("content_desc")
            targetTracker.recordCaptured(capturedPkg)
            when (action) {
                BridgeAction.OPEN_APP -> {
                    val requestedPkg = cmd.parameters.strField("package")
                    if (result.status == BridgeResult.STATUS_SUCCESS && !requestedPkg.isNullOrBlank() && requestedPkg != BridgeConstants.CHATGPT_PACKAGE) {
                        val nextTarget = if (!observedPkg.isNullOrBlank() && observedPkg != BridgeConstants.CHATGPT_PACKAGE && !TargetNavigationTracker.isLauncherPackage(observedPkg)) {
                            observedPkg
                        } else requestedPkg
                        targetTracker.setExplicitTarget(nextTarget, triggerAction = action.wireName)
                        activeTargetPackage = targetTracker.activeTargetPackage
                    }
                }
                BridgeAction.SEARCH_WEB -> {
                    if (result.status == BridgeResult.STATUS_SUCCESS && !observedPkg.isNullOrBlank() && observedPkg != BridgeConstants.CHATGPT_PACKAGE) {
                        targetTracker.observeTransition(observedPkg, triggerAction = action.wireName, targetLabel = cmd.parameters.strField("query"), ownPackage = context.packageName)
                        activeTargetPackage = targetTracker.activeTargetPackage
                    }
                }
                BridgeAction.CLICK_ELEMENT, BridgeAction.SCROLL_AND_CLICK, BridgeAction.TAP,
                BridgeAction.BACK, BridgeAction.GO_BACK,
                -> {
                    if (!observedPkg.isNullOrBlank()) {
                        val transition = targetTracker.observeTransition(
                            observedPackage = observedPkg,
                            triggerAction = action.wireName,
                            targetLabel = targetLabel,
                            ownPackage = context.packageName,
                        )
                        if (transition?.classification == TransitionClassification.AUTHORIZED_DELEGATION) {
                            activeTargetPackage = targetTracker.activeTargetPackage
                            // Optional lightweight Shizuku component lookup ONLY on delegated cross-package hop (no UI dump!).
                            if (bridge.shizukuExecutor.isAvailable() && context.packageManager.getLaunchIntentForPackage(observedPkg) == null) {
                                bridge.shizukuExecutor.foregroundComponent()?.let { (fp, act) ->
                                    if (fp == observedPkg && act != null) {
                                        targetTracker.observeTransition(fp, act, action.wireName, targetLabel, context.packageName)
                                    }
                                }
                            }
                        }
                    }
                }
                BridgeAction.EXECUTE_BATCH -> {
                    val batchTarget = result.data?.strField("target_package")
                    if (!batchTarget.isNullOrBlank() && batchTarget != BridgeConstants.CHATGPT_PACKAGE) {
                        targetTracker.setExplicitTarget(batchTarget, triggerAction = action.wireName)
                        activeTargetPackage = targetTracker.activeTargetPackage
                    }
                }
                BridgeAction.GO_HOME, BridgeAction.HOME -> {
                    targetTracker.clearTarget("Home action executed")
                    activeTargetPackage = null
                }
                else -> Unit
            }

            // Capture compact, line-intact redacted target preview BEFORE returning to ChatGPT!
            val previewText = result.data?.strField("screen_preview")?.takeIf { it.isNotBlank() }
            if (previewText != null) {
                lastTargetScreenSummary = bridge.securityManager.redactSensitiveScreenText(previewText)
            } else if (activeTargetPackage != null && action in captureSummaryActions) {
                val targetSnap = actionExecutor.captureTargetScreen(
                    expectedPackage = activeTargetPackage,
                    maxElements = 70,
                    maxChars = 1_600,
                    allowShizukuFallback = false,
                )
                if (targetSnap != null && targetSnap.packageName == activeTargetPackage) {
                    lastTargetScreenSummary = bridge.securityManager.redactSensitiveScreenText(targetSnap.compressedText)
                }
            }

            val afterSemanticHash = ProgressClassifier.semanticFingerprint(lastTargetScreenSummary)
            val progress = ProgressClassifier.assess(
                action = action,
                execStatus = result.status,
                verified = result.verified == true,
                beforePackage = targetTracker.history.lastOrNull()?.fromPackage,
                afterPackage = observedPkg ?: activeTargetPackage,
                beforeSemanticHash = lastObservedScreenHash,
                afterSemanticHash = afterSemanticHash,
                afterScreenPreview = lastTargetScreenSummary,
            )
            if (afterSemanticHash != 0) lastObservedScreenHash = afterSemanticHash
            val madeProgress = progress.madeProgress

            _snapshot.value = _snapshot.value.copy(
                state = AutonomousLoopState.RETURNING_RESULT,
                lastResult = result.result,
                aiCyclesCompleted = cycles,
                correctionAttempts = totalCorrections,
                activeTargetPackage = activeTargetPackage,
                budgetExtensions = budget.extensionsUsed,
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
                    verificationStage = verification.stage.name,
                    backend = result.executorUsed,
                ),
            )
            ActionDiagnosticRecord(
                sessionId = session.sessionId,
                parentTaskId = parentTaskId,
                requestId = stepReqId,
                step = step,
                executionMode = executionMode.name,
                selectedProvider = activeProvider.wireName,
                selectionReason = selectionReason,
                recognizedIntents = recognizedSubgoalCount,
                unresolvedIntents = unresolvedSubgoalCount,
                action = action.wireName,
                sanitizedParams = bridge.securityManager.redactSensitiveScreenText(cmd.parameters.toString()),
                backend = result.executorUsed.orEmpty(),
                targetPackage = activeTargetPackage,
                observedForeground = observedPkg,
                capturePackage = capturedPkg,
                semanticNodes = result.data?.strField("semantic_nodes")?.toIntOrNull() ?: 0,
                execStatus = result.status,
                verificationStage = verification.stage.name,
                progressClass = progress.kind.name,
                progressReason = progress.reason,
                recoveryAttempts = correctionAttempt,
                budgetLabel = budget.budgetLabel(),
                budgetExtensionReason = budget.lastExtensionReason,
                aiResponseDurationMs = totalAiResponseMs,
                completedSubgoals = localCompletedCount,
                failedSubgoals = localFailedCount,
                unresolvedSubgoals = unresolvedSubgoalCount,
            ).emit()
            _snapshot.value = _snapshot.value.copy(checkpoints = checkpoints.toList())
            lastResultJson = bridge.securityManager.redactSensitiveScreenText(result.toJson(pretty = false))

            if (!budget.recordStep(madeProgress, progress.reason)) {
                return failLoop(checkpoints, budget.stopReason(), activeTargetPackage, runStartMs, budget)
            }
            delay(160L)
        }

        return failLoop(checkpoints, budget.stopReason(), activeTargetPackage, runStartMs, budget)
    }

    private suspend fun maybeRestoreTargetOnExit(tracker: TargetNavigationTracker): String? {
        val targetPackage = tracker.activeTargetPackage
        if (targetPackage.isNullOrBlank() || targetPackage == BridgeConstants.CHATGPT_PACKAGE || cancelRequested || bridge.securityManager.isEmergencyStopped) {
            return bridge.accessibilityExecutor.foregroundPackage()
        }
        val current = bridge.accessibilityExecutor.foregroundPackage()
        if (current == targetPackage) return current
        // Only pull back out of ChatGPT (don't override if the user manually switched to another app!).
        if (current == BridgeConstants.CHATGPT_PACKAGE) {
            val restored = actionExecutor.restoreTargetApp(
                packageName = targetPackage,
                activityComponent = tracker.activeTargetActivity,
                fallbackPackages = tracker.restorationCandidates(),
            )
            if (restored.ok) return bridge.accessibilityExecutor.foregroundPackage() ?: targetPackage
        }
        return bridge.accessibilityExecutor.foregroundPackage()
    }

    private suspend fun maybeRestoreTargetOnExit(targetPackage: String?): String? {
        if (targetPackage.isNullOrBlank() || targetPackage == BridgeConstants.CHATGPT_PACKAGE || cancelRequested || bridge.securityManager.isEmergencyStopped) {
            return bridge.accessibilityExecutor.foregroundPackage()
        }
        val current = bridge.accessibilityExecutor.foregroundPackage()
        if (current == targetPackage) return current
        if (current == BridgeConstants.CHATGPT_PACKAGE) {
            val restored = actionExecutor.restoreTargetApp(targetPackage)
            if (restored.ok) return targetPackage
        }
        return bridge.accessibilityExecutor.foregroundPackage()
    }

    private data class PendingCorrection(
        val errorCode: String,
        val reason: String,
        val expectedSchema: String,
    )

    private suspend fun dispatchAiTurn(provider: SelectedAiProvider, request: AiTurnRequest): AiTurnResult =
        when (provider) {
            SelectedAiProvider.FREEAI_BACKGROUND ->
                freeAiTransport?.sendTurn(request) ?: defaultFreeAiTurn(request)
            SelectedAiProvider.CHATGPT_BRIDGE ->
                chatGptTransport?.sendTurn(request) ?: defaultChatGptTurn(request)
            else -> AiTurnResult.Failure(
                provider = provider,
                errorCode = "UNSUPPORTED_PROVIDER",
                message = "Provider '${provider.wireName}' cannot execute bridge AI turns",
                retryable = false,
            )
        }

    private suspend fun defaultFreeAiTurn(request: AiTurnRequest): AiTurnResult {
        val fai = freeAiProvider ?: return AiTurnResult.Failure(
            provider = SelectedAiProvider.FREEAI_BACKGROUND,
            errorCode = "FREEAI_NOT_INITIALIZED",
            message = "FreeAiProvider is not initialized",
            retryable = false,
        )
        if (!fai.prefs.privacyAcknowledged) {
            return AiTurnResult.Failure(
                provider = SelectedAiProvider.FREEAI_BACKGROUND,
                errorCode = "FREEAI_PRIVACY_ACK_REQUIRED",
                message = "Acknowledge third-party FreeAi privacy notice in FreeAi Settings",
                retryable = false,
            )
        }
        if (!fai.prefs.enabled) {
            return AiTurnResult.Failure(
                provider = SelectedAiProvider.FREEAI_BACKGROUND,
                errorCode = "FREEAI_DISABLED",
                message = "FreeAi background provider is disabled",
                retryable = false,
            )
        }
        val redactedPrompt = bridge.securityManager.redactSensitiveScreenText(request.prompt)
        activeFreeAiRequestId = request.requestId
        BridgeEventLog.info(
            "FreeAiProvider",
            "Sending step ${request.step} request ${request.requestId} to FreeAi loopback worker (model=${fai.prefs.selectedModel}; ChatGPT untouched)",
            taskId = request.requestId,
        )
        return try {
            val gen = fai.client.generate(
                requestId = request.requestId,
                prompt = redactedPrompt,
                model = fai.prefs.selectedModel,
                timeoutMs = request.timeoutMs,
            )
            if (request.isCancelled()) {
                AiTurnResult.Failure(SelectedAiProvider.FREEAI_BACKGROUND, "CANCELLED", "Cancelled during FreeAi request", cancelled = true, latencyMs = gen.latencyMs)
            } else if (!gen.ok) {
                AiTurnResult.Failure(
                    provider = SelectedAiProvider.FREEAI_BACKGROUND,
                    errorCode = gen.errorCode ?: "FREEAI_ERROR",
                    message = gen.message.ifBlank { "FreeAi worker failed" },
                    retryable = gen.retryable,
                    latencyMs = gen.latencyMs,
                )
            } else {
                BridgeEventLog.info(
                    "FreeAiProvider",
                    "Received FreeAi reply for ${request.requestId} via ${gen.source} in ${gen.latencyMs}ms",
                    taskId = request.requestId,
                )
                AiTurnResult.Reply(
                    provider = SelectedAiProvider.FREEAI_BACKGROUND,
                    rawText = gen.reply,
                    candidatePayloads = listOf(gen.reply),
                    fingerprint = "fai:${gen.reply.trim().hashCode()}:${gen.reply.length}",
                    latencyMs = gen.latencyMs,
                )
            }
        } finally {
            if (activeFreeAiRequestId == request.requestId) activeFreeAiRequestId = null
        }
    }

    private suspend fun defaultChatGptTurn(request: AiTurnRequest): AiTurnResult {
        val startMs = System.currentTimeMillis()
        val beforeFg = bridge.ensureDedicatedOrExistingChatGPT()
        if (beforeFg.packageName != BridgeConstants.CHATGPT_PACKAGE) {
            return AiTurnResult.Failure(
                provider = SelectedAiProvider.CHATGPT_BRIDGE,
                errorCode = "CHATGPT_FOREGROUND_FAILED",
                message = "ChatGPT could not be brought to foreground (${beforeFg.detail})",
                retryable = true,
                latencyMs = System.currentTimeMillis() - startMs,
            )
        }
        val baselineAssistant = bridge.inspectChatGPTScreen().lastAssistantMessage?.text
        val sendRes = bridge.sendMessageToChatGPT(request.prompt, autoSubmit = true)
        if (!sendRes.ok) {
            return AiTurnResult.Failure(
                provider = SelectedAiProvider.CHATGPT_BRIDGE,
                errorCode = sendRes.errorCode ?: "CHATGPT_SEND_FAILED",
                message = "Step ${request.step} send failed: ${sendRes.message}",
                retryable = sendRes.transientFailure,
                latencyMs = System.currentTimeMillis() - startMs,
            )
        }
        val obs = ChatGPTResponseObserver.awaitNextResponse(
            baselineAssistantText = baselineAssistant,
            inspectNow = { bridge.inspectChatGPTScreen() },
            isCancelled = request.isCancelled,
            timeoutMs = request.timeoutMs,
            quietWindowMs = prefs.streamQuietMs,
            ignoredFingerprints = processedResponseFingerprints,
            expectedUserPromptPrefix = "LUIMAS_REQ ${request.requestId}",
        )
        val latencyMs = System.currentTimeMillis() - startMs
        if (obs.state == BridgeResponseState.CANCELLED || request.isCancelled()) {
            return AiTurnResult.Failure(SelectedAiProvider.CHATGPT_BRIDGE, "CANCELLED", "Cancelled while awaiting ChatGPT response", cancelled = true, latencyMs = latencyMs)
        }
        if (obs.state != BridgeResponseState.COMPLETED || obs.assistantText.isNullOrBlank()) {
            return AiTurnResult.Failure(
                provider = SelectedAiProvider.CHATGPT_BRIDGE,
                errorCode = "CHATGPT_${obs.state.name}",
                message = "Step ${request.step} response failed (${obs.state}): ${obs.reason}",
                retryable = obs.state == BridgeResponseState.TIMEOUT,
                latencyMs = latencyMs,
            )
        }
        return AiTurnResult.Reply(
            provider = SelectedAiProvider.CHATGPT_BRIDGE,
            rawText = obs.assistantText,
            candidatePayloads = obs.candidatePayloads,
            fingerprint = obs.responseFingerprint,
            latencyMs = latencyMs,
        )
    }

    private fun parseFromReply(reply: AiTurnResult.Reply): CommandParseResult {
        val candidates = buildList {
            add(reply.rawText)
            reply.candidatePayloads.forEach { if (it !in this) add(it) }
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
        return lastRejected ?: CommandParseResult.NotFound("No valid LUIMAS_V1 JSON found in ${reply.provider.wireName} response")
    }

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

    private suspend fun finishCancelled(
        checkpoints: List<LoopCheckpoint>,
        reason: String,
        targetPkg: String?,
        runStartMs: Long,
        budget: AdaptiveBudget,
    ): AutonomousLoopSnapshot {
        val totalMs = System.currentTimeMillis() - runStartMs
        val snap = _snapshot.value.copy(
            state = AutonomousLoopState.CANCELLED,
            lastError = reason,
            activeTargetPackage = targetPkg,
            finalForegroundPackage = bridge.accessibilityExecutor.foregroundPackage(),
            totalDurationMs = totalMs,
            budgetExtensions = budget.extensionsUsed,
            checkpoints = checkpoints.toList(),
            pendingConfirmation = null,
        )
        _snapshot.value = snap
        return snap
    }

    private suspend fun failLoop(
        checkpoints: List<LoopCheckpoint>,
        reason: String,
        targetPkg: String?,
        runStartMs: Long,
        budget: AdaptiveBudget,
    ): AutonomousLoopSnapshot {
        bridge.sessionManager.failActive(reason)
        val finalFg = maybeRestoreTargetOnExit(targetPkg)
        val totalMs = System.currentTimeMillis() - runStartMs
        BridgeEventLog.warn(
            "AutonomousLoop",
            "FAILED: $reason (finalFg=${finalFg ?: "?"}, duration=${totalMs}ms, budgetExt=${budget.extensionsUsed})",
        )
        val snap = _snapshot.value.copy(
            state = AutonomousLoopState.FAILED,
            lastError = reason,
            activeTargetPackage = targetPkg,
            finalForegroundPackage = finalFg,
            totalDurationMs = totalMs,
            budgetExtensions = budget.extensionsUsed,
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

    private data class SubIntentExecutionSummary(
        val notes: List<String>,
        val completed: Int,
        val verified: Int,
        val failed: Int,
        val lastTargetPackage: String?,
        val lastForegroundPackage: String?,
    )

    private suspend fun executeSupportedSubIntents(
        plan: MultiIntentPlan,
        executionMode: ExecutionMode,
        session: TaskSession,
        parentTaskId: String,
        checkpoints: ArrayList<LoopCheckpoint>,
    ): SubIntentExecutionSummary {
        val supported = plan.supportedIntents
        val notesByIndex = arrayOfNulls<String>(supported.size)
        var completed = 0
        var verified = 0
        var failed = 0
        var lastTargetPkg: String? = null
        var lastFgPkg: String? = null

        // Run independent read-only native queries concurrently, preserving caller order in notesByIndex.
        val readOnlyIndexed = supported.withIndex().filter { it.value is SubIntent.DeviceInfoQuery }
        val readOnlyResults = if (readOnlyIndexed.size > 1) {
            coroutineScope {
                readOnlyIndexed.map { (idx, item) ->
                    async {
                        val q = item as SubIntent.DeviceInfoQuery
                        idx to actionExecutor.runDeviceInfo(q.capability)
                    }
                }.awaitAll()
            }
        } else {
            readOnlyIndexed.map { (idx, item) ->
                val q = item as SubIntent.DeviceInfoQuery
                idx to actionExecutor.runDeviceInfo(q.capability)
            }
        }

        for ((idx, info) in readOnlyResults) {
            val stepNo = checkpoints.size + 1
            val taskId = nextId("info")
            val cmd = BridgeCommand("LUIMAS_V1", taskId, (supported[idx] as SubIntent.DeviceInfoQuery).capability)
            // Keep TaskSessionManager step accounting strictly synchronized with UI Step=N!
            bridge.sessionManager.admitCommand(cmd)
            checkpoints.add(
                LoopCheckpoint(
                    stepNo, "local", taskId, cmd.action,
                    if (info.ok) BridgeResult.STATUS_SUCCESS else BridgeResult.STATUS_ERROR,
                    info.ok, info.summary,
                    verificationStage = if (info.ok) VerificationStage.TARGET_STATE_ACHIEVED.name else VerificationStage.FAILED.name,
                    backend = info.source,
                ),
            )
            ActionDiagnosticRecord(
                sessionId = session.sessionId,
                parentTaskId = parentTaskId,
                requestId = taskId,
                step = stepNo,
                executionMode = executionMode.name,
                selectedProvider = SelectedAiProvider.NONE_LOCAL.wireName,
                selectionReason = "Local multi-intent native query (zero external AI calls)",
                recognizedIntents = supported.size,
                unresolvedIntents = plan.unresolvedIntents.size,
                action = cmd.action,
                backend = info.source,
                execStatus = if (info.ok) BridgeResult.STATUS_SUCCESS else BridgeResult.STATUS_ERROR,
                verificationStage = if (info.ok) VerificationStage.TARGET_STATE_ACHIEVED.name else VerificationStage.FAILED.name,
                progressClass = if (info.ok) ProgressKind.SUBGOAL_COMPLETED.name else ProgressKind.NO_PROGRESS_FAILED.name,
                actionDurationMs = info.durationMs,
                aiResponseDurationMs = 0L,
            ).emit()
            if (info.ok) {
                completed++
                verified++
                notesByIndex[idx] = "${info.summary} [source: ${info.source}]"
            } else {
                failed++
                notesByIndex[idx] = "${cmd.action} failed: ${info.summary}"
            }
        }

        // Execute stateful/UI sub-intents sequentially in exact requested order.
        for ((idx, item) in supported.withIndex()) {
            if (item is SubIntent.DeviceInfoQuery) continue
            val stepNo = checkpoints.size + 1
            val startMs = System.currentTimeMillis()
            val taskId = nextId("local")

            when (item) {
                is SubIntent.Calculate -> {
                    if (!item.openCalculatorApp) {
                        val cmd = BridgeCommand("LUIMAS_V1", taskId, "noop", buildJsonObject { put("reason", "local_math") })
                        bridge.sessionManager.admitCommand(cmd)
                        val msg = "${item.expression} = ${item.expectedResult} [source: local_arithmetic_parser]"
                        checkpoints.add(
                            LoopCheckpoint(
                                stepNo, "local", taskId, "calculate_local",
                                BridgeResult.STATUS_SUCCESS, true, msg,
                                verificationStage = VerificationStage.TARGET_STATE_ACHIEVED.name,
                                backend = "local_arithmetic_parser",
                            ),
                        )
                        ActionDiagnosticRecord(
                            sessionId = session.sessionId,
                            parentTaskId = parentTaskId,
                            requestId = taskId,
                            step = stepNo,
                            executionMode = executionMode.name,
                            selectedProvider = SelectedAiProvider.NONE_LOCAL.wireName,
                            selectionReason = "Answer-only arithmetic (no Calculator app launch needed)",
                            recognizedIntents = supported.size,
                            unresolvedIntents = plan.unresolvedIntents.size,
                            action = "calculate_local",
                            backend = "local_arithmetic_parser",
                            execStatus = BridgeResult.STATUS_SUCCESS,
                            verificationStage = VerificationStage.TARGET_STATE_ACHIEVED.name,
                            progressClass = ProgressKind.SUBGOAL_COMPLETED.name,
                            actionDurationMs = System.currentTimeMillis() - startMs,
                        ).emit()
                        completed++
                        verified++
                        notesByIndex[idx] = msg
                    } else {
                        val calcPkg = item.calculatorPackage
                        if (calcPkg == null) {
                            failed++
                            notesByIndex[idx] = "Calculator app not found on device"
                            continue
                        }
                        val openCmd = BridgeCommand("LUIMAS_V1", nextId("local"), "open_app", buildJsonObject { put("package", calcPkg) })
                        bridge.sessionManager.admitCommand(openCmd)
                        val (openRes, openVer) = actionExecutor.execute(openCmd, BridgeAction.OPEN_APP, session, expectedTargetPackage = calcPkg)
                        lastTargetPkg = calcPkg
                        lastFgPkg = openRes.data?.strField("foreground_package") ?: calcPkg
                        checkpoints.add(
                            LoopCheckpoint(
                                stepNo, "local", openCmd.taskId, "open_app", openRes.status, openRes.verified, openRes.result,
                                targetPackage = calcPkg, verificationStage = openVer.stage.name, backend = openRes.executorUsed,
                            ),
                        )
                        if (openRes.status != BridgeResult.STATUS_SUCCESS) {
                            failed++
                            notesByIndex[idx] = openRes.result
                            continue
                        }
                        val keyCmd = BridgeCommand(
                            "LUIMAS_V1", nextId("local"), "enter_keypad_sequence",
                            buildJsonObject {
                                put("expression", item.expression)
                                put("clear_first", true)
                                put("press_equals", true)
                            },
                        )
                        bridge.sessionManager.admitCommand(keyCmd)
                        val (keyRes, keyVer) = actionExecutor.execute(keyCmd, BridgeAction.ENTER_KEYPAD_SEQUENCE, session, expectedTargetPackage = calcPkg)
                        val ok = keyVer.verdict == VerificationVerdict.VERIFIED
                        checkpoints.add(
                            LoopCheckpoint(
                                checkpoints.size + 1, "local", keyCmd.taskId, "enter_keypad_sequence", keyRes.status, keyRes.verified, keyRes.result,
                                targetPackage = calcPkg, verificationStage = keyVer.stage.name, backend = keyRes.executorUsed,
                            ),
                        )
                        if (ok) {
                            completed++
                            verified++
                            notesByIndex[idx] = "Calculator verified ${item.expression} = ${item.expectedResult}"
                        } else {
                            failed++
                            notesByIndex[idx] = keyRes.result
                        }
                    }
                }

                is SubIntent.OpenSettings -> {
                    val cmd = BridgeCommand("LUIMAS_V1", taskId, "open_app", buildJsonObject { put("package", BridgeConstants.SETTINGS_PACKAGE) })
                    bridge.sessionManager.admitCommand(cmd)
                    val out = actionExecutor.openSettingsDestination(item.destination)
                    val fg = out.data["foreground_package"]?.takeIf { it.isNotBlank() } ?: bridge.accessibilityExecutor.foregroundPackage()
                    lastTargetPkg = fg ?: BridgeConstants.SETTINGS_PACKAGE
                    lastFgPkg = fg
                    val stage = if (out.ok) VerificationStage.TARGET_STATE_ACHIEVED.name else VerificationStage.FAILED.name
                    checkpoints.add(
                        LoopCheckpoint(
                            stepNo, "local", taskId, "open_settings:${item.destination.key}",
                            if (out.ok) BridgeResult.STATUS_SUCCESS else BridgeResult.STATUS_ERROR,
                            out.ok, out.message,
                            targetPackage = lastTargetPkg,
                            verificationStage = stage,
                            backend = out.backend.name.lowercase(Locale.ROOT),
                        ),
                    )
                    ActionDiagnosticRecord(
                        sessionId = session.sessionId,
                        parentTaskId = parentTaskId,
                        requestId = taskId,
                        step = stepNo,
                        executionMode = executionMode.name,
                        selectedProvider = SelectedAiProvider.NONE_LOCAL.wireName,
                        selectionReason = "Standard Android Settings intent with Accessibility fallback",
                        recognizedIntents = supported.size,
                        unresolvedIntents = plan.unresolvedIntents.size,
                        action = "open_settings:${item.destination.key}",
                        backend = out.backend.name.lowercase(Locale.ROOT),
                        targetPackage = lastTargetPkg,
                        observedForeground = fg,
                        capturePackage = out.data["captured_package"],
                        execStatus = if (out.ok) BridgeResult.STATUS_SUCCESS else BridgeResult.STATUS_ERROR,
                        verificationStage = stage,
                        progressClass = if (out.ok) ProgressKind.FOREGROUND_CHANGED.name else ProgressKind.NO_PROGRESS_FAILED.name,
                        actionDurationMs = out.durationMs,
                    ).emit()
                    if (out.ok) {
                        completed++
                        verified++
                        notesByIndex[idx] = out.message
                    } else {
                        failed++
                        notesByIndex[idx] = "Failed to open ${item.destination.label} settings: ${out.message}"
                    }
                }

                is SubIntent.OpenApp -> {
                    val pkg = item.resolvedPackage
                    if (pkg == null) {
                        failed++
                        notesByIndex[idx] = "Could not resolve installed package for '${item.appKey}'"
                        continue
                    }
                    val cmd = BridgeCommand("LUIMAS_V1", taskId, "open_app", buildJsonObject { put("package", pkg) })
                    bridge.sessionManager.admitCommand(cmd)
                    val (res, ver) = actionExecutor.execute(cmd, BridgeAction.OPEN_APP, session, expectedTargetPackage = pkg)
                    lastTargetPkg = pkg
                    lastFgPkg = res.data?.strField("foreground_package") ?: pkg
                    checkpoints.add(
                        LoopCheckpoint(
                            stepNo, "local", taskId, "open_app", res.status, res.verified, res.result,
                            targetPackage = pkg, verificationStage = ver.stage.name, backend = res.executorUsed,
                        ),
                    )
                    if (res.status == BridgeResult.STATUS_SUCCESS) {
                        completed++
                        if (res.verified == true) verified++
                        notesByIndex[idx] = res.result
                    } else {
                        failed++
                        notesByIndex[idx] = res.result
                    }
                }

                is SubIntent.WebSearch -> {
                    val cmd = BridgeCommand(
                        "LUIMAS_V1", taskId, "search_web",
                        buildJsonObject {
                            put("query", item.query)
                            item.browserPackage?.let { put("browser_package", it) }
                        },
                    )
                    bridge.sessionManager.admitCommand(cmd)
                    val (res, ver) = actionExecutor.execute(cmd, BridgeAction.SEARCH_WEB, session, expectedTargetPackage = item.browserPackage)
                    lastFgPkg = res.data?.strField("foreground_package") ?: item.browserPackage
                    lastTargetPkg = lastFgPkg
                    checkpoints.add(
                        LoopCheckpoint(
                            stepNo, "local", taskId, "search_web", res.status, res.verified, res.result,
                            targetPackage = lastTargetPkg, verificationStage = ver.stage.name, backend = res.executorUsed,
                        ),
                    )
                    if (res.status == BridgeResult.STATUS_SUCCESS) {
                        completed++
                        if (res.verified == true) verified++
                        notesByIndex[idx] = res.result
                    } else {
                        failed++
                        notesByIndex[idx] = res.result
                    }
                }

                is SubIntent.SimpleControl -> {
                    bridge.sessionManager.admitCommand(item.command)
                    val (res, ver) = actionExecutor.execute(item.command, item.action, session)
                    lastFgPkg = res.data?.strField("foreground_package")
                    checkpoints.add(
                        LoopCheckpoint(
                            stepNo, "local", item.command.taskId, item.action.wireName, res.status, res.verified, res.result,
                            targetPackage = lastFgPkg, verificationStage = ver.stage.name, backend = res.executorUsed,
                        ),
                    )
                    if (res.status == BridgeResult.STATUS_SUCCESS) {
                        completed++
                        if (res.verified == true) verified++
                        notesByIndex[idx] = res.result
                    } else {
                        failed++
                        notesByIndex[idx] = res.result
                    }
                }

                is SubIntent.DeviceInfoQuery, is SubIntent.Unresolved -> Unit
            }
        }

        return SubIntentExecutionSummary(
            notes = notesByIndex.filterNotNull(),
            completed = completed,
            verified = verified,
            failed = failed,
            lastTargetPackage = lastTargetPkg,
            lastForegroundPackage = lastFgPkg,
        )
    }

    private suspend fun executeMultiIntentLocalPlan(
        plan: MultiIntentPlan,
        executionMode: ExecutionMode,
        session: TaskSession,
        parentTaskId: String,
        checkpoints: ArrayList<LoopCheckpoint>,
        runStartMs: Long,
        speakUpdates: Boolean,
    ): AutonomousLoopSnapshot? {
        val exec = executeSupportedSubIntents(plan, executionMode, session, parentTaskId, checkpoints)
        val totalRequested = plan.intents.size
        val finalState = when {
            exec.completed == totalRequested && exec.failed == 0 -> AutonomousLoopState.COMPLETED
            exec.completed > 0 -> AutonomousLoopState.PARTIALLY_COMPLETED
            else -> AutonomousLoopState.FAILED
        }
        val combined = exec.notes.joinToString("\n").ifBlank { "No local sub-intents produced a result" }
        val spoken = exec.notes.joinToString(". ")
        if (finalState == AutonomousLoopState.FAILED) bridge.sessionManager.failActive(combined)
        else bridge.sessionManager.completeActive()
        if (speakUpdates && spoken.isNotBlank()) safeSpeak(spoken)
        val totalMs = System.currentTimeMillis() - runStartMs
        val snap = _snapshot.value.copy(
            state = finalState,
            stepIndex = checkpoints.size,
            lastAction = if (plan.intents.size == 1) checkpoints.lastOrNull()?.action.orEmpty() else "multi_intent(${plan.intents.size})",
            lastResult = combined,
            lastError = if (finalState == AutonomousLoopState.COMPLETED) "" else "Failed=${exec.failed}/$totalRequested subgoals",
            aiCyclesCompleted = 0,
            executionMode = executionMode.name,
            activeProvider = SelectedAiProvider.NONE_LOCAL.wireName,
            selectionReason = "Fully local multi-intent plan (${plan.intents.size} subgoal(s), zero external AI calls)",
            activeTargetPackage = exec.lastTargetPackage,
            finalForegroundPackage = exec.lastForegroundPackage ?: bridge.accessibilityExecutor.foregroundPackage(),
            totalDurationMs = totalMs,
            requestedSubgoals = totalRequested,
            recognizedSubgoals = plan.supportedIntents.size,
            completedSubgoals = exec.completed,
            verifiedSubgoals = exec.verified,
            failedSubgoals = exec.failed,
            unresolvedSubgoals = 0,
            checkpoints = checkpoints.toList(),
            observability = RoutingObservabilitySnapshot(
                selectedProvider = SelectedAiProvider.NONE_LOCAL.wireName,
                selectionReason = "Local multi-intent execution",
                executionBackend = checkpoints.lastOrNull()?.backend.orEmpty(),
                usedAi = false,
                totalDurationMs = totalMs,
                finalForeground = exec.lastForegroundPackage,
                finalStatus = finalState.name,
                verificationStage = if (finalState == AutonomousLoopState.COMPLETED) VerificationStage.TARGET_STATE_ACHIEVED.name else VerificationStage.FAILED.name,
            ),
        )
        _snapshot.value = snap
        return snap
    }

    private suspend fun executeLocalRoutePlan(
        plan: LocalRoutePlan,
        session: TaskSession,
        checkpoints: ArrayList<LoopCheckpoint>,
        runStartMs: Long,
        speakUpdates: Boolean,
    ): AutonomousLoopSnapshot? {
        suspend fun runOne(stepNo: Int, action: BridgeAction, cmd: BridgeCommand, expectedPkg: String? = null): Pair<BridgeResult, VerificationOutcome> {
            bridge.sessionManager.admitCommand(cmd)
            _snapshot.value = _snapshot.value.copy(state = AutonomousLoopState.EXECUTING, stepIndex = stepNo, lastAction = action.wireName)
            val pair = actionExecutor.execute(cmd, action, session, expectedTargetPackage = expectedPkg)
            val (res, ver) = pair
            checkpoints.add(
                LoopCheckpoint(
                    stepNo, "local", cmd.taskId, action.wireName, res.status, res.verified, res.result,
                    targetPackage = res.data?.strField("foreground_package") ?: expectedPkg,
                    verificationStage = ver.stage.name,
                    backend = res.data?.strField("source") ?: res.executorUsed,
                ),
            )
            return pair
        }

        fun finish(ok: Boolean, message: String, targetPkg: String?, fgPkg: String?): AutonomousLoopSnapshot {
            if (ok) bridge.sessionManager.completeActive() else bridge.sessionManager.failActive(message)
            if (speakUpdates && message.isNotBlank()) safeSpeak(message)
            val snap = _snapshot.value.copy(
                state = if (ok) AutonomousLoopState.COMPLETED else AutonomousLoopState.FAILED,
                stepIndex = checkpoints.size,
                lastResult = message,
                lastError = if (ok) "" else message,
                aiCyclesCompleted = 0,
                activeTargetPackage = targetPkg,
                finalForegroundPackage = fgPkg,
                totalDurationMs = System.currentTimeMillis() - runStartMs,
                checkpoints = checkpoints.toList(),
            )
            _snapshot.value = snap
            return snap
        }

        return when (plan) {
            is LocalRoutePlan.DeviceInfo -> {
                val info = actionExecutor.runDeviceInfo(plan.capability)
                checkpoints.add(
                    LoopCheckpoint(
                        1, "local", nextId("info"), plan.capability,
                        if (info.ok) BridgeResult.STATUS_SUCCESS else BridgeResult.STATUS_ERROR,
                        info.ok, info.summary,
                        verificationStage = if (info.ok) VerificationStage.TARGET_STATE_ACHIEVED.name else VerificationStage.FAILED.name,
                        backend = info.source,
                    ),
                )
                val msg = if (info.ok) "${info.summary} [source: ${info.source}]" else info.summary
                finish(info.ok, msg, null, bridge.accessibilityExecutor.foregroundPackage())
            }
            is LocalRoutePlan.OpenApp -> {
                val cmd = BridgeCommand("LUIMAS_V1", nextId("local"), "open_app", buildJsonObject { put("package", plan.packageName) })
                val (res, _) = runOne(1, BridgeAction.OPEN_APP, cmd, plan.packageName)
                finish(res.status == BridgeResult.STATUS_SUCCESS, res.result, plan.packageName, res.data?.strField("foreground_package"))
            }
            is LocalRoutePlan.ChromeSearch -> {
                val cmd = BridgeCommand(
                    "LUIMAS_V1", nextId("local"), "search_web",
                    buildJsonObject {
                        put("query", plan.query)
                        plan.browserPackage?.let { put("browser_package", it) }
                    },
                )
                val (res, _) = runOne(1, BridgeAction.SEARCH_WEB, cmd, plan.browserPackage)
                val ok = res.status == BridgeResult.STATUS_SUCCESS && res.verified == true
                // Only fall back to AI if local intent couldn't verify at all.
                if (res.status != BridgeResult.STATUS_SUCCESS) return null
                finish(ok || res.status == BridgeResult.STATUS_SUCCESS, res.result, res.data?.strField("foreground_package") ?: plan.browserPackage, res.data?.strField("foreground_package"))
            }
            is LocalRoutePlan.Calculate -> {
                val calcPkg = plan.calculatorPackage ?: return null
                val openCmd = BridgeCommand("LUIMAS_V1", nextId("local"), "open_app", buildJsonObject { put("package", calcPkg) })
                val (openRes, _) = runOne(1, BridgeAction.OPEN_APP, openCmd, calcPkg)
                if (openRes.status != BridgeResult.STATUS_SUCCESS) {
                    return finish(false, openRes.result, calcPkg, openRes.data?.strField("foreground_package"))
                }
                val keyCmd = BridgeCommand(
                    "LUIMAS_V1", nextId("local"), "enter_keypad_sequence",
                    buildJsonObject {
                        put("expression", plan.expression)
                        put("clear_first", true)
                        put("press_equals", true)
                    },
                )
                val (keyRes, keyVer) = runOne(2, BridgeAction.ENTER_KEYPAD_SEQUENCE, keyCmd, calcPkg)
                val verified = keyVer.verdict == VerificationVerdict.VERIFIED
                val msg = if (verified) "Calculator verified ${plan.expression} = ${plan.expectedResult}" else keyRes.result
                finish(verified, msg, calcPkg, bridge.accessibilityExecutor.foregroundPackage() ?: calcPkg)
            }
            is LocalRoutePlan.BatterySettingsWithInfo -> {
                val openCmd = BridgeCommand("LUIMAS_V1", nextId("local"), "open_app", buildJsonObject { put("package", plan.settingsPackage) })
                runOne(1, BridgeAction.OPEN_APP, openCmd, plan.settingsPackage)
                val clickCmd = BridgeCommand("LUIMAS_V1", nextId("local"), "scroll_and_click", buildJsonObject { put("target_text", "Battery"); put("direction", "down"); put("max_scrolls", 4) })
                val (clickRes, _) = runOne(2, BridgeAction.SCROLL_AND_CLICK, clickCmd, plan.settingsPackage)
                val finalFg = clickRes.data?.strField("foreground_package") ?: bridge.accessibilityExecutor.foregroundPackage()
                val info = actionExecutor.runDeviceInfo("get_battery_info")
                checkpoints.add(
                    LoopCheckpoint(
                        3, "local", nextId("info"), "get_battery_info",
                        if (info.ok) BridgeResult.STATUS_SUCCESS else BridgeResult.STATUS_ERROR,
                        info.ok, "${info.summary} [source: ${info.source}]",
                        targetPackage = finalFg,
                        verificationStage = if (info.ok) VerificationStage.TARGET_STATE_ACHIEVED.name else VerificationStage.FAILED.name,
                        backend = info.source,
                    ),
                )
                val msg = "${info.summary} (opened ${finalFg ?: plan.settingsPackage}; battery data source: ${info.source}, not screen OCR)"
                finish(info.ok, msg, finalFg ?: plan.settingsPackage, finalFg)
            }
            is LocalRoutePlan.SimpleAction -> {
                val (res, _) = runOne(1, plan.action, plan.command)
                finish(res.status == BridgeResult.STATUS_SUCCESS, res.result, res.data?.strField("foreground_package"), res.data?.strField("foreground_package"))
            }
        }
    }

    private fun nextId(prefix: String): String =
        "${prefix}_${requestCounter.incrementAndGet()}_${UUID.randomUUID().toString().take(4)}"

    private fun kotlinx.serialization.json.JsonObject.strField(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    companion object {
        const val DEFAULT_MAX_CORRECTIONS_PER_STEP = 2
        private const val FreeAiTimeoutDefault = 60_000L

        private val nonRecoverableErrorCodes = setOf(
            "FORBIDDEN_ACTION",
            "PAYLOAD_TOO_LARGE",
        )

        private val captureSummaryActions = setOf(
            BridgeAction.OPEN_APP,
            BridgeAction.CLICK_ELEMENT,
            BridgeAction.SCROLL_AND_CLICK,
            BridgeAction.TAP,
            BridgeAction.ENTER_TEXT,
            BridgeAction.TYPE_TEXT,
            BridgeAction.ENTER_KEYPAD_SEQUENCE,
            BridgeAction.SCROLL,
            BridgeAction.GO_BACK,
            BridgeAction.BACK,
            BridgeAction.SEARCH_WEB,
        )

        private val targetAppActions = setOf(
            BridgeAction.READ_SCREEN,
            BridgeAction.INSPECT_SCREEN,
            BridgeAction.SCROLL,
            BridgeAction.SCROLL_AND_CLICK,
            BridgeAction.CLICK_ELEMENT,
            BridgeAction.TAP,
            BridgeAction.TYPE_TEXT,
            BridgeAction.ENTER_TEXT,
            BridgeAction.ENTER_KEYPAD_SEQUENCE,
            BridgeAction.BACK,
            BridgeAction.GO_BACK,
        )

        fun requiresTargetApp(action: BridgeAction): Boolean = action in targetAppActions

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
            installedAppsHint: String = "",
        ): String = buildString {
            append("LUIMAS_REQ $reqId (parent_task_id=$parentTaskId, request_id=$reqId, step=1/$maxSteps). ")
            append("Goal: $goal. ")
            if (installedAppsHint.isNotBlank()) append(installedAppsHint).append(' ')
            append("Reply with ONLY ONE strict LUIMAS_V1 JSON object.")
            if (minCycles >= 2) append(" Execute at least one verified device action before task_complete.")
            append(' ').append(BridgeActionRegistry.compactPromptCatalog())
        }

        fun buildFollowUpPrompt(
            parentTaskId: String,
            reqId: String,
            step: Int,
            goal: String,
            lastResultJson: String,
            activeTargetPackage: String? = null,
            targetScreenSummary: String? = null,
            isFinalStep: Boolean = false,
        ): String = buildString {
            append("LUIMAS_REQ $reqId (parent_task_id=$parentTaskId, request_id=$reqId, step=$step). ")
            append("Goal: $goal. ")
            if (!activeTargetPackage.isNullOrBlank()) {
                append("Active target app: $activeTargetPackage (restored before device actions). ")
            }
            if (isFinalStep) append("FINAL STEP: verify & call task_complete or task_failed. ")
            append("Previous result: ${lastResultJson.take(700)}. ")
            if (!targetScreenSummary.isNullOrBlank()) {
                append("Target screen:\n${targetScreenSummary.take(1_400)}\n")
            }
            append("Reply with ONLY ONE next LUIMAS_V1 JSON action (exact schema keys only), or task_complete/task_failed.")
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
