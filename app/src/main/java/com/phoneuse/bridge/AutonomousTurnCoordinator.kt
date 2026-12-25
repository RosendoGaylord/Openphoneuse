package com.phoneuse.bridge

/**
 * Pure-Kotlin provider-routing & multi-turn dispatch coordinator shared by [AutonomousBridgeLoop]
 * and JVM regression tests (zero Android framework dependencies).
 *
 * Guarantees identical runtime behavior between production and automated tests for:
 * - Explicit mode isolation (`FREEAI_BACKGROUND`, `LOCAL_ONLY`, `ORIGINAL_LUIMAS`, `CHATGPT_BRIDGE`)
 * - `forceChatGPTLoop` interpreted strictly as skip-local-fast-path (never overriding explicit provider)
 * - Bounded fallback in `INTELLIGENT_AUTO` ONLY when explicitly allowed by user settings
 * - Per-provider request counts, selection reasons, and fallback diagnostics
 * - Honest errors when the selected provider is disabled, unconfigured, or unavailable
 */
object AutonomousTurnCoordinator {

    data class RouteResolution(
        val shouldAbort: Boolean = false,
        val abortReason: String = "",
        val abortErrorCode: String = "",
        val skipLocalFastPath: Boolean = false,
        val activeProvider: SelectedAiProvider = SelectedAiProvider.NONE_LOCAL,
        val fallbackProvider: SelectedAiProvider? = null,
        val selectionReason: String = "",
    )

    data class TurnOutcome(
        val result: AiTurnResult,
        val activeProvider: SelectedAiProvider,
        val remainingFallback: SelectedAiProvider?,
        val freeAiDelta: Int,
        val chatGptDelta: Int,
        val fallbackTriggered: Boolean,
        val fallbackReason: String,
        val selectionReason: String,
    )

    fun resolveRoute(
        mode: ExecutionMode,
        goal: String,
        forceSkipLocal: Boolean,
        isDeterministicLocal: Boolean,
        freeAiEnabled: Boolean,
        freeAiPrivacyAck: Boolean,
        freeAiReady: Boolean,
        chatGptReady: Boolean,
        allowFallbackToChatGpt: Boolean,
        router: AiProviderRouter,
    ): RouteResolution {
        if (mode == ExecutionMode.ORIGINAL_LUIMAS) {
            return RouteResolution(
                shouldAbort = true,
                abortErrorCode = "USE_ORIGINAL_LUIMAS_HOME",
                abortReason = "ORIGINAL_LUIMAS mode is active: use the Home Screen chat/voice assistant (bridge loop did not call ChatGPT or FreeAi).",
                activeProvider = SelectedAiProvider.ORIGINAL_LUIMAS,
                selectionReason = "Explicit ORIGINAL_LUIMAS mode",
            )
        }

        val skipLocal = forceSkipLocal && mode != ExecutionMode.LOCAL_ONLY

        val freeAiHealth = router.healthFor(
            SelectedAiProvider.FREEAI_BACKGROUND,
            enabled = freeAiEnabled && freeAiPrivacyAck,
            ready = freeAiReady,
        )
        val chatGptHealth = router.healthFor(
            SelectedAiProvider.CHATGPT_BRIDGE,
            enabled = true,
            ready = chatGptReady,
        )
        val allowFb = mode == ExecutionMode.INTELLIGENT_AUTO && allowFallbackToChatGpt
        val decision = router.decide(
            mode = mode,
            goal = goal,
            isDeterministicLocal = isDeterministicLocal && !skipLocal,
            freeAiHealth = freeAiHealth,
            chatGptHealth = chatGptHealth,
            allowFallbackToChatGpt = allowFb,
        )

        if (decision.provider == SelectedAiProvider.NONE_LOCAL && !(isDeterministicLocal && !skipLocal)) {
            val code = if (mode == ExecutionMode.LOCAL_ONLY) "LOCAL_ONLY_NO_AI" else "NO_AI_PROVIDER_READY"
            return RouteResolution(
                shouldAbort = true,
                abortErrorCode = code,
                abortReason = "$code: ${decision.reason}",
                skipLocalFastPath = skipLocal,
                activeProvider = SelectedAiProvider.NONE_LOCAL,
                selectionReason = decision.reason,
            )
        }

        if (decision.provider == SelectedAiProvider.FREEAI_BACKGROUND && !freeAiReady) {
            val (code, msg) = when {
                !freeAiPrivacyAck -> "FREEAI_PRIVACY_ACK_REQUIRED" to "Acknowledge third-party privacy notice in FreeAi Settings"
                !freeAiEnabled -> "FREEAI_DISABLED" to "Enable FreeAi background provider in FreeAi Settings"
                else -> "FREEAI_NOT_READY" to "FreeAi worker is not configured or ready"
            }
            return RouteResolution(
                shouldAbort = true,
                abortErrorCode = code,
                abortReason = "$code: $msg",
                skipLocalFastPath = skipLocal,
                activeProvider = SelectedAiProvider.FREEAI_BACKGROUND,
                selectionReason = decision.reason,
            )
        }

        return RouteResolution(
            skipLocalFastPath = skipLocal,
            activeProvider = decision.provider,
            fallbackProvider = decision.fallbackProvider.takeIf { decision.allowFallback },
            selectionReason = decision.reason,
        )
    }

    suspend fun dispatchTurnWithFallback(
        initialProvider: SelectedAiProvider,
        fallbackProvider: SelectedAiProvider?,
        initialSelectionReason: String,
        request: AiTurnRequest,
        router: AiProviderRouter,
        freeAiTransport: AutonomousAiTransport,
        chatGptTransport: AutonomousAiTransport,
    ): TurnOutcome {
        var freeAiDelta = 0
        var chatGptDelta = 0
        var active = initialProvider
        var remainingFallback = fallbackProvider
        var reason = initialSelectionReason
        var fellBack = false
        var fallbackReason = ""

        suspend fun invoke(p: SelectedAiProvider): AiTurnResult {
            when (p) {
                SelectedAiProvider.FREEAI_BACKGROUND -> freeAiDelta++
                SelectedAiProvider.CHATGPT_BRIDGE -> chatGptDelta++
                else -> Unit
            }
            return when (p) {
                SelectedAiProvider.FREEAI_BACKGROUND -> freeAiTransport.sendTurn(request)
                SelectedAiProvider.CHATGPT_BRIDGE -> chatGptTransport.sendTurn(request)
                else -> AiTurnResult.Failure(p, "UNSUPPORTED_PROVIDER", "Provider '${p.wireName}' cannot run bridge AI turns")
            }
        }

        var result = invoke(active)
        if (result is AiTurnResult.Failure && !result.cancelled &&
            remainingFallback != null && remainingFallback != active && !request.isCancelled()
        ) {
            val fb = remainingFallback
            router.recordFailure(active)
            fellBack = true
            fallbackReason = "${active.wireName} failed (${result.errorCode}: ${result.message}) -> ${fb.wireName}"
            active = fb
            remainingFallback = null
            reason = "Fallback after ${result.errorCode}"
            result = invoke(active)
        }

        return TurnOutcome(
            result = result,
            activeProvider = active,
            remainingFallback = remainingFallback,
            freeAiDelta = freeAiDelta,
            chatGptDelta = chatGptDelta,
            fallbackTriggered = fellBack,
            fallbackReason = fallbackReason,
            selectionReason = reason,
        )
    }
}
