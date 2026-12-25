package com.phoneuse.bridge

import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class PrototypeTask(val number: Int, val title: String, val description: String) {
    OPEN_SETTINGS(1, "Open Android Settings", "Launch com.android.settings and verify foreground package"),
    READ_SCREEN(2, "Read visible screen", "Capture compressed UI hierarchy (Accessibility or Shizuku fallback)"),
    SCROLL_PAGE(3, "Scroll current page", "Scroll down and verify screen hash delta"),
    SAFE_TYPE(4, "Enter text in safe field", "Insert test text into Luimas's local safe EditText field"),
    RETURN_RESULT(5, "Return result to ChatGPT", "Format LUIMAS_V1 JSON result and copy/insert into ChatGPT"),
    MULTI_STEP_ROUND_TRIP(6, "Controlled multi-step task", "Open Settings → Read → Scroll → Return LUIMAS_V1 result"),
}

enum class Phase2TestTask(val code: String, val title: String, val description: String) {
    A_OPEN_SETTINGS("A", "Open Android Settings", "Launch com.android.settings and verify foreground"),
    B_OPEN_CALCULATOR("B", "Open Calculator", "Resolve installed Calculator app and verify foreground"),
    C_SAFE_LOCAL_TEXT("C", "Enter text in safe field", "Type & verify non-sensitive text in Luimas Safe test field"),
    D_BROWSER_SEARCH("D", "Browser Google search", "Open browser and run harmless query 'Android 16 features'"),
    E_READ_ALOUD("E", "Read screen aloud (TTS)", "Read redacted visible screen summary via existing ReadAloud"),
    F_SCROLL_VERIFY("F", "Scroll & verify movement", "Scroll down and verify structural/text hash change"),
    G_MULTI_CYCLE_AI("G", "Multi-step AI loop (≥2 cycles)", "Run ChatGPT ↔ Luimas loop: open Settings, inspect, complete"),
}

/**
 * Executes scoped prototype tasks (Phase 1 tasks 1–6 and Phase 2 real-world tasks A–G)
 * with strict session gating, accurate [TaskSessionManager] step accounting, [ActionVerifier]
 * evidence, [ErrorRecoveryManager] fallback, and emergency stop checks.
 */
