package com.phoneuse.agent

import com.phoneuse.risk.RiskCategory

/**
 * Wraps [inner] with an optional **2-step explicit confirmation flow** (Step 1: Yes/No ->
 * Step 2: Final Confirm) for high-stakes categories when opted in via Settings -> Phone control.
 *
 * When a toggle is OFF (default), behavior is identical to [inner] (1-step confirm, and password
 * fields stay user-only). When ON, the AI may execute the action ONLY after the user explicitly
 * approves BOTH prompts in sequence.
 */
class TwoStepUserGate(
    private val inner: UserGate,
    private val twoStepPayments: () -> Boolean = { false },
    private val twoStepDelete: () -> Boolean = { false },
    private val twoStepPasswords: () -> Boolean = { false },
) : UserGate {

    private fun needsTwoStep(category: RiskCategory): Boolean = when (category) {
        RiskCategory.MONEY -> twoStepPayments()
        RiskCategory.DELETE -> twoStepDelete()
        RiskCategory.SECURITY -> twoStepPasswords()
        RiskCategory.SEND, RiskCategory.CHANGE -> false
    }

    override suspend fun confirm(category: RiskCategory, summary: String): Boolean {
        if (!needsTwoStep(category)) return inner.confirm(category, summary)

        val step1Prompt = "Step 1 of 2 — Allow AI to do this?\n\n$summary\n\nChoose Allow (Yes) for final confirmation, or Deny (No) to cancel."
        if (!inner.confirm(category, step1Prompt)) return false

        val step2Prompt = "Step 2 of 2 — FINAL CONFIRMATION\n\n$summary\n\nConfirm again so the AI executes this now."
        return inner.confirm(category, step2Prompt)
    }

    override suspend fun ask(question: String, options: List<String>): String = inner.ask(question, options)

    override suspend fun handToUser(reason: String) = inner.handToUser(reason)
}
