package com.phoneuse.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase31RoutingTest {

    @Test
    fun explicitModesNeverSilentlySwitchProviders() {
        val router = AiProviderRouter()
        val downFreeAi = ProviderHealthState(enabled = false, ready = false)
        val downChatGpt = ProviderHealthState(enabled = false, ready = false)

        val cg = router.decide(ExecutionMode.CHATGPT_BRIDGE, "open settings", false, downFreeAi, downChatGpt, true)
        assertEquals(SelectedAiProvider.CHATGPT_BRIDGE, cg.provider)
        assertFalse(cg.allowFallback)
        assertNull(cg.fallbackProvider)

        val fai = router.decide(ExecutionMode.FREEAI_BACKGROUND, "plan task", false, downFreeAi, downChatGpt, true)
        assertEquals(SelectedAiProvider.FREEAI_BACKGROUND, fai.provider)
        assertFalse(fai.allowFallback)
        assertNull(fai.fallbackProvider)

        val orig = router.decide(ExecutionMode.ORIGINAL_LUIMAS, "chat", false, downFreeAi, downChatGpt, true)
        assertEquals(SelectedAiProvider.ORIGINAL_LUIMAS, orig.provider)
        assertFalse(orig.allowFallback)

        val local = router.decide(ExecutionMode.LOCAL_ONLY, "complex task", false, ProviderHealthState(true, true), ProviderHealthState(true, true), true)
        assertEquals(SelectedAiProvider.NONE_LOCAL, local.provider)
        assertFalse(local.allowFallback)
    }

    @Test
    fun intelligentAutoRoutesLocalFirstThenFreeAiWithBoundedChatGptFallback() {
        var now = 1_000L
        val router = AiProviderRouter(failureThreshold = 2, cooldownMs = 10_000L, clockMs = { now })
        val okFreeAi = ProviderHealthState(enabled = true, ready = true)
        val okChatGpt = ProviderHealthState(enabled = true, ready = true)

        // Deterministic local beats everything
        val local = router.decide(ExecutionMode.INTELLIGENT_AUTO, "what is my battery", true, okFreeAi, okChatGpt, true)
        assertEquals(SelectedAiProvider.NONE_LOCAL, local.provider)

        // Non-sensitive complex task prefers healthy FreeAi with ChatGPT fallback enabled
        val fai = router.decide(ExecutionMode.INTELLIGENT_AUTO, "plan a weekend itinerary", false, okFreeAi, okChatGpt, true)
        assertEquals(SelectedAiProvider.FREEAI_BACKGROUND, fai.provider)
        assertEquals(SelectedAiProvider.CHATGPT_BRIDGE, fai.fallbackProvider)
        assertTrue(fai.allowFallback)

        // Privacy-sensitive task MUST NOT silently route to third-party FreeAi
        val sensitive = router.decide(ExecutionMode.INTELLIGENT_AUTO, "Check my bank OTP message", false, okFreeAi, okChatGpt, true)
        assertEquals(SelectedAiProvider.CHATGPT_BRIDGE, sensitive.provider)
        assertTrue(sensitive.reason.contains("Privacy-sensitive"))

        // Circuit breaker opens after 2 failures and skips FreeAi during cooldown
        router.recordFailure(SelectedAiProvider.FREEAI_BACKGROUND)
        router.recordFailure(SelectedAiProvider.FREEAI_BACKGROUND)
        val opened = router.healthFor(SelectedAiProvider.FREEAI_BACKGROUND, enabled = true, ready = true)
        assertTrue(opened.isCircuitOpen(now))

        val rerouted = router.decide(ExecutionMode.INTELLIGENT_AUTO, "plan a weekend itinerary", false, opened, okChatGpt, true)
        assertEquals(SelectedAiProvider.CHATGPT_BRIDGE, rerouted.provider)
        assertTrue(rerouted.reason.contains("circuit open"))

        // After cooldown expires, FreeAi becomes eligible again
        now += 15_000L
        val recovered = router.healthFor(SelectedAiProvider.FREEAI_BACKGROUND, enabled = true, ready = true)
        assertFalse(recovered.isCircuitOpen(now))
        val backToFai = router.decide(ExecutionMode.INTELLIGENT_AUTO, "plan a weekend itinerary", false, recovered, okChatGpt, true)
        assertEquals(SelectedAiProvider.FREEAI_BACKGROUND, backToFai.provider)

        router.recordSuccess(SelectedAiProvider.FREEAI_BACKGROUND)
        assertEquals(0, router.healthFor(SelectedAiProvider.FREEAI_BACKGROUND, true, true).recentFailures)
    }

    @Test
    fun privacySensitiveDetectorFlagsSecretsAndCredentials() {
        assertTrue(AiProviderRouter.isPrivacySensitiveGoal("Enter my password and login"))
        assertTrue(AiProviderRouter.isPrivacySensitiveGoal("Send UPI payment"))
        assertTrue(AiProviderRouter.isPrivacySensitiveGoal("Copy my API key"))
        assertFalse(AiProviderRouter.isPrivacySensitiveGoal("Open Settings and read visible options"))
    }
}