class PrototypeTaskRunner(
    private val bridge: ChatGPTCommunicationBridge,
    private val feedbackManager: ResultFeedbackManager,
    private val actionExecutor: BridgeActionExecutor? = null,
    private val autonomousLoop: AutonomousBridgeLoop? = null,
    private val prefs: BridgePrefs? = null,
) {
    suspend fun executePhase2(
        task: Phase2TestTask,
        safeFieldWriter: ((String) -> Boolean)? = null,
    ): BridgeResult {
        val taskId = "p2_${task.code.lowercase()}_${System.currentTimeMillis() % 100_000}"
        if (bridge.securityManager.isEmergencyStopped) {
            return BridgeResult.failure(taskId, BridgeResult.STATUS_CANCELLED, "Emergency stop is active", "EMERGENCY_STOPPED")
        }
        val exec = actionExecutor ?: return BridgeResult.failure(taskId, BridgeResult.STATUS_ERROR, "BridgeActionExecutor unavailable", "NO_EXECUTOR")
        val session = bridge.sessionManager.startSession("Phase 2 Task ${task.code}: ${task.title}", userAuthorized = true, maxSteps = 8)
        BridgeEventLog.info("Phase2Task", "Starting ${task.code}. ${task.title}", taskId = taskId)

        val result = when (task) {
            Phase2TestTask.A_OPEN_SETTINGS -> {
                val cmd = BridgeCommand("LUIMAS_V1", taskId, "open_app", buildJsonObject { put("package", BridgeConstants.SETTINGS_PACKAGE) })
                admitOrReject(cmd)?.let { return finishFail(taskId, it.reason, it.errorCode) }
                exec.execute(cmd, BridgeAction.OPEN_APP, bridge.sessionManager.current() ?: session).first
            }
            Phase2TestTask.B_OPEN_CALCULATOR -> {
                val pkg = exec.findCalculatorPackage()
                    ?: return finishFail(taskId, "No installed Calculator app found", "CALCULATOR_NOT_FOUND")
                val cmd = BridgeCommand("LUIMAS_V1", taskId, "open_app", buildJsonObject { put("package", pkg) })
                admitOrReject(cmd)?.let { return finishFail(taskId, it.reason, it.errorCode) }
                exec.execute(cmd, BridgeAction.OPEN_APP, bridge.sessionManager.current() ?: session).first
            }
            Phase2TestTask.C_SAFE_LOCAL_TEXT -> {
                val sample = "LUIMAS_SAFE_TEST_${taskId.takeLast(5)}"
                val cmd = BridgeCommand(
                    "LUIMAS_V1",
                    taskId,
                    "enter_text",
                    buildJsonObject {
                        put("text", sample)
                        put("target_hint", "Safe test field")
                    },
                )
                admitOrReject(cmd)?.let { return finishFail(taskId, it.reason, it.errorCode) }
                exec.execute(
                    command = cmd,
                    action = BridgeAction.ENTER_TEXT,
                    session = bridge.sessionManager.current() ?: session,
                    safeFieldCallback = safeFieldWriter,
                ).first
            }
            Phase2TestTask.D_BROWSER_SEARCH -> {
                val cmd = BridgeCommand("LUIMAS_V1", taskId, "search_web", buildJsonObject { put("query", "Android 16 features") })
                admitOrReject(cmd)?.let { return finishFail(taskId, it.reason, it.errorCode) }
                exec.execute(cmd, BridgeAction.SEARCH_WEB, bridge.sessionManager.current() ?: session).first
            }
            Phase2TestTask.E_READ_ALOUD -> {
                val readCmd = BridgeCommand("LUIMAS_V1", "${taskId}_read", "read_screen", buildJsonObject { put("max_nodes", 60) })
                admitOrReject(readCmd)?.let { return finishFail(taskId, it.reason, it.errorCode) }
                val (readRes, _) = exec.execute(readCmd, BridgeAction.READ_SCREEN, bridge.sessionManager.current() ?: session)
                if (readRes.status != BridgeResult.STATUS_SUCCESS) {
                    return finishFail(taskId, "Cannot read aloud: ${readRes.result}", readRes.errorCode ?: "READ_FAILED")
                }
                val preview = readRes.data?.get("screen_preview")?.toString()?.trim('"')?.take(360)
                    ?: readRes.result
                val safeText = bridge.securityManager.redactSensitiveScreenText(preview)
                val speakCmd = BridgeCommand(
                    "LUIMAS_V1",
                    taskId,
                    "speak",
                    buildJsonObject {
                        put("text", safeText.ifBlank { "No visible text found on screen." })
                        put("language", prefs?.voiceLanguageTag ?: "en-IN")
                    },
                )
                admitOrReject(speakCmd)?.let { return finishFail(taskId, it.reason, it.errorCode) }
                exec.execute(speakCmd, BridgeAction.SPEAK, bridge.sessionManager.current() ?: session).first
            }
            Phase2TestTask.F_SCROLL_VERIFY -> runScrollPage(taskId)
            Phase2TestTask.G_MULTI_CYCLE_AI -> {
                val loop = autonomousLoop
                    ?: return finishFail(taskId, "AutonomousBridgeLoop unavailable", "NO_LOOP")
                val snap = loop.runGoal(
                    userGoal = "Open Android Settings, inspect the screen briefly, then call task_complete summarizing what was verified.",
                    forceChatGPTLoop = true,
                    maxSteps = 4,
                    minCyclesExpected = 2,
                    speakUpdates = prefs?.speakProgress ?: true,
                )
                if (snap.state == AutonomousLoopState.COMPLETED && snap.aiCyclesCompleted >= 2) {
                    BridgeResult.success(
                        taskId,
                        "Multi-cycle task PASS (${snap.aiCyclesCompleted} AI cycles, ${snap.correctionAttempts} correction(s)): ${snap.lastResult}",
                        ExecutionBackend.ACCESSIBILITY,
                        verified = true,
                    )
                } else if (snap.state == AutonomousLoopState.COMPLETED) {
                    BridgeResult.success(
                        taskId,
                        "Completed in ${snap.aiCyclesCompleted} cycle(s) (expected ≥2): ${snap.lastResult}",
                        ExecutionBackend.ACCESSIBILITY,
                        verified = false,
                    )
                } else {
                    BridgeResult.failure(
                        taskId,
                        if (snap.state == AutonomousLoopState.CANCELLED) BridgeResult.STATUS_CANCELLED else BridgeResult.STATUS_ERROR,
                        "Loop ended as ${snap.state} after ${snap.aiCyclesCompleted} cycle(s) (${snap.correctionAttempts} correction(s)): ${snap.lastError}",
                        "MULTI_CYCLE_${snap.state.name}",
                    )
                }
            }
        }
        val finalSession = bridge.sessionManager.current()
        if (finalSession?.isActive == true) {
            if (result.status == BridgeResult.STATUS_SUCCESS) {
                bridge.sessionManager.completeActive()
            } else {
                bridge.sessionManager.failActive(result.result)
            }
        }
        BridgeEventLog.info(
            "Phase2Task",
            "Finished ${task.code}: status=${result.status} verified=${result.verified} backend=${result.executorUsed ?: "none"} steps=${finalSession?.stepsExecuted ?: 0}",
            taskId = taskId,
        )
        return result
    }

    private fun admitOrReject(cmd: BridgeCommand): AdmissionResult.Rejected? =
        when (val res = bridge.sessionManager.admitCommand(cmd)) {
            is AdmissionResult.Accepted -> null
            is AdmissionResult.Rejected -> res
        }

    private fun finishFail(taskId: String, message: String, code: String): BridgeResult {
        bridge.sessionManager.failActive(message)
        return BridgeResult.failure(taskId, BridgeResult.STATUS_ERROR, message, code)
    }

    suspend fun execute(
        task: PrototypeTask,
        sendToChatGPT: Boolean = false,
        safeFieldWriter: ((String) -> Boolean)? = null,
    ): BridgeResult {
        val taskId = "proto_${task.number}_${System.currentTimeMillis() % 100_000}"
        if (bridge.securityManager.isEmergencyStopped) {
            return BridgeResult.failure(taskId, BridgeResult.STATUS_CANCELLED, "Emergency stop is active", "EMERGENCY_STOPPED")
        }
        bridge.sessionManager.startSession("Prototype ${task.number}: ${task.title}", userAuthorized = true, maxSteps = 8)
        BridgeEventLog.info("PrototypeTask", "Starting ${task.title}", taskId = taskId)

        val result = when (task) {
            PrototypeTask.OPEN_SETTINGS -> runOpenSettings(taskId)
            PrototypeTask.READ_SCREEN -> runReadScreen(taskId)
            PrototypeTask.SCROLL_PAGE -> runScrollPage(taskId)
            PrototypeTask.SAFE_TYPE -> runSafeType(taskId, safeFieldWriter)
            PrototypeTask.RETURN_RESULT -> runReturnResult(taskId, sendToChatGPT)
            PrototypeTask.MULTI_STEP_ROUND_TRIP -> runMultiStep(taskId, sendToChatGPT)
        }

        val finalSession = bridge.sessionManager.current()
        if (finalSession?.isActive == true) {
            if (result.status == BridgeResult.STATUS_SUCCESS) {
                bridge.sessionManager.completeActive()
            } else {
                bridge.sessionManager.failActive(result.result)
            }
        }
        BridgeEventLog.info(
            "PrototypeTask",
            "Finished ${task.title}: status=${result.status} verified=${result.verified} backend=${result.executorUsed ?: "none"} steps=${finalSession?.stepsExecuted ?: 0}",
            taskId = taskId,
        )
        return result
    }

    private suspend fun runOpenSettings(taskId: String): BridgeResult {
        val cmd = BridgeCommand(
            protocol = BridgeConstants.PROTOCOL_VERSION,
            taskId = taskId,
            action = BridgeAction.OPEN_APP.wireName,
            parameters = buildJsonObject { put("package", BridgeConstants.SETTINGS_PACKAGE) },
        )
        admitOrReject(cmd)?.let { return BridgeResult.failure(taskId, it.status, it.reason, it.errorCode) }
        return executeWithFallback(cmd, BridgeAction.OPEN_APP)
    }

    private suspend fun runReadScreen(taskId: String): BridgeResult {
        val cmd = BridgeCommand(
            protocol = BridgeConstants.PROTOCOL_VERSION,
            taskId = taskId,
            action = BridgeAction.READ_SCREEN.wireName,
            parameters = buildJsonObject { put("max_nodes", 120) },
        )
        admitOrReject(cmd)?.let { return BridgeResult.failure(taskId, it.status, it.reason, it.errorCode) }
        val exec = pickAvailableExecutors(BridgeAction.READ_SCREEN)
        for (executor in exec) {
            if (bridge.securityManager.isEmergencyStopped) {
                return BridgeResult.failure(taskId, BridgeResult.STATUS_CANCELLED, "Emergency stopped", "EMERGENCY_STOPPED")
            }
            val state = executor.readScreen(120)
            if (state != null) {
                val safePreview = bridge.securityManager.redactSensitiveScreenText(state.compressedText.take(600))
                return BridgeResult.success(
                    taskId = taskId,
                    result = "Read ${state.nodeCount} nodes from ${state.packageName ?: "unknown"} via ${executor.backend.displayName}",
                    executor = executor.backend,
                    verified = state.nodeCount > 0 || state.screenshotBytes != null,
                    truncated = state.truncated,
                    data = buildJsonObject {
                        put("package", state.packageName ?: "")
                        put("node_count", state.nodeCount)
                        put("preview", safePreview)
                    },
                )
            }
        }
        return BridgeResult.failure(taskId, BridgeResult.STATUS_ERROR, "No executor could read the screen", "READ_FAILED")
    }

    private suspend fun runScrollPage(taskId: String): BridgeResult {
        val cmd = BridgeCommand(
            protocol = BridgeConstants.PROTOCOL_VERSION,
            taskId = taskId,
            action = BridgeAction.SCROLL.wireName,
            parameters = buildJsonObject { put("direction", "down") },
        )
        admitOrReject(cmd)?.let { return BridgeResult.failure(taskId, it.status, it.reason, it.errorCode) }
        return executeWithFallback(cmd, BridgeAction.SCROLL)
    }

    private suspend fun runSafeType(taskId: String, safeFieldWriter: ((String) -> Boolean)?): BridgeResult {
        val sample = "LUIMAS_SAFE_TEST_${taskId.takeLast(5)}"
        val cmd = BridgeCommand(
            protocol = BridgeConstants.PROTOCOL_VERSION,
            taskId = taskId,
            action = BridgeAction.TYPE_TEXT.wireName,
            parameters = buildJsonObject {
                put("text", sample)
                put("target_hint", "Safe test field")
            },
        )
        admitOrReject(cmd)?.let { return BridgeResult.failure(taskId, it.status, it.reason, it.errorCode) }

        val ownAttempt = bridge.accessibilityExecutor.typeAndVerifyOwnSafeField(sample, targetLabel = "Safe test field")
        if (ownAttempt.ok) {
            return BridgeResult.success(taskId, ownAttempt.message, ownAttempt.backend, verified = true)
        }
        if (safeFieldWriter != null) {
            val ok = safeFieldWriter(sample)
            return if (ok) {
                BridgeResult.success(
                    taskId,
                    "In-process safe field callback wrote ${sample.length} chars (Accessibility path unavailable: ${ownAttempt.errorCode ?: ownAttempt.message})",
                    ExecutionBackend.NONE,
                    verified = false,
                )
            } else {
                BridgeResult.failure(taskId, BridgeResult.STATUS_ERROR, "Safe test field rejected text", "SAFE_FIELD_FAILED")
            }
        }
        return BridgeResult.failure(taskId, BridgeResult.STATUS_ERROR, ownAttempt.message, ownAttempt.errorCode ?: "TYPE_VERIFY_FAILED", ownAttempt.backend)
    }

    private suspend fun runReturnResult(taskId: String, sendToChatGPT: Boolean): BridgeResult {
        val cmd = BridgeCommand(
            protocol = BridgeConstants.PROTOCOL_VERSION,
            taskId = taskId,
            action = BridgeAction.NOOP.wireName,
            parameters = buildJsonObject { put("reason", "feedback_delivery") },
        )
        admitOrReject(cmd)?.let { return BridgeResult.failure(taskId, it.status, it.reason, it.errorCode) }
        val payloadResult = BridgeResult.success(
            taskId = taskId,
            result = "Luimas prototype feedback test OK",
            executor = ExecutionBackend.ACCESSIBILITY,
            verified = true,
        )
        val delivery = feedbackManager.deliverResult(payloadResult, bridge, sendToChatGPT = sendToChatGPT, autoSubmit = false)
        return if (delivery.deliveredToChatGPT || delivery.copiedToClipboard) {
            BridgeResult.success(taskId, delivery.message, ExecutionBackend.ACCESSIBILITY, verified = delivery.deliveredToChatGPT)
        } else {
            BridgeResult.failure(taskId, BridgeResult.STATUS_ERROR, delivery.message, "FEEDBACK_FAILED")
        }
    }

    private suspend fun runMultiStep(taskId: String, sendToChatGPT: Boolean): BridgeResult {
        val step1 = runOpenSettings("${taskId}_s1")
        if (step1.status != BridgeResult.STATUS_SUCCESS) return step1
        delay(500L)
        if (bridge.securityManager.isEmergencyStopped) {
            return BridgeResult.failure(taskId, BridgeResult.STATUS_CANCELLED, "Stopped after step 1", "EMERGENCY_STOPPED")
        }
        val step2 = runReadScreen("${taskId}_s2")
        if (step2.status != BridgeResult.STATUS_SUCCESS) return step2
        val step3 = runScrollPage("${taskId}_s3")
        val summary = BridgeResult.success(
            taskId = taskId,
            result = "Multi-step complete: Settings=${step1.status}, Read=${step2.status}, Scroll=${step3.status}",
            executor = ExecutionBackend.ACCESSIBILITY,
            verified = step1.verified == true && step2.verified == true && step3.verified == true,
            data = buildJsonObject {
                put("step1_open", step1.status)
                put("step2_read", step2.status)
                put("step3_scroll", step3.status)
            },
        )
        val delivery = feedbackManager.deliverResult(summary, bridge, sendToChatGPT = sendToChatGPT, autoSubmit = false)
        return summary.copy(result = "${summary.result} | Feedback: ${delivery.message}")
    }

    private suspend fun executeWithFallback(cmd: BridgeCommand, action: BridgeAction): BridgeResult {
        val available = pickAvailableExecutors(action)
        if (available.isEmpty()) {
            return BridgeResult.failure(cmd.taskId, BridgeResult.STATUS_ERROR, "No execution backend available (enable Accessibility or Shizuku)", "NO_BACKEND")
        }
        val availableSet = available.map { it.backend }.toSet()
        var currentExecutor = available.first()
        var attempt = 0

        while (true) {
            if (bridge.securityManager.isEmergencyStopped) {
                return BridgeResult.failure(cmd.taskId, BridgeResult.STATUS_CANCELLED, "Emergency stop active", "EMERGENCY_STOPPED")
            }
            val before = currentExecutor.readScreen(100)
            val outcome = when (action) {
                BridgeAction.OPEN_APP -> {
                    val pkg = cmd.parameters["package"]?.toString()?.trim('"').orEmpty()
                    currentExecutor.openApp(pkg)
                }
                BridgeAction.SCROLL -> {
                    val dir = cmd.parameters["direction"]?.toString()?.trim('"') ?: "down"
                    currentExecutor.scroll(dir)
                }
                else -> BridgeActionOutcome(false, currentExecutor.backend, "Unsupported action", "UNSUPPORTED")
            }
            val after = currentExecutor.readScreen(100)
            val verification = ActionVerifier.verify(cmd, action, outcome, before, after)

            if (outcome.ok && verification.verdict != VerificationVerdict.FAILED) {
                return BridgeResult.success(
                    taskId = cmd.taskId,
                    result = verification.evidence,
                    executor = currentExecutor.backend,
                    verified = verification.verdict == VerificationVerdict.VERIFIED,
                )
            }

            when (val decision = bridge.errorRecoveryManager.decide(action, currentExecutor.backend, availableSet, attempt, outcome)) {
                is RecoveryDecision.RetrySame -> {
                    attempt++
                    delay(decision.delayMs)
                }
                is RecoveryDecision.FallbackTo -> {
                    currentExecutor = available.first { it.backend == decision.nextBackend }
                    attempt = 0
                    BridgeEventLog.warn("PrototypeTask", decision.reason, taskId = cmd.taskId, backend = currentExecutor.backend)
                }
                is RecoveryDecision.Stop -> {
                    return BridgeResult.failure(cmd.taskId, BridgeResult.STATUS_ERROR, decision.reason, decision.errorCode, currentExecutor.backend)
                }
            }
        }
    }

    private fun pickAvailableExecutors(action: BridgeAction): List<BridgeExecutor> {
        val list = ArrayList<BridgeExecutor>()
        if (bridge.accessibilityExecutor.isAvailable()) list.add(bridge.accessibilityExecutor)
        if (bridge.shizukuExecutor.isAvailable()) list.add(bridge.shizukuExecutor)
        if (action == BridgeAction.READ_SCREEN && bridge.visionFallbackExecutor.isAvailable()) {
            list.add(bridge.visionFallbackExecutor)
        }
        return list
    }
}
