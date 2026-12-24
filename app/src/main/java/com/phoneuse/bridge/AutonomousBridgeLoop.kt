package com.phoneuse.bridge

import android.content.Context
import com.phoneuse.app.ReadAloud
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

enum class AutonomousLoopState {
    IDLE,
    PLANNING,
    AWAITING_CHATGPT,
    VALIDATING,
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
    val checkpoints: List<LoopCheckpoint> = emptyList(),
    val pendingConfirmation: PendingConfirmation? = null,
)

/**
 * Stateful Phase 2 continuous bidirectional communication loop:
 *
 * User command → deterministic fast-path check OR ChatGPT request (unique request_id)
 * → observe correlated non-duplicate LUIMAS_V1 JSON → validate → security/confirmation gate
 * → execute semantically → verify actual state → return redacted result + screen summary to ChatGPT
 * → repeat until task_complete / task_failed / cancellation / max steps / loop detection.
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
     * ChatGPT ↔ Luimas execution.
     */
    suspend fun runGoal(
        userGoal: String,
        forceChatGPTLoop: Boolean = false,
        maxSteps: Int = prefs.maxAutonomousSteps,
        minCyclesExpected: Int = 1,
        speakUpdates: Boolean = prefs.speakProgress,
    ): AutonomousLoopSnapshot {
        cancelRequested = false
        processedResponseFingerprints.clear()
        sentRequestIds.clear()

        val parentTaskId = "pt_${UUID.randomUUID().toString().take(8)}"
        val session = bridge.sessionManager.startSession("Autonomous: ${userGoal.take(60)}", userAuthorized = true, maxSteps = maxSteps)
        val checkpoints = ArrayList<LoopCheckpoint>()
        var cycles = 0

        _snapshot.value = AutonomousLoopSnapshot(
            state = AutonomousLoopState.PLANNING,
            parentTaskId = parentTaskId,
            maxSteps = maxSteps,
            userCommand = userGoal,
        )

        if (!forceChatGPTLoop) {
            tryDeterministicCommand(userGoal)?.let { (action, cmd) ->
                _snapshot.value = _snapshot.value.copy(state = AutonomousLoopState.EXECUTING, lastAction = action.wireName)
                val (res, v) = actionExecutor.execute(cmd, action, session)
                val cp = LoopCheckpoint(1, "local", cmd.taskId, action.wireName, res.status, res.verified, res.result)
                checkpoints.add(cp)
                if (speakUpdates) safeSpeak(res.result)
                bridge.sessionManager.completeActive()
                val done = _snapshot.value.copy(
                    state = if (res.status == BridgeResult.STATUS_SUCCESS) AutonomousLoopState.COMPLETED else AutonomousLoopState.FAILED,
                    stepIndex = 1,
                    lastResult = res.result,
                    lastError = if (res.status == BridgeResult.STATUS_SUCCESS) "" else res.result,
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

            val reqId = nextId("req")
            if (reqId in sentRequestIds) {
                return failLoop(checkpoints, "Duplicate request_id prevented: $reqId")
            }
            sentRequestIds.add(reqId)

            val prompt = if (step == 1) {
                buildInitialPrompt(parentTaskId, reqId, userGoal, maxSteps, minCyclesExpected)
            } else {
                buildFollowUpPrompt(parentTaskId, reqId, step, userGoal, lastResultJson)
            }

            _snapshot.value = _snapshot.value.copy(
                state = AutonomousLoopState.AWAITING_CHATGPT,
                activeRequestId = reqId,
                stepIndex = step,
            )

            // Snapshot baseline BEFORE sending so stale responses are strictly rejected.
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

            // Parse & validate strictly.
            _snapshot.value = _snapshot.value.copy(state = AutonomousLoopState.VALIDATING, aiCyclesCompleted = cycles)
            val parsed = parseFromObservation(obs)
            if (parsed !is CommandParseResult.Success) {
                val reason = when (parsed) {
                    is CommandParseResult.Rejected -> "${parsed.errorCode}: ${parsed.reason}"
                    is CommandParseResult.NotFound -> parsed.reason
                }
                return failLoop(checkpoints, "Step $step invalid LUIMAS_V1 JSON: $reason")
            }

            val cmd = parsed.command.copy(
                parentTaskId = parsed.command.parentTaskId ?: parentTaskId,
                requestId = parsed.command.requestId ?: reqId,
                stepIndex = parsed.command.stepIndex ?: step,
            )
            val action = parsed.action

            // Admit command through TaskSessionManager (duplicate task_id, step cap, loop detection).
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
                val cp = LoopCheckpoint(step, reqId, cmd.taskId, action.wireName, if (action == BridgeAction.TASK_FAILED) "error" else "success", true, summary)
                checkpoints.add(cp)
                bridge.sessionManager.completeActive()
                if (speakUpdates) safeSpeak(summary)
                val finalState = if (action == BridgeAction.TASK_FAILED) AutonomousLoopState.FAILED else AutonomousLoopState.COMPLETED
                val done = _snapshot.value.copy(
                    state = finalState,
                    lastAction = action.wireName,
                    lastResult = summary,
                    aiCyclesCompleted = cycles,
                    checkpoints = checkpoints.toList(),
                )
                _snapshot.value = done
                return done
            }

            // Execute & verify (handling explicit confirmation pauses cleanly).
            _snapshot.value = _snapshot.value.copy(state = AutonomousLoopState.EXECUTING, lastAction = action.wireName)
            var (result, verification) = actionExecutor.execute(cmd, action, session, userConfirmedSensitive = false)

            if (result.status == BridgeResult.STATUS_NEEDS_CONFIRMATION) {
                val deferred = CompletableDeferred<Boolean>()
                confirmDeferred = deferred
                val pending = PendingConfirmation(
                    category = result.result.substringBefore(":").trim(),
                    reason = result.result,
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
                if (action == BridgeAction.REQUEST_CONFIRMATION) {
                    result = BridgeResult.success(cmd.taskId, "User approved confirmation", parentTaskId = parentTaskId, requestId = reqId, stepIndex = step)
                    verification = VerificationOutcome(VerificationVerdict.VERIFIED, "User approved")
                } else {
                    val pair = actionExecutor.execute(cmd, action, session, userConfirmedSensitive = true)
                    result = pair.first
                    verification = pair.second
                }
            }

            _snapshot.value = _snapshot.value.copy(
                state = AutonomousLoopState.RETURNING_RESULT,
                lastResult = result.result,
                aiCyclesCompleted = cycles,
            )
            checkpoints.add(LoopCheckpoint(step, reqId, cmd.taskId, action.wireName, result.status, result.verified, result.result))
            _snapshot.value = _snapshot.value.copy(checkpoints = checkpoints.toList())
            lastResultJson = bridge.securityManager.redactSensitiveScreenText(result.toJson(pretty = false))

            // Brief settle before sending result back to ChatGPT.
            delay(350L)
        }

        bridge.sessionManager.completeActive()
        return failLoop(checkpoints, "Reached max autonomous steps ($maxSteps) without task_complete")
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

    private fun buildInitialPrompt(
        parentTaskId: String,
        reqId: String,
        goal: String,
        maxSteps: Int,
        minCycles: Int,
    ): String {
        val cycleHint = if (minCycles >= 2) " Execute at least one device action before returning task_complete." else ""
        return "LUIMAS_REQ $reqId (parent=$parentTaskId, step=1/$maxSteps). Goal: $goal." +
            " Reply with ONLY ONE strict JSON object (protocol=LUIMAS_V1, task_id, action, parameters)." +
            " Allowed actions: open_app, read_screen, inspect_screen, click_element, enter_text, scroll, go_back, go_home, wait, search_web, speak, request_confirmation, task_complete, task_failed, noop.$cycleHint"
    }

    private fun buildFollowUpPrompt(
        parentTaskId: String,
        reqId: String,
        step: Int,
        goal: String,
        lastResultJson: String,
    ): String {
        return "LUIMAS_REQ $reqId (parent=$parentTaskId, step=$step). Goal: $goal." +
            " Previous result: ${lastResultJson.take(1400)}." +
            " Reply with ONLY ONE next LUIMAS_V1 JSON action (or task_complete/task_failed)."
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
        runCatching { ReadAloud.speak(context, bridge.securityManager.redactSensitiveScreenText(text), prefs.voiceLanguageTag) }
    }

    private fun nextId(prefix: String): String =
        "${prefix}_${requestCounter.incrementAndGet()}_${UUID.randomUUID().toString().take(4)}"
}
