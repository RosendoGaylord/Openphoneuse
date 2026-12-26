package com.phoneuse.bridge

/**
 * Decides bounded retry, backend fallback, or hard stop on execution failures.
 * Never automatically retries non-idempotent writes (type_text) or sensitive taps.
 *
 * Fallback priority: Accessibility Service -> optional Shizuku -> Vision Fallback (read-only).
 */
class ErrorRecoveryManager(
    private val maxRetries: Int = 2,
    private val baseBackoffMs: Long = 250L,
) {
    private val nonIdempotentActions = setOf(
        BridgeAction.TYPE_TEXT,
        BridgeAction.ENTER_TEXT,
        BridgeAction.TAP,
        BridgeAction.CLICK_ELEMENT,
        BridgeAction.SCROLL_AND_CLICK,
        BridgeAction.ENTER_KEYPAD_SEQUENCE,
        BridgeAction.EXECUTE_BATCH,
    )

    fun decide(
        action: BridgeAction,
        currentBackend: ExecutionBackend,
        availableBackends: Set<ExecutionBackend>,
        attemptIndex: Int,
        outcome: BridgeActionOutcome,
    ): RecoveryDecision {
        // Never blindly retry writes/taps that might duplicate or mis-tap.
        if (action in nonIdempotentActions && !outcome.transientFailure) {
            return RecoveryDecision.Stop(
                reason = "Non-idempotent action '${action.wireName}' failed (${outcome.errorCode ?: "ERROR"}); refusing automatic retry",
                errorCode = outcome.errorCode ?: "ACTION_FAILED",
            )
        }

        // Shizuku disconnect recovers by immediately falling back to Accessibility.
        if (currentBackend == ExecutionBackend.SHIZUKU &&
            outcome.errorCode in disconnectCodes &&
            ExecutionBackend.ACCESSIBILITY in availableBackends
        ) {
            return RecoveryDecision.FallbackTo(
                ExecutionBackend.ACCESSIBILITY,
                "Shizuku disconnected; falling back to Accessibility Service",
            )
        }

        // Bounded retry on transient failures for idempotent actions.
        if (outcome.transientFailure && attemptIndex < maxRetries && action !in nonIdempotentActions) {
            val delay = baseBackoffMs * (1L shl attemptIndex.coerceAtMost(3))
            return RecoveryDecision.RetrySame(
                delayMs = delay,
                reason = "Transient failure (${outcome.errorCode ?: "TIMEOUT"}); retry ${attemptIndex + 1}/$maxRetries after ${delay}ms",
            )
        }

        // Backend fallback chain.
        val next = nextFallback(action, currentBackend, availableBackends)
        if (next != null) {
            return RecoveryDecision.FallbackTo(
                next,
                "${currentBackend.displayName} failed (${outcome.errorCode ?: "ERROR"}); falling back to ${next.displayName}",
            )
        }

        return RecoveryDecision.Stop(
            reason = "All eligible backends failed for '${action.wireName}': ${outcome.message}",
            errorCode = outcome.errorCode ?: "EXECUTION_FAILED",
        )
    }

    private fun nextFallback(
        action: BridgeAction,
        current: ExecutionBackend,
        available: Set<ExecutionBackend>,
    ): ExecutionBackend? {
        // Vision fallback is strictly read-only here (never blind autonomous taps without user review).
        val order = when (action) {
            BridgeAction.READ_SCREEN, BridgeAction.INSPECT_SCREEN -> listOf(
                ExecutionBackend.ACCESSIBILITY,
                ExecutionBackend.SHIZUKU,
                ExecutionBackend.VISION_FALLBACK,
            )
            BridgeAction.OPEN_APP, BridgeAction.SCROLL,
            BridgeAction.BACK, BridgeAction.GO_BACK,
            BridgeAction.HOME, BridgeAction.GO_HOME,
            -> listOf(
                ExecutionBackend.ACCESSIBILITY,
                ExecutionBackend.SHIZUKU,
            )
            BridgeAction.TAP, BridgeAction.CLICK_ELEMENT -> listOf(ExecutionBackend.ACCESSIBILITY)
            else -> emptyList()
        }
        val idx = order.indexOf(current)
        if (idx < 0) return order.firstOrNull { it in available && it != current }
        for (candidateIndex in (idx + 1) until order.size) {
            val candidate = order[candidateIndex]
            if (candidate in available) return candidate
        }
        return null
    }

    private companion object {
        val disconnectCodes = setOf("SHIZUKU_DISCONNECTED", "SHIZUKU_UNAVAILABLE", "SHIZUKU_DEAD_BINDER", "SHIZUKU_NO_PERMISSION")
    }
}
