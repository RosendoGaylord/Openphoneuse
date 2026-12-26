package com.phoneuse.bridge

/**
 * Bounded, adaptive step budget for autonomous tasks.
 * Replaces the rigid 8-step ceiling with:
 * - Small initial budget for simple tasks.
 * - Controlled extension (+[extensionStep]) ONLY when meaningful progress is observed.
 * - Hard maximum step cap, overall wall-clock timeout, and consecutive no-progress stop.
 * - Reserved final step for verification / terminal reporting.
 */
class AdaptiveBudget(
    initialSteps: Int = 6,
    val hardMaxSteps: Int = 12,
    val extensionStep: Int = 2,
    val maxNoProgressSteps: Int = 3,
    val overallTimeoutMs: Long = 90_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    val startedAtMs: Long = clockMs()
    var currentLimit: Int = initialSteps.coerceIn(2, hardMaxSteps.coerceIn(2, 20))
        private set
    var stepsUsed: Int = 0
        private set
    var extensionsUsed: Int = 0
        private set
    var consecutiveNoProgress: Int = 0
        private set
    var lastExtensionReason: String = ""
        private set

    fun isTimedOut(): Boolean = (clockMs() - startedAtMs) >= overallTimeoutMs

    fun remainingMs(): Long = (overallTimeoutMs - (clockMs() - startedAtMs)).coerceAtLeast(0L)

    fun isFinalReservedStep(): Boolean = stepsUsed >= currentLimit - 1

    fun canContinue(): Boolean = stepsUsed < currentLimit && !isTimedOut() && consecutiveNoProgress < maxNoProgressSteps

    /**
     * Records one step outcome and extends the budget if nearing the limit with genuine progress.
     * Returns `true` if execution may proceed, `false` if budget/timeout/no-progress stop hit.
     */
    fun recordStep(madeProgress: Boolean, progressReason: String = ""): Boolean {
        stepsUsed++
        if (madeProgress) {
            consecutiveNoProgress = 0
        } else {
            consecutiveNoProgress++
            if (consecutiveNoProgress >= maxNoProgressSteps) return false
        }
        if (isTimedOut()) return false
        if (stepsUsed >= currentLimit - 1 && madeProgress && currentLimit < hardMaxSteps) {
            val added = extensionStep.coerceAtMost(hardMaxSteps - currentLimit)
            currentLimit += added
            extensionsUsed++
            lastExtensionReason = if (progressReason.isNotBlank()) "+$added ($progressReason)" else "+$added (progress observed)"
        }
        return stepsUsed < currentLimit
    }

    fun budgetLabel(): String = "$stepsUsed/$currentLimit(hard=$hardMaxSteps,ext=$extensionsUsed)"

    fun stopReason(): String = when {
        isTimedOut() -> "Overall task timeout (${overallTimeoutMs}ms) reached"
        consecutiveNoProgress >= maxNoProgressSteps -> "Stopped after $consecutiveNoProgress consecutive no-progress steps"
        stepsUsed >= hardMaxSteps -> "Hard max step limit ($hardMaxSteps) reached"
        else -> "Soft step budget ($stepsUsed/$currentLimit, hard=$hardMaxSteps) exhausted without boundary progress"
    }
}
