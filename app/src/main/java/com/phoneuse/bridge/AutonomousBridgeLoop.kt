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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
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
        val runStartMs = MonotonicClock.nowMs()
        cancelRequested = false
        processedResponseFingerprints.clear()
        sentRequestIds.clear()
        activeFreeAiRequestId = null

        val parentTaskId = "pt_${UUID.randomUUID().toString().take(8)}"
        val effectiveLang = LanguagePolicy.resolveEffectiveLanguage(userGoal, prefs.voiceLanguageTag)
        val langDirective = LanguagePolicy.buildPromptDirective(effectiveLang)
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
            clockMs = { MonotonicClock.nowMs() },
        )
        val session = bridge.sessionManager.startSession("Autonomous: ${userGoal.take(60)}", userAuthorized = true, maxSteps = hardMax)
        val checkpoints = ArrayList<LoopCheckpoint>()
        val targetTracker = TargetNavigationTracker()
        var goalLedger = GoalLedger()
        var cycles = 0
        var totalCorrections = 0
        var freeAiReqs = 0
        var chatGptReqs = 0
        var fallbackCount = 0
        var lastFallbackReason = ""
        var totalAiResponseMs = 0L
        var lastTurnAiMs = 0L
        var lastProgressWasVerified = false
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

        // Always build a goal ledger (even when skipping local fast-path) so AI `task_complete`
        // is verified against required subgoals rather than accepted blindly!
        val plannedForLedger = MultiIntentPlanner.plan(
            rawGoal = userGoal,
            resolveCalculator = { actionExecutor.findCalculatorPackage() },
            resolveChrome = { actionExecutor.findChromePackage() },
            nextId = { nextId("local") },
            resolveApp = { label -> (appResolver.resolve(label) as? AppResolveResult.Exact)?.app?.packageName },
        )
        goalLedger = GoalLedger.fromPlan(
            plannedForLedger,
            speakRequested = speakUpdates && looksLikeSpokenAnswerRequest(userGoal),
        )

        if (!skipLocalFastPath) {
            val multiPlan = plannedForLedger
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
                    effectiveLang = effectiveLang,
                    ledger = goalLedger,
                )?.let { return it }
            } else if (multiPlan.hasPartialLocal) {
                // Execute supported local intents ONCE; never repeat them when escalating unresolved clauses to AI.
                val partialExec = executeSupportedSubIntents(
                    plan = multiPlan,
                    executionMode = executionMode,
                    session = session,
                    parentTaskId = parentTaskId,
                    checkpoints = checkpoints,
                    ledger = goalLedger,
                )
                completedLocalNotes = partialExec.notes
                localCompletedCount = partialExec.completed
                localVerifiedCount = partialExec.verified
                localFailedCount = partialExec.failed
                activeTargetPackage = partialExec.lastTargetPackage
                if (activeTargetPackage != null) {
                    targetTracker.setExplicitTarget(activeTargetPackage, triggerAction = "local_partial")
                }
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
                    when (finalState) {
                        AutonomousLoopState.COMPLETED -> bridge.sessionManager.completeActive()
                        AutonomousLoopState.PARTIALLY_COMPLETED -> bridge.sessionManager.partialActive(summary)
                        else -> bridge.sessionManager.failActive(summary)
                    }
                    if (speakUpdates && summary.isNotBlank()) safeSpeak(summary, effectiveLang)
                    val done = _snapshot.value.copy(
                        state = finalState,
                        stepIndex = checkpoints.size,
                        lastResult = summary,
                        lastError = if (finalState == AutonomousLoopState.FAILED) summary else "Unresolved subgoals: $unresolvedSubgoalCount",
                        activeProvider = SelectedAiProvider.NONE_LOCAL.wireName,
                        selectionReason = "Mixed local/unresolved command in LOCAL_ONLY mode (zero external AI calls)",
                        activeTargetPackage = activeTargetPackage,
                        finalForegroundPackage = partialExec.lastForegroundPackage,
                        totalDurationMs = (MonotonicClock.nowMs() - runStartMs).coerceAtLeast(0L),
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
            safeSpeak("Starting task with $spokenName.", effectiveLang)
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
                        languageDirective = langDirective,
                    )
                    else -> buildFollowUpPrompt(
                        parentTaskId = parentTaskId,
                        reqId = reqId,
                        step = step,
                        goal = "$effectiveGoalForAi\nLocal verification: ${goalLedger.progressHint()}. Do not repeat verified actions. Inspect saved drafts/notes before creating another.",
                        lastResultJson = lastResultJson,
                        activeTargetPackage = activeTargetPackage,
                        targetScreenSummary = lastTargetScreenSummary,
                        isFinalStep = budget.isFinalReservedStep(),
                        languageDirective = langDirective,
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
                    lastTurnAiMs = turnResult.latencyMs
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
                lastTurnAiMs = reply.latencyMs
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

                    // Treat AI task_complete as a request, never proof: check GoalLedger subgoals!
                    if ((parsed.action == BridgeAction.TASK_COMPLETE || parsed.action == BridgeAction.FINISH) &&
                        !goalLedger.canAcceptTaskComplete() &&
                        goalLedger.unverifiedSubgoals().any { it.status != SubgoalStatus.FAILED } &&
                        !budget.isFinalReservedStep() &&
                        correctionAttempt < maxCorrectionAttemptsPerStep
                    ) {
                        val pendingText = goalLedger.unverifiedSubgoals().joinToString("; ") { "${it.kind} (${it.description})" }
                        correctionAttempt++
                        totalCorrections++
                        pendingCorrection = PendingCorrection(
                            errorCode = "INCOMPLETE_SUBGOALS",
                            reason = "Cannot accept task_complete yet; unverified required subgoal(s): $pendingText. Ledger: ${goalLedger.progressHint()}. Verify existing work before any retry; never recreate a draft or repeat a verified answer. If verification is unavailable, return task_failed with reason.",
                            expectedSchema = BridgeActionRegistry.compactPromptCatalog(),
                        )
                        continue
                    }

                    if (MultiIntentPlanner.forbidsClicks(userGoal) && containsClickAction(parsed.command)) {
                        if (correctionAttempt >= maxCorrectionAttemptsPerStep) {
                            return failLoop(checkpoints, "User prohibited clicks; rejected attempted click action", activeTargetPackage, runStartMs, budget)
                        }
                        correctionAttempt++
                        totalCorrections++
                        pendingCorrection = PendingCorrection(
                            "USER_NO_CLICK_CONSTRAINT", "The user explicitly prohibited clicking. Use scroll only or report a boundary.",
                            BridgeActionRegistry.compactPromptCatalog(),
                        )
                        continue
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

            val action = validatedAction ?: continue
            val parsedCommand = validatedCmd ?: continue
            val cmd = if (action == BridgeAction.SCROLL) {
                val remaining = goalLedger.remainingScrollCount(
                    parsedCommand.parameters.strField("direction"),
                    parsedCommand.parameters.strField("slow") == "true",
                )
                if (remaining == 0) {
                    val stopped = BridgeResult.failure(
                        parsedCommand.taskId, BridgeResult.STATUS_ERROR,
                        "No further scroll required: ${goalLedger.progressHint()}. Report the verified outcome without retrying.",
                        "SCROLL_GOAL_EXHAUSTED", parentTaskId = parentTaskId, requestId = stepReqId, stepIndex = step,
                    )
                    lastResultJson = stopped.toJson(pretty = false)
                    checkpoints.add(LoopCheckpoint(step, stepReqId, parsedCommand.taskId, action.wireName,
                        stopped.status, false, stopped.result, targetPackage = activeTargetPackage))
                    budget.recordStep(madeProgress = false)
                    continue
                }
                val requested = parsedCommand.parameters.intField("amount") ?: 1
                if (remaining != null && requested > remaining) {
                    parsedCommand.copy(parameters = buildJsonObject {
                        parsedCommand.parameters.forEach { (k, v) -> put(k, v) }
                        put("amount", remaining)
                    })
                } else parsedCommand
            } else parsedCommand

            val allowRepeat = action == BridgeAction.ENTER_KEYPAD_SEQUENCE ||
                (action == BridgeAction.SCROLL && lastProgressWasVerified)
            when (val admission = bridge.sessionManager.admitCommand(cmd, screenHash = lastObservedScreenHash, allowIntentionalRepeat = allowRepeat)) {
                is AdmissionResult.Rejected -> {
                    return failLoop(checkpoints, "Step $step rejected (${admission.errorCode}): ${admission.reason}", activeTargetPackage, runStartMs, budget)
                }
                is AdmissionResult.Accepted -> Unit
            }

            // Terminal actions: verify against GoalLedger and restore target app cleanly so phone isn't stranded in ChatGPT.
            if (action.isTerminal) {
                val aiSummary = cmd.parameters.strField("summary")
                    ?: cmd.parameters.strField("reason")
                    ?: action.wireName
                var summary = if (completedLocalNotes.isNotEmpty()) {
                    (completedLocalNotes + aiSummary).joinToString("; ")
                } else aiSummary
                val isAiFailure = action == BridgeAction.TASK_FAILED
                val finalState = if (!goalLedger.isEmpty()) {
                    goalLedger.resolveTerminalState(aiRequestedFailure = isAiFailure)
                } else if (isAiFailure && localCompletedCount > 0) {
                    AutonomousLoopState.PARTIALLY_COMPLETED
                } else if (isAiFailure) {
                    AutonomousLoopState.FAILED
                } else {
                    AutonomousLoopState.COMPLETED
                }
                if (finalState != AutonomousLoopState.COMPLETED && !goalLedger.isEmpty()) {
                    summary = "Verification incomplete: ${goalLedger.verifiedCount}/${goalLedger.snapshot().size} required subgoals verified. " +
                        goalLedger.snapshot().filter { it.scrollRequested > 0 }.joinToString(" ") {
                            "Scroll ${it.scrollVerified}/${it.scrollRequested} verified."
                        } + " $summary"
                }
                val termStage = when (finalState) {
                    AutonomousLoopState.COMPLETED -> VerificationStage.TARGET_STATE_ACHIEVED.name
                    AutonomousLoopState.PARTIALLY_COMPLETED -> VerificationStage.UI_CHANGED.name
                    else -> VerificationStage.FAILED.name
                }
                val cp = LoopCheckpoint(
                    step, stepReqId, cmd.taskId, action.wireName,
                    if (finalState == AutonomousLoopState.COMPLETED) "success" else "error",
                    finalState == AutonomousLoopState.COMPLETED,
                    summary,
                    targetPackage = activeTargetPackage,
                    verificationStage = termStage,
                    backend = "none",
                )
                checkpoints.add(cp)
                // Do not interrupt active speech (e.g., an ongoing screen description) when completing the task!
                if (speakUpdates && !ReadAloud.speaking.value) safeSpeak(summary, effectiveLang)
                val finalFg = maybeRestoreTargetOnExit(targetTracker)
                when (finalState) {
                    AutonomousLoopState.COMPLETED -> bridge.sessionManager.completeActive()
                    AutonomousLoopState.PARTIALLY_COMPLETED -> bridge.sessionManager.partialActive(summary)
                    else -> bridge.sessionManager.failActive(summary)
                }
                val totalMs = (MonotonicClock.nowMs() - runStartMs).coerceAtLeast(0L)
                val totalCompleted = maxOf(goalLedger.verifiedCount, localCompletedCount + if (!isAiFailure && goalLedger.isEmpty()) 1 else 0)
                val totalVerified = maxOf(goalLedger.verifiedCount, localVerifiedCount + if (!isAiFailure && goalLedger.isEmpty()) 1 else 0)
                val totalFailed = maxOf(goalLedger.failedCount, localFailedCount + if (isAiFailure) 1 else 0)
                val finalUnresolved = if (finalState == AutonomousLoopState.COMPLETED) 0 else maxOf(goalLedger.unresolvedCount, unresolvedSubgoalCount)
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
                    verificationStage = termStage,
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
                    unresolvedIntents = finalUnresolved,
                    action = action.wireName,
                    backend = "none",
                    beforeTargetPackage = activeTargetPackage,
                    targetPackage = activeTargetPackage,
                    observedForeground = finalFg,
                    execStatus = cp.status,
                    verificationStage = termStage,
                    budgetLabel = budget.budgetLabel(),
                    budgetExtensionReason = budget.lastExtensionReason,
                    aiResponseDurationMs = lastTurnAiMs,
                    perTurnAiMs = lastTurnAiMs,
                    cumulativeAiMs = totalAiResponseMs,
                    completedSubgoals = totalCompleted,
                    failedSubgoals = totalFailed,
                    unresolvedSubgoals = finalUnresolved,
                    finalStatus = finalState.name,
                ).emit()
                val done = _snapshot.value.copy(
                    state = finalState,
                    lastAction = action.wireName,
                    lastResult = summary,
                    lastError = if (finalState == AutonomousLoopState.COMPLETED) "" else summary,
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
                    requestedSubgoals = maxOf(requestedSubgoalCount, goalLedger.snapshot().size),
                    recognizedSubgoals = recognizedSubgoalCount,
                    completedSubgoals = totalCompleted,
                    verifiedSubgoals = totalVerified,
                    failedSubgoals = totalFailed,
                    unresolvedSubgoals = finalUnresolved,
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

            val previousTargetPackage = activeTargetPackage
            _snapshot.value = _snapshot.value.copy(state = AutonomousLoopState.EXECUTING, lastAction = action.wireName)
            var (execRes, execVer) = actionExecutor.execute(
                cmd, action, session,
                userConfirmedSensitive = false,
                expectedTargetPackage = activeTargetPackage,
                onBatchChildResult = goalLedger::recordAction,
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
                if (speakUpdates) safeSpeak("Confirmation required: ${pending.reason}", effectiveLang)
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
                        onBatchChildResult = goalLedger::recordAction,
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
                BridgeAction.OPEN_SETTINGS -> {
                    if (result.status == BridgeResult.STATUS_SUCCESS && !observedPkg.isNullOrBlank() && observedPkg != BridgeConstants.CHATGPT_PACKAGE) {
                        if (observedPkg == BridgeConstants.SETTINGS_PACKAGE) {
                            targetTracker.setExplicitTarget(observedPkg, triggerAction = action.wireName)
                        } else {
                            // Keep com.android.settings in restoration history when OEM delegates (e.g. com.oplus.battery).
                            targetTracker.setExplicitTarget(BridgeConstants.SETTINGS_PACKAGE, triggerAction = action.wireName)
                            targetTracker.observeTransition(observedPkg, triggerAction = action.wireName, targetLabel = cmd.parameters.strField("destination"), ownPackage = context.packageName)
                        }
                        activeTargetPackage = targetTracker.activeTargetPackage ?: observedPkg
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
                    if (result.status == BridgeResult.STATUS_SUCCESS && result.verified == true) {
                        targetTracker.clearTarget("Home action verified")
                        activeTargetPackage = null
                    }
                }
                else -> Unit
            }

            // Update provider-independent GoalLedger with verified action outcomes.
            goalLedger.recordAction(action, cmd, result, verification)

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
                beforePackage = previousTargetPackage,
                afterPackage = observedPkg ?: activeTargetPackage,
                beforeSemanticHash = lastObservedScreenHash,
                afterSemanticHash = afterSemanticHash,
                afterScreenPreview = lastTargetScreenSummary,
                searchResultsReady = result.data?.strField("search_results_ready") == "true",
            )
            if (afterSemanticHash != 0) lastObservedScreenHash = afterSemanticHash
            val madeProgress = progress.madeProgress
            lastProgressWasVerified = madeProgress && result.verified == true

            // Do not grant budget extensions merely for restoring the same target package after ChatGPT turns.
            val extensionEligible = madeProgress && !(
                progress.kind == ProgressKind.FOREGROUND_CHANGED &&
                    (observedPkg ?: activeTargetPackage) == previousTargetPackage
                )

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
            val actMs = result.data?.longField("action_duration_ms") ?: result.data?.longField("elapsed_ms") ?: 0L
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
                sanitizedParams = diagnosticParameters(cmd, action),
                backend = result.data?.strField("backend_detail") ?: result.executorUsed.orEmpty(),
                targetPackage = activeTargetPackage,
                beforeTargetPackage = previousTargetPackage,
                observedForeground = observedPkg,
                capturePackage = capturedPkg,
                windowId = result.data?.intField("window_id"),
                rawNodes = result.data?.intField("raw_nodes") ?: 0,
                visibleNodes = result.data?.intField("visible_nodes") ?: 0,
                semanticNodes = result.data?.intField("semantic_nodes") ?: 0,
                execStatus = result.status,
                verificationStage = verification.stage.name,
                progressClass = progress.kind.name,
                progressReason = progress.reason,
                recoveryAttempts = correctionAttempt,
                retryReason = pendingCorrection?.errorCode.orEmpty(),
                budgetLabel = budget.budgetLabel(),
                budgetExtensionReason = budget.lastExtensionReason,
                actionDurationMs = actMs,
                gestureMs = result.data?.longField("gesture_ms") ?: 0L,
                stabilizeMs = result.data?.longField("stabilize_ms") ?: 0L,
                verifyMs = result.data?.longField("verify_ms") ?: 0L,
                aiResponseDurationMs = lastTurnAiMs,
                perTurnAiMs = lastTurnAiMs,
                cumulativeAiMs = totalAiResponseMs,
                requestedCount = result.data?.intField("requested_count") ?: 0,
                completedCount = result.data?.intField("verified_count") ?: 0,
                completedSubgoals = maxOf(goalLedger.verifiedCount, localCompletedCount),
                failedSubgoals = maxOf(goalLedger.failedCount, localFailedCount),
                unresolvedSubgoals = maxOf(goalLedger.unresolvedCount, unresolvedSubgoalCount),
            ).emit()
            _snapshot.value = _snapshot.value.copy(checkpoints = checkpoints.toList())
            lastResultJson = bridge.securityManager.redactSensitiveScreenText(result.toJson(pretty = false))

            if (!budget.recordStep(extensionEligible, progress.reason)) {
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
        val totalMs = (MonotonicClock.nowMs() - runStartMs).coerceAtLeast(0L)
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
        val totalMs = (MonotonicClock.nowMs() - runStartMs).coerceAtLeast(0L)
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

    private fun containsClickAction(command: BridgeCommand): Boolean {
        val clickActions = setOf(BridgeAction.CLICK_ELEMENT, BridgeAction.TAP, BridgeAction.SCROLL_AND_CLICK, BridgeAction.ENTER_KEYPAD_SEQUENCE)
        if (command.parsedAction?.let { it in clickActions } == true) return true
        if (command.parsedAction != BridgeAction.EXECUTE_BATCH) return false
        val steps = command.parameters["steps"] as? kotlinx.serialization.json.JsonArray ?: return false
        return steps.any {
            val child = it as? kotlinx.serialization.json.JsonObject
            BridgeAction.fromWire(child?.strField("action").orEmpty())?.let { it in clickActions } == true
        }
    }

    private fun diagnosticParameters(command: BridgeCommand, action: BridgeAction): String =
        when (action) {
            BridgeAction.ENTER_TEXT, BridgeAction.TYPE_TEXT, BridgeAction.SPEAK ->
                "text_chars=${command.parameters.strField("text")?.length ?: 0}"
            BridgeAction.EXECUTE_BATCH -> "steps=${(command.parameters["steps"] as? kotlinx.serialization.json.JsonArray)?.size ?: 0}"
            else -> bridge.securityManager.redactSensitiveScreenText(command.parameters.toString())
        }

    private fun safeSpeak(text: String, lang: String = prefs.voiceLanguageTag) {
        val _ignored = runCatching {
            ReadAloud.speak(context, bridge.securityManager.redactSensitiveScreenText(text), lang)
        }
    }

    private fun looksLikeSpokenAnswerRequest(goal: String): Boolean {
        val low = goal.lowercase(Locale.ROOT)
        return low.contains("tell me") || low.contains("say ") || low.contains("speak") ||
            low.contains("read aloud") || low.contains("what is") || low.contains("what's") ||
            low.contains("how much") || low.contains("which android") || low.contains("বলো") || low.contains("बताओ")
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
        ledger: GoalLedger? = null,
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
                ledger?.markKindVerified(cmd.action, info.summary, info.source)
                notesByIndex[idx] = "${info.summary} [source: ${info.source}]"
            } else {
                failed++
                ledger?.markKindFailed(cmd.action, info.summary, info.source)
                notesByIndex[idx] = "${cmd.action} failed: ${info.summary}"
            }
        }

        // Execute stateful/UI sub-intents sequentially in exact requested order.
        for ((idx, item) in supported.withIndex()) {
            if (item is SubIntent.DeviceInfoQuery) continue
            val stepNo = checkpoints.size + 1
            val startMs = MonotonicClock.nowMs()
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
                            actionDurationMs = (MonotonicClock.nowMs() - startMs).coerceAtLeast(0L),
                        ).emit()
                        completed++
                        verified++
                        ledger?.markKindVerified("calculate:${item.expression}", msg, "local_arithmetic_parser")
                        notesByIndex[idx] = msg
                    } else {
                        val calcPkg = item.calculatorPackage
                        if (calcPkg == null) {
                            failed++
                            ledger?.markKindFailed("calculate:${item.expression}", "Calculator app not found on device")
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
                            ledger?.markKindFailed("calculate:${item.expression}", openRes.result)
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
                        bridge.sessionManager.admitCommand(keyCmd, allowIntentionalRepeat = true)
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
                            ledger?.markKindVerified("calculate:${item.expression}", keyRes.result, keyRes.executorUsed.orEmpty())
                            notesByIndex[idx] = "Calculator verified ${item.expression} = ${item.expectedResult}"
                        } else {
                            failed++
                            ledger?.markKindFailed("calculate:${item.expression}", keyRes.result, keyRes.executorUsed.orEmpty())
                            notesByIndex[idx] = keyRes.result
                        }
                    }
                }

                is SubIntent.OpenSettings -> {
                    val cmd = BridgeCommand("LUIMAS_V1", taskId, "open_settings", buildJsonObject { put("destination", item.destination.key) })
                    bridge.sessionManager.admitCommand(cmd)
                    val out = actionExecutor.openSettingsDestination(item.destination)
                    val fg = out.data["foreground_package"]?.takeIf { it.isNotBlank() } ?: bridge.accessibilityExecutor.foregroundPackage()
                    lastTargetPkg = fg ?: BridgeConstants.SETTINGS_PACKAGE
                    lastFgPkg = fg
                    val stage = if (out.ok) VerificationStage.TARGET_STATE_ACHIEVED.name else VerificationStage.FAILED.name
                    val backendLbl = out.data["source"] ?: out.backend.name.lowercase(Locale.ROOT)
                    checkpoints.add(
                        LoopCheckpoint(
                            stepNo, "local", taskId, "open_settings:${item.destination.key}",
                            if (out.ok) BridgeResult.STATUS_SUCCESS else BridgeResult.STATUS_ERROR,
                            out.ok, out.message,
                            targetPackage = lastTargetPkg,
                            verificationStage = stage,
                            backend = backendLbl,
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
                        backend = backendLbl,
                        targetPackage = lastTargetPkg,
                        observedForeground = fg,
                        capturePackage = out.data["captured_package"],
                        rawNodes = out.data["raw_nodes"]?.toIntOrNull() ?: 0,
                        visibleNodes = out.data["visible_nodes"]?.toIntOrNull() ?: 0,
                        semanticNodes = out.data["semantic_nodes"]?.toIntOrNull() ?: 0,
                        execStatus = if (out.ok) BridgeResult.STATUS_SUCCESS else BridgeResult.STATUS_ERROR,
                        verificationStage = stage,
                        progressClass = if (out.ok) ProgressKind.FOREGROUND_CHANGED.name else ProgressKind.NO_PROGRESS_FAILED.name,
                        actionDurationMs = out.durationMs,
                    ).emit()
                    if (out.ok) {
                        completed++
                        verified++
                        ledger?.markKindVerified("open_settings:${item.destination.key}", out.message, backendLbl)
                        notesByIndex[idx] = out.message
                    } else {
                        failed++
                        ledger?.markKindFailed("open_settings:${item.destination.key}", out.message, backendLbl)
                        notesByIndex[idx] = "Failed to open ${item.destination.label} settings: ${out.message}"
                    }
                }

                is SubIntent.OpenApp -> {
                    val pkg = item.resolvedPackage
                    if (pkg == null) {
                        failed++
                        ledger?.markKindFailed("open_app:${item.appKey}", "Could not resolve installed package")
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
                        ledger?.markKindVerified("open_app:$pkg", res.result, res.executorUsed.orEmpty())
                        notesByIndex[idx] = res.result
                    } else {
                        failed++
                        ledger?.markKindFailed("open_app:$pkg", res.result, res.executorUsed.orEmpty())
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
                        ledger?.markKindVerified("search_web", res.result, res.executorUsed.orEmpty())
                        notesByIndex[idx] = res.result
                    } else {
                        failed++
                        ledger?.markKindFailed("search_web", res.result, res.executorUsed.orEmpty())
                        notesByIndex[idx] = res.result
                    }
                }

                is SubIntent.SimpleControl -> {
                    bridge.sessionManager.admitCommand(item.command, allowIntentionalRepeat = item.action == BridgeAction.SCROLL)
                    val (res, ver) = actionExecutor.execute(item.command, item.action, session, expectedTargetPackage = lastTargetPkg)
                    lastFgPkg = res.data?.strField("foreground_package") ?: lastFgPkg
                    val reqCount = res.data?.strField("requested_count")?.toIntOrNull() ?: 1
                    val verCount = res.data?.strField("verified_count")?.toIntOrNull() ?: 0
                    val fullOk = if (item.action == BridgeAction.SCROLL) {
                        res.status == BridgeResult.STATUS_SUCCESS && verCount == reqCount
                    } else {
                        res.status == BridgeResult.STATUS_SUCCESS && res.verified == true
                    }
                    checkpoints.add(
                        LoopCheckpoint(
                            stepNo, "local", item.command.taskId, item.action.wireName, res.status, res.verified, res.result,
                            targetPackage = lastFgPkg ?: lastTargetPkg, verificationStage = ver.stage.name, backend = res.executorUsed,
                        ),
                    )
                    ActionDiagnosticRecord(
                        sessionId = session.sessionId,
                        parentTaskId = parentTaskId,
                        requestId = item.command.taskId,
                        step = stepNo,
                        executionMode = executionMode.name,
                        selectedProvider = SelectedAiProvider.NONE_LOCAL.wireName,
                        selectionReason = "Local control sub-intent",
                        recognizedIntents = supported.size,
                        unresolvedIntents = plan.unresolvedIntents.size,
                        action = item.action.wireName,
                        backend = res.data?.strField("backend_detail") ?: res.executorUsed.orEmpty(),
                        beforeTargetPackage = lastTargetPkg,
                        targetPackage = lastTargetPkg,
                        observedForeground = lastFgPkg,
                        capturePackage = res.data?.strField("captured_package"),
                        rawNodes = res.data?.intField("raw_nodes") ?: 0,
                        visibleNodes = res.data?.intField("visible_nodes") ?: 0,
                        semanticNodes = res.data?.intField("semantic_nodes") ?: 0,
                        requestedCount = if (item.action == BridgeAction.SCROLL) reqCount else 0,
                        completedCount = if (item.action == BridgeAction.SCROLL) verCount else 0,
                        execStatus = res.status,
                        verificationStage = ver.stage.name,
                        actionDurationMs = res.data?.longField("action_duration_ms") ?: res.data?.longField("elapsed_ms") ?: 0L,
                        gestureMs = res.data?.longField("gesture_ms") ?: 0L,
                        stabilizeMs = res.data?.longField("stabilize_ms") ?: 0L,
                        verifyMs = res.data?.longField("verify_ms") ?: 0L,
                    ).emit()
                    if (fullOk) {
                        completed++
                        verified++
                        ledger?.markKindVerified(item.action.wireName, res.result, res.executorUsed.orEmpty())
                        notesByIndex[idx] = res.result
                    } else if (item.action == BridgeAction.SCROLL && verCount > 0) {
                        completed++
                        ledger?.markKindFailed(item.action.wireName, res.result, res.executorUsed.orEmpty())
                        notesByIndex[idx] = res.result
                    } else {
                        failed++
                        ledger?.markKindFailed(item.action.wireName, res.result, res.executorUsed.orEmpty())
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
        effectiveLang: String = prefs.voiceLanguageTag,
        ledger: GoalLedger? = null,
    ): AutonomousLoopSnapshot? {
        val exec = executeSupportedSubIntents(plan, executionMode, session, parentTaskId, checkpoints, ledger)
        val totalRequested = plan.intents.size
        val finalState = when {
            exec.completed == totalRequested && exec.verified == totalRequested && exec.failed == 0 -> AutonomousLoopState.COMPLETED
            exec.completed > 0 -> AutonomousLoopState.PARTIALLY_COMPLETED
            else -> AutonomousLoopState.FAILED
        }
        val combined = exec.notes.joinToString("\n").ifBlank { "No local sub-intents produced a result" }
        val spoken = exec.notes.joinToString(". ")
        when (finalState) {
            AutonomousLoopState.COMPLETED -> bridge.sessionManager.completeActive()
            AutonomousLoopState.PARTIALLY_COMPLETED -> bridge.sessionManager.partialActive(combined)
            else -> bridge.sessionManager.failActive(combined)
        }
        if (speakUpdates && spoken.isNotBlank() && !ReadAloud.speaking.value) safeSpeak(spoken, effectiveLang)
        val totalMs = (MonotonicClock.nowMs() - runStartMs).coerceAtLeast(0L)
        val snap = _snapshot.value.copy(
            state = finalState,
            stepIndex = checkpoints.size,
            lastAction = if (plan.intents.size == 1) checkpoints.lastOrNull()?.action.orEmpty() else "multi_intent(${plan.intents.size})",
            lastResult = combined,
            lastError = if (finalState == AutonomousLoopState.COMPLETED) "" else "Verified=${exec.verified}/$totalRequested, Failed=${exec.failed}/$totalRequested subgoals",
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

    private fun kotlinx.serialization.json.JsonObject.intField(key: String): Int? =
        (this[key] as? JsonPrimitive)?.let { p -> p.intOrNull ?: p.contentOrNull?.toIntOrNull() }

    private fun kotlinx.serialization.json.JsonObject.longField(key: String): Long? =
        (this[key] as? JsonPrimitive)?.let { p -> p.longOrNull ?: p.contentOrNull?.toLongOrNull() }

    private fun kotlinx.serialization.json.JsonObject.boolField(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.let { p -> p.booleanOrNull ?: p.contentOrNull?.toBooleanStrictOrNull() }

    companion object {
        const val DEFAULT_MAX_CORRECTIONS_PER_STEP = 2
        private const val FreeAiTimeoutDefault = 60_000L

        private val nonRecoverableErrorCodes = setOf(
            "FORBIDDEN_ACTION",
            "PAYLOAD_TOO_LARGE",
        )

        private val captureSummaryActions = setOf(
            BridgeAction.OPEN_APP,
            BridgeAction.OPEN_SETTINGS,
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
            BridgeAction.EXECUTE_BATCH,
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
            languageDirective: String = "",
        ): String = buildString {
            append("LUIMAS_REQ $reqId (parent_task_id=$parentTaskId, request_id=$reqId, step=1/$maxSteps). ")
            append("Goal: $goal. ")
            if (languageDirective.isNotBlank()) append(languageDirective).append(' ')
            if (installedAppsHint.isNotBlank()) append(installedAppsHint).append(' ')
            append("Reply with ONLY ONE strict LUIMAS_V1 JSON object.")
            if (minCycles >= 2) append(" Execute at least one verified device action before task_complete.")
            append(" For multiple editable fields, identify each field explicitly before text entry; verify saved records by inspecting/reopening existing ones, not creating duplicates. Use installed package hints or resolve_installed_app instead of guessing. ")
            append(BridgeActionRegistry.compactPromptCatalog())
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
            languageDirective: String = "",
        ): String = buildString {
            append("LUIMAS_REQ $reqId (parent_task_id=$parentTaskId, request_id=$reqId, step=$step). ")
            append("Goal: $goal. ")
            if (languageDirective.isNotBlank()) append(languageDirective).append(' ')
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
