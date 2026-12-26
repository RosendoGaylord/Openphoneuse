package com.phoneuse.bridge

import java.util.Locale

enum class ExecutionMode(val label: String, val description: String) {
    LOCAL_ONLY("Local Only", "Deterministic native APIs, Accessibility, and allowlisted Shizuku only — zero external AI"),
    ORIGINAL_LUIMAS("Original Luimas", "Use the untouched original Luimas Home Screen voice/chat system"),
    CHATGPT_BRIDGE("ChatGPT Bridge", "Always use the official ChatGPT Android app (never silently switch)"),
    FREEAI_BACKGROUND("FreeAi Background", "Use optional Termux FreeAi loopback worker (never silently switch)"),
    INTELLIGENT_AUTO("Intelligent Auto", "Local first -> healthy FreeAi (if enabled & non-sensitive) -> ChatGPT Bridge fallback"),
}

enum class SelectedAiProvider(val wireName: String) {
    NONE_LOCAL("local_deterministic"),
    ORIGINAL_LUIMAS("original_luimas"),
    CHATGPT_BRIDGE("chatgpt_bridge"),
    FREEAI_BACKGROUND("freeai_background"),
}

data class ProviderHealthState(
    val enabled: Boolean,
    val ready: Boolean,
    val recentFailures: Int = 0,
    val openUntilMs: Long = 0L,
) {
    fun isCircuitOpen(nowMs: Long): Boolean = openUntilMs > nowMs
}

data class RouteDecision(
    val provider: SelectedAiProvider,
    val fallbackProvider: SelectedAiProvider? = null,
    val reason: String,
    val allowFallback: Boolean = false,
)

data class RoutingObservabilitySnapshot(
    val selectedProvider: String = SelectedAiProvider.NONE_LOCAL.wireName,
    val selectionReason: String = "",
    val executionBackend: String = "",
    val usedAi: Boolean = false,
    val aiCycles: Int = 0,
    val corrections: Int = 0,
    val fallbacks: Int = 0,
    val promptInsertMs: Long = 0L,
    val aiResponseMs: Long = 0L,
    val appLaunchMs: Long = 0L,
    val shellExecMs: Long = 0L,
    val screenCaptureMs: Long = 0L,
    val verificationMs: Long = 0L,
    val totalDurationMs: Long = 0L,
    val finalForeground: String? = null,
    val finalStatus: String = "IDLE",
    val verificationStage: String = "",
)

/**
 * Phase 3.1 Intelligent AI Provider Router with per-provider circuit breakers,
 * strict privacy-sensitive task guards, explicit-mode isolation, and bounded fallback.
 *
 * Guarantees:
 * - Explicit modes (`CHATGPT_BRIDGE`, `FREEAI_BACKGROUND`, `LOCAL_ONLY`, `ORIGINAL_LUIMAS`)
 *   NEVER silently switch to a different AI provider.
 * - `INTELLIGENT_AUTO` prefers deterministic local execution first, then FreeAi when enabled,
 *   acknowledged, healthy, and NOT privacy-sensitive, with ChatGPT Bridge as bounded fallback.
 * - Switching providers never replays previously executed actions (handled via checkpoints).
 */
