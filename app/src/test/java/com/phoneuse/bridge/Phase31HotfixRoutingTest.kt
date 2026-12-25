package com.phoneuse.bridge

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase31HotfixRoutingTest {

    private fun req(id: String = "req_1", step: Int = 1, prompt: String = "Open Settings and tell me what you see.") =
        AiTurnRequest(
            parentTaskId = "pt_test",
            requestId = id,
            step = step,
            prompt = prompt,
            timeoutMs = 10_000L,
            isCancelled = { false },
        )

    @Test
    fun freeAiBackgroundModeSendsAllTurnsToFreeAiAndZeroToChatGptEvenWithForceFlag() = runBlocking {
        val router = AiProviderRouter()
        var freeAiCalls = 0
        var chatGptCalls = 0
        val freeAi = AutonomousAiTransport { r ->
            freeAiCalls++
            val reply = when (r.step) {
                1 -> """{"protocol":"LUIMAS_V1","task_id":"${r.requestId}","action":"open_app","parameters":{"package":"com.android.settings"}}"""
                2 -> """{"protocol":"LUIMAS_V1","task_id":"${r.requestId}","action":"inspect_screen","parameters":{}}"""
                else -> """{"protocol":"LUIMAS_V1","task_id":"${r.requestId}","action":"task_complete","parameters":{"summary":"Settings inspected"}}"""
            }
            AiTurnResult.Reply(SelectedAiProvider.FREEAI_BACKGROUND, reply, listOf(reply), "fp_${r.step}", 120L)
        }
        val chatGpt = AutonomousAiTransport {
            chatGptCalls++
            error("ChatGPT MUST NOT be called in FREEAI_BACKGROUND mode!")
        }

        val route = AutonomousTurnCoordinator.resolveRoute(
            mode = ExecutionMode.FREEAI_BACKGROUND,
            goal = "Open Settings and tell me what you see.",
            forceSkipLocal = true, // legacy flag must NOT override FREEAI_BACKGROUND!
            isDeterministicLocal = false,
            freeAiEnabled = true,
            freeAiPrivacyAck = true,
            freeAiReady = true,
            chatGptReady = true,
            allowFallbackToChatGpt = false,
            router = router,
        )
        assertFalse(route.shouldAbort)
        assertEquals(SelectedAiProvider.FREEAI_BACKGROUND, route.activeProvider)
        assertNull(route.fallbackProvider)

        // Simulate 3 multi-step cycles: open_app -> inspect_screen -> task_complete
        var provider = route.activeProvider
        var fallback = route.fallbackProvider
        var reason = route.selectionReason
        for (step in 1..3) {
            val out = AutonomousTurnCoordinator.dispatchTurnWithFallback(
                initialProvider = provider,
                fallbackProvider = fallback,
                initialSelectionReason = reason,
                request = req("req_$step", step),
                router = router,
                freeAiTransport = freeAi,
                chatGptTransport = chatGpt,
            )
            assertTrue(out.result is AiTurnResult.Reply)
            assertEquals(SelectedAiProvider.FREEAI_BACKGROUND, out.activeProvider)
            assertFalse(out.fallbackTriggered)
            provider = out.activeProvider
            fallback = out.remainingFallback
            reason = out.selectionReason
        }
        assertEquals(3, freeAiCalls)
        assertEquals(0, chatGptCalls)
    }

    @Test
    fun freeAiBackgroundModeFailsHonestlyWithoutCallingChatGptWhenUnavailable() = runBlocking {
        val router = AiProviderRouter()
        var freeAiCalls = 0
        var chatGptCalls = 0
        val freeAiDown = AutonomousAiTransport {
            freeAiCalls++
            AiTurnResult.Failure(SelectedAiProvider.FREEAI_BACKGROUND, "CONNECTION_FAILED", "Termux worker offline")
        }
        val chatGpt = AutonomousAiTransport {
            chatGptCalls++
            error("ChatGPT MUST NOT be called when FREEAI_BACKGROUND fails!")
        }

        val route = AutonomousTurnCoordinator.resolveRoute(
            mode = ExecutionMode.FREEAI_BACKGROUND,
            goal = "Open Settings and tell me what you see.",
            forceSkipLocal = false,
            isDeterministicLocal = false,
            freeAiEnabled = true,
            freeAiPrivacyAck = true,
            freeAiReady = true,
            chatGptReady = true,
            allowFallbackToChatGpt = true, // even if toggle is on, explicit FREEAI_BACKGROUND forbids silent switch!
            router = router,
        )
        assertNull(route.fallbackProvider)

        val out = AutonomousTurnCoordinator.dispatchTurnWithFallback(
            initialProvider = route.activeProvider,
            fallbackProvider = route.fallbackProvider,
            initialSelectionReason = route.selectionReason,
            request = req(),
            router = router,
            freeAiTransport = freeAiDown,
            chatGptTransport = chatGpt,
        )
        assertTrue(out.result is AiTurnResult.Failure)
        assertEquals("CONNECTION_FAILED", (out.result as AiTurnResult.Failure).errorCode)
        assertFalse(out.fallbackTriggered)
        assertEquals(1, freeAiCalls)
        assertEquals(0, chatGptCalls)
    }

    @Test
    fun freeAiBackgroundModeReportsConfigErrorWhenNotReadyOrUnacked() {
        val router = AiProviderRouter()
        val noAck = AutonomousTurnCoordinator.resolveRoute(
            ExecutionMode.FREEAI_BACKGROUND, "Open Settings", false, false,
            freeAiEnabled = true, freeAiPrivacyAck = false, freeAiReady = false,
            chatGptReady = true, allowFallbackToChatGpt = false, router = router,
        )
        assertTrue(noAck.shouldAbort)
        assertEquals("FREEAI_PRIVACY_ACK_REQUIRED", noAck.abortErrorCode)

        val disabled = AutonomousTurnCoordinator.resolveRoute(
            ExecutionMode.FREEAI_BACKGROUND, "Open Settings", false, false,
            freeAiEnabled = false, freeAiPrivacyAck = true, freeAiReady = false,
            chatGptReady = true, allowFallbackToChatGpt = false, router = router,
        )
        assertTrue(disabled.shouldAbort)
        assertEquals("FREEAI_DISABLED", disabled.abortErrorCode)
    }

    @Test
    fun localOnlyAndOriginalLuimasNeverCallExternalAi() {
        val router = AiProviderRouter()
        val local = AutonomousTurnCoordinator.resolveRoute(
            ExecutionMode.LOCAL_ONLY, "Summarize my emails", true, false,
            freeAiEnabled = true, freeAiPrivacyAck = true, freeAiReady = true,
            chatGptReady = true, allowFallbackToChatGpt = true, router = router,
        )
        assertTrue(local.shouldAbort)
        assertEquals("LOCAL_ONLY_NO_AI", local.abortErrorCode)
        assertFalse(local.skipLocalFastPath)

        val orig = AutonomousTurnCoordinator.resolveRoute(
            ExecutionMode.ORIGINAL_LUIMAS, "Open Settings", false, false,
            freeAiEnabled = true, freeAiPrivacyAck = true, freeAiReady = true,
            chatGptReady = true, allowFallbackToChatGpt = true, router = router,
        )
        assertTrue(orig.shouldAbort)
        assertEquals("USE_ORIGINAL_LUIMAS_HOME", orig.abortErrorCode)
    }

    @Test
    fun chatGptBridgeModeUsesOnlyChatGptAndZeroFreeAi() = runBlocking {
        val router = AiProviderRouter()
        var freeAiCalls = 0
        var chatGptCalls = 0
        val freeAi = AutonomousAiTransport { freeAiCalls++; error("FreeAi must not run in CHATGPT_BRIDGE mode") }
        val chatGpt = AutonomousAiTransport { r ->
            chatGptCalls++
            AiTurnResult.Reply(SelectedAiProvider.CHATGPT_BRIDGE, """{"protocol":"LUIMAS_V1","task_id":"${r.requestId}","action":"noop","parameters":{}}""")
        }

        val route = AutonomousTurnCoordinator.resolveRoute(
            ExecutionMode.CHATGPT_BRIDGE, "Open Settings and tell me what you see.", false, false,
            freeAiEnabled = true, freeAiPrivacyAck = true, freeAiReady = true,
            chatGptReady = true, allowFallbackToChatGpt = true, router = router,
        )
        assertEquals(SelectedAiProvider.CHATGPT_BRIDGE, route.activeProvider)
        assertNull(route.fallbackProvider)

        val out = AutonomousTurnCoordinator.dispatchTurnWithFallback(
            route.activeProvider, route.fallbackProvider, route.selectionReason,
            req(), router, freeAi, chatGpt,
        )
        assertTrue(out.result is AiTurnResult.Reply)
        assertEquals(0, freeAiCalls)
        assertEquals(1, chatGptCalls)
    }

    @Test
    fun intelligentAutoHonorsFallbackDisabledAndEnabledPolicies() = runBlocking {
        val router = AiProviderRouter()
        var freeAiCalls = 0
        var chatGptCalls = 0
        val freeAiDown = AutonomousAiTransport {
            freeAiCalls++
            AiTurnResult.Failure(SelectedAiProvider.FREEAI_BACKGROUND, "TIMEOUT", "Timed out")
        }
        val chatGptOk = AutonomousAiTransport { r ->
            chatGptCalls++
            AiTurnResult.Reply(SelectedAiProvider.CHATGPT_BRIDGE, """{"protocol":"LUIMAS_V1","task_id":"${r.requestId}","action":"task_complete","parameters":{"summary":"ok"}}""")
        }

        // Fallback OFF -> zero ChatGPT requests!
        val noFbRoute = AutonomousTurnCoordinator.resolveRoute(
            ExecutionMode.INTELLIGENT_AUTO, "Plan a harmless note", false, false,
            freeAiEnabled = true, freeAiPrivacyAck = true, freeAiReady = true,
            chatGptReady = true, allowFallbackToChatGpt = false, router = router,
        )
        assertNull(noFbRoute.fallbackProvider)
        val noFbOut = AutonomousTurnCoordinator.dispatchTurnWithFallback(
            noFbRoute.activeProvider, noFbRoute.fallbackProvider, noFbRoute.selectionReason,
            req("r_nofb"), router, freeAiDown, chatGptOk,
        )
        assertTrue(noFbOut.result is AiTurnResult.Failure)
        assertEquals(1, freeAiCalls)
        assertEquals(0, chatGptCalls)

        // Fallback ON -> bounded fallback switches once to ChatGPT with diagnostics
        val fbRoute = AutonomousTurnCoordinator.resolveRoute(
            ExecutionMode.INTELLIGENT_AUTO, "Plan a harmless note", false, false,
            freeAiEnabled = true, freeAiPrivacyAck = true, freeAiReady = true,
            chatGptReady = true, allowFallbackToChatGpt = true, router = router,
        )
        assertEquals(SelectedAiProvider.CHATGPT_BRIDGE, fbRoute.fallbackProvider)
        val fbOut = AutonomousTurnCoordinator.dispatchTurnWithFallback(
            fbRoute.activeProvider, fbRoute.fallbackProvider, fbRoute.selectionReason,
            req("r_fb"), router, freeAiDown, chatGptOk,
        )
        assertTrue(fbOut.result is AiTurnResult.Reply)
        assertTrue(fbOut.fallbackTriggered)
        assertEquals(SelectedAiProvider.CHATGPT_BRIDGE, fbOut.activeProvider)
        assertNull(fbOut.remainingFallback)
        assertTrue(fbOut.fallbackReason.contains("TIMEOUT"))
        assertEquals(1, fbOut.freeAiDelta)
        assertEquals(1, fbOut.chatGptDelta)
    }

    @Test
    fun executionModeNamesRoundTripCleanlyForPersistence() {
        for (mode in ExecutionMode.entries) {
            val restored = ExecutionMode.entries.firstOrNull { it.name == mode.name }
            assertEquals(mode, restored)
        }
    }
}
