package com.phoneuse.bridge

/**
 * Privacy-safe structured action-level diagnostic record for both local fast-path
 * and AI-driven steps. Never logs bearer tokens, credentials, or raw private text.
 */
data class ActionDiagnosticRecord(
    val sessionId: String,
    val parentTaskId: String,
    val requestId: String,
    val step: Int,
    val executionMode: String,
    val selectedProvider: String,
    val selectionReason: String = "",
    val recognizedIntents: Int = 0,
    val unresolvedIntents: Int = 0,
    val action: String,
    val sanitizedParams: String = "",
    val backend: String = "",
    val targetPackage: String? = null,
    val observedForeground: String? = null,
    val capturePackage: String? = null,
    val semanticNodes: Int = 0,
    val execStatus: String,
    val verificationStage: String = "",
    val progressClass: String = "",
    val progressReason: String = "",
    val recoveryAttempts: Int = 0,
    val budgetLabel: String = "",
    val budgetExtensionReason: String = "",
    val actionDurationMs: Long = 0L,
    val aiResponseDurationMs: Long = 0L,
    val completedSubgoals: Int = 0,
    val failedSubgoals: Int = 0,
    val unresolvedSubgoals: Int = 0,
    val finalStatus: String = "",
) {
    fun formatCompact(): String = buildString {
        append("sess=").append(sessionId)
        append(" pt=").append(parentTaskId)
        append(" req=").append(requestId)
        append(" step=").append(step)
        append(" mode=").append(executionMode)
        append(" provider=").append(selectedProvider)
        if (selectionReason.isNotBlank()) append(" reason=\"").append(selectionReason.take(60)).append('"')
        if (recognizedIntents > 0 || unresolvedIntents > 0) {
            append(" intents=").append(recognizedIntents).append("/unres=").append(unresolvedIntents)
        }
        append(" action=").append(action)
        if (sanitizedParams.isNotBlank()) append(" params=").append(sanitizedParams.take(100))
        if (backend.isNotBlank()) append(" backend=").append(backend)
        if (!targetPackage.isNullOrBlank() || !observedForeground.isNullOrBlank()) {
            append(" pkg=").append(targetPackage ?: "-").append("->").append(observedForeground ?: "-")
        }
        if (!capturePackage.isNullOrBlank() || semanticNodes > 0) {
            append(" cap=").append(capturePackage ?: "-").append("(sem=").append(semanticNodes).append(')')
        }
        append(" status=").append(execStatus)
        if (verificationStage.isNotBlank()) append(" verify=").append(verificationStage)
        if (progressClass.isNotBlank()) append(" prog=").append(progressClass)
        if (progressReason.isNotBlank()) append('(').append(progressReason.take(48)).append(')')
        if (recoveryAttempts > 0) append(" rec=").append(recoveryAttempts)
        if (budgetLabel.isNotBlank()) append(" budget=").append(budgetLabel)
        if (budgetExtensionReason.isNotBlank()) append(" ext=").append(budgetExtensionReason)
        append(" actMs=").append(actionDurationMs)
        if (aiResponseDurationMs > 0) append(" aiMs=").append(aiResponseDurationMs)
        if (completedSubgoals > 0 || failedSubgoals > 0 || unresolvedSubgoals > 0) {
            append(" sub(ok=").append(completedSubgoals)
                .append(",fail=").append(failedSubgoals)
                .append(",unres=").append(unresolvedSubgoals).append(')')
        }
        if (finalStatus.isNotBlank()) append(" final=").append(finalStatus)
    }

    fun emit() {
        BridgeEventLog.info("ActionDiag", BridgeEventLog.redact(formatCompact()), taskId = requestId)
    }
}

/**
 * Classifies genuine UI/task progress while ignoring clock ticks, status bar churn,
 * and irrelevant animations.
 */
enum class ProgressKind {
    FOREGROUND_CHANGED,
    SEMANTIC_CONTENT_CHANGED,
    SEARCH_RESULTS_APPEARED,
    SCROLL_CHANGED,
    INPUT_VERIFIED,
    SUBGOAL_COMPLETED,
    NO_PROGRESS_SAME_SCREEN,
    NO_PROGRESS_FAILED,
}

data class ProgressAssessment(
    val madeProgress: Boolean,
    val kind: ProgressKind,
    val reason: String,
    val semanticHash: Int,
)

object ProgressClassifier {
    private val clockLikeRegex = Regex("""\b\d{1,2}:\d{2}(?:\s?[ap]m)?\b""", RegexOption.IGNORE_CASE)
    private val batteryPctRegex = Regex("""\b\d{1,3}%""")

    /** Computes a clock/status-bar-invariant semantic fingerprint of visible target screen lines. */
    fun semanticFingerprint(screenPreview: String?): Int {
        if (screenPreview.isNullOrBlank()) return 0
        val normalized = screenPreview.lineSequence()
            .drop(1) // drop header line with volatile raw/vis counts
            .map { line ->
                clockLikeRegex.replace(line, "<TIME>").let { batteryPctRegex.replace(it, "<PCT>") }.trim()
            }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        return normalized.hashCode()
    }

    fun assess(
        action: BridgeAction,
        execStatus: String,
        verified: Boolean,
        beforePackage: String?,
        afterPackage: String?,
        beforeSemanticHash: Int,
        afterSemanticHash: Int,
        afterScreenPreview: String?,
    ): ProgressAssessment {
        if (execStatus != BridgeResult.STATUS_SUCCESS) {
            return ProgressAssessment(false, ProgressKind.NO_PROGRESS_FAILED, "Action status=$execStatus", afterSemanticHash)
        }
        if (!afterPackage.isNullOrBlank() && afterPackage != beforePackage) {
            return ProgressAssessment(true, ProgressKind.FOREGROUND_CHANGED, "$beforePackage -> $afterPackage", afterSemanticHash)
        }
        if ((action == BridgeAction.ENTER_TEXT || action == BridgeAction.TYPE_TEXT) && verified) {
            val hasResults = !afterScreenPreview.isNullOrBlank() && afterScreenPreview.lines().size >= 3
            return if (hasResults && afterSemanticHash != beforeSemanticHash) {
                ProgressAssessment(true, ProgressKind.SEARCH_RESULTS_APPEARED, "Verified text entry updated screen results", afterSemanticHash)
            } else {
                ProgressAssessment(true, ProgressKind.INPUT_VERIFIED, "Verified input text updated", afterSemanticHash)
            }
        }
        if (afterSemanticHash != 0 && afterSemanticHash != beforeSemanticHash) {
            return if (action == BridgeAction.SCROLL || action == BridgeAction.SCROLL_AND_CLICK) {
                ProgressAssessment(true, ProgressKind.SCROLL_CHANGED, "Semantic content shifted after scroll", afterSemanticHash)
            } else {
                ProgressAssessment(true, ProgressKind.SEMANTIC_CONTENT_CHANGED, "Semantic screen changed", afterSemanticHash)
            }
        }
        if (verified && action !in setOf(BridgeAction.READ_SCREEN, BridgeAction.INSPECT_SCREEN, BridgeAction.WAIT)) {
            return ProgressAssessment(true, ProgressKind.SUBGOAL_COMPLETED, "Verified ${action.wireName}", afterSemanticHash)
        }
        return ProgressAssessment(false, ProgressKind.NO_PROGRESS_SAME_SCREEN, "Semantic screen unchanged after ${action.wireName}", afterSemanticHash)
    }
}