class AiProviderRouter(
    private val failureThreshold: Int = 3,
    private val cooldownMs: Long = 30_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val failures = mutableMapOf<SelectedAiProvider, Int>()
    private val openUntil = mutableMapOf<SelectedAiProvider, Long>()

    fun recordSuccess(provider: SelectedAiProvider) {
        failures[provider] = 0
        openUntil.remove(provider)
    }

    fun recordFailure(provider: SelectedAiProvider) {
        val count = (failures[provider] ?: 0) + 1
        failures[provider] = count
        if (count >= failureThreshold) {
            openUntil[provider] = clockMs() + cooldownMs
        }
    }

    fun healthFor(provider: SelectedAiProvider, enabled: Boolean, ready: Boolean): ProviderHealthState =
        ProviderHealthState(
            enabled = enabled,
            ready = ready,
            recentFailures = failures[provider] ?: 0,
            openUntilMs = openUntil[provider] ?: 0L,
        )

    fun decide(
        mode: ExecutionMode,
        goal: String,
        isDeterministicLocal: Boolean,
        freeAiHealth: ProviderHealthState,
        chatGptHealth: ProviderHealthState,
        allowFallbackToChatGpt: Boolean,
        privacySensitiveGoal: Boolean = isPrivacySensitiveGoal(goal),
    ): RouteDecision {
        val now = clockMs()
        if (mode == ExecutionMode.ORIGINAL_LUIMAS) {
            return RouteDecision(
                provider = SelectedAiProvider.ORIGINAL_LUIMAS,
                reason = "Explicitly routed to Original Luimas system (unchanged)",
                allowFallback = false,
            )
        }
        if (mode == ExecutionMode.LOCAL_ONLY) {
            return RouteDecision(
                provider = SelectedAiProvider.NONE_LOCAL,
                reason = if (isDeterministicLocal) "Local deterministic fast-path" else "LOCAL_ONLY mode blocks external AI escalation",
                allowFallback = false,
            )
        }
        if (mode == ExecutionMode.CHATGPT_BRIDGE) {
            return RouteDecision(
                provider = SelectedAiProvider.CHATGPT_BRIDGE,
                reason = "Explicitly selected ChatGPT Bridge (no silent switching)",
                allowFallback = false,
            )
        }
        if (mode == ExecutionMode.FREEAI_BACKGROUND) {
            return RouteDecision(
                provider = SelectedAiProvider.FREEAI_BACKGROUND,
                reason = "Explicitly selected FreeAi Background (no silent switching)",
                allowFallback = false,
            )
        }

        // INTELLIGENT_AUTO
        if (isDeterministicLocal) {
            return RouteDecision(
                provider = SelectedAiProvider.NONE_LOCAL,
                reason = "Handled deterministically with zero external AI calls",
                allowFallback = false,
            )
        }

        val freeAiUsable = freeAiHealth.enabled && freeAiHealth.ready && !freeAiHealth.isCircuitOpen(now)
        val chatGptUsable = chatGptHealth.enabled && chatGptHealth.ready && !chatGptHealth.isCircuitOpen(now)

        if (privacySensitiveGoal) {
            // Do NOT silently route sensitive tasks to third-party FreeAi.
            return RouteDecision(
                provider = SelectedAiProvider.CHATGPT_BRIDGE,
                reason = "Privacy-sensitive task: refusing automatic escalation to third-party FreeAi",
                allowFallback = false,
            )
        }

        return when {
            freeAiUsable -> RouteDecision(
                provider = SelectedAiProvider.FREEAI_BACKGROUND,
                fallbackProvider = if (allowFallbackToChatGpt && chatGptUsable) SelectedAiProvider.CHATGPT_BRIDGE else null,
                reason = "FreeAi worker healthy and preferred for background execution",
                allowFallback = allowFallbackToChatGpt && chatGptUsable,
            )
            chatGptUsable -> RouteDecision(
                provider = SelectedAiProvider.CHATGPT_BRIDGE,
                reason = if (freeAiHealth.isCircuitOpen(now)) {
                    "FreeAi circuit open; routed to ChatGPT Bridge"
                } else {
                    "FreeAi unavailable/disabled; routed to ChatGPT Bridge"
                },
                allowFallback = false,
            )
            else -> RouteDecision(
                provider = SelectedAiProvider.NONE_LOCAL,
                reason = "No AI provider currently ready (circuit open or unconfigured)",
                allowFallback = false,
            )
        }
    }

    companion object {
        private val sensitiveKeywords = listOf(
            "password", "otp", "pin ", "bank", "upi", "payment", "credit card",
            "debit card", "cvv", "aadhaar", "passport", "private key", "secret",
            "api key", "token", "medical", "tax return",
        )

        fun isPrivacySensitiveGoal(goal: String): Boolean {
            val low = goal.lowercase(Locale.ROOT)
            return sensitiveKeywords.any { low.contains(it) }
        }
    }
}
