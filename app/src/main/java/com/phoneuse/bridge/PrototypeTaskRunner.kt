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

/**
 * Executes ONLY the 6 scoped Phase 6 prototype tasks with strict session gating,
 * ActionVerifier evidence, ErrorRecoveryManager fallback, and emergency stop checks.
 */
class PrototypeTaskRunner(
    private val bridge: ChatGPTCommunicationBridge,
    private val feedbackManager: ResultFeedbackManager,
) {
    suspend fun execute(
        task: PrototypeTask,
        sendToChatGPT: Boolean = false,
        safeFieldWriter: ((String) -> Boolean)? = null,
    ): BridgeResult {
        val taskId = "proto_${task.number}_${System.currentTimeMillis() % 100_000}"
        if (bridge.securityManager.isEmergencyStopped) {
            return BridgeResult.failure(taskId, BridgeResult.STATUS_CANCELLED, "Emergency stop is active", "EMERGENCY_STOPPED")
        }
        val session = bridge.sessionManager.startSession("Prototype ${task.number}: ${task.title}", userAuthorized = true, maxSteps = 8)
        BridgeEventLog.info("PrototypeTask", "Starting ${task.title}", taskId = taskId)

        val result = when (task) {
            PrototypeTask.OPEN_SETTINGS -> runOpenSettings(taskId)
            PrototypeTask.READ_SCREEN -> runReadScreen(taskId)
            PrototypeTask.SCROLL_PAGE -> runScrollPage(taskId)
            PrototypeTask.SAFE_TYPE -> runSafeType(taskId, safeFieldWriter)
            PrototypeTask.RETURN_RESULT -> runReturnResult(taskId, sendToChatGPT)
            PrototypeTask.MULTI_STEP_ROUND_TRIP -> runMultiStep(taskId, sendToChatGPT)
        }

        if (session.isActive) bridge.sessionManager.completeActive()
        BridgeEventLog.info(
            "PrototypeTask",
            "Finished ${task.title}: status=${result.status} verified=${result.verified}",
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
        return executeWithFallback(cmd, BridgeAction.OPEN_APP)
    }

    private suspend fun runReadScreen(taskId: String): BridgeResult {
        val cmd = BridgeCommand(
            protocol = BridgeConstants.PROTOCOL_VERSION,
            taskId = taskId,
            action = BridgeAction.READ_SCREEN.wireName,
            parameters = buildJsonObject { put("max_nodes", 120) },
        )
        val exec = pickAvailableExecutors(BridgeAction.READ_SCREEN)
        for (executor in exec) {
            if (bridge.securityManager.isEmergencyStopped) {
                return BridgeResult.failure(taskId, BridgeResult.STATUS_CANCELLED, "Emergency stopped", "EMERGENCY_STOPPED")
            }
            val state = executor.readScreen(120)
            if (state != null) {
                return BridgeResult.success(
                    taskId = taskId,
                    result = "Read ${state.nodeCount} nodes from ${state.packageName ?: "unknown"} via ${executor.backend.displayName}",
                    executor = executor.backend,
                    verified = true,
                    truncated = state.truncated,
                    data = buildJsonObject {
                        put("package", state.packageName ?: "")
                        put("node_count", state.nodeCount)
                        put("preview", state.compressedText.take(600))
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
        return executeWithFallback(cmd, BridgeAction.SCROLL)
    }

    private suspend fun runSafeType(taskId: String, safeFieldWriter: ((String) -> Boolean)?): BridgeResult {
        val sample = "LUIMAS_SAFE_TEST_${taskId.takeLast(5)}"
        if (safeFieldWriter != null) {
            val ok = safeFieldWriter(sample)
            return if (ok) {
                BridgeResult.success(taskId, "Entered '$sample' into local safe test field", ExecutionBackend.ACCESSIBILITY, verified = true)
            } else {
                BridgeResult.failure(taskId, BridgeResult.STATUS_ERROR, "Safe test field rejected text", "SAFE_FIELD_FAILED")
            }
        }
        val outcome = bridge.accessibilityExecutor.typeText(sample, targetHint = "Safe test field")
        val after = bridge.accessibilityExecutor.readScreen(100)
        val cmd = BridgeCommand(
            protocol = BridgeConstants.PROTOCOL_VERSION,
            taskId = taskId,
            action = BridgeAction.TYPE_TEXT.wireName,
            parameters = buildJsonObject { put("text", sample) },
        )
        val v = ActionVerifier.verify(cmd, BridgeAction.TYPE_TEXT, outcome, null, after)
        return if (outcome.ok && v.verdict == VerificationVerdict.VERIFIED) {
            BridgeResult.success(taskId, v.evidence, outcome.backend, verified = true)
        } else {
            BridgeResult.failure(taskId, BridgeResult.STATUS_ERROR, v.evidence, outcome.errorCode ?: "TYPE_VERIFY_FAILED", outcome.backend)
        }
    }

    private suspend fun runReturnResult(taskId: String, sendToChatGPT: Boolean): BridgeResult {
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
            verified = step1.verified == true && step2.verified == true,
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
