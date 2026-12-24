package com.phoneuse.bridge

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase21ReliabilityTest {

    private fun screenState(pkg: String?, hash: Int, text: String = "") = BridgeScreenState(
        packageName = pkg,
        displayWidth = 1080,
        displayHeight = 2400,
        nodeCount = if (text.isNotEmpty()) 5 else 0,
        compressedText = text,
        structuralHash = hash,
        snapshot = null,
        backend = ExecutionBackend.ACCESSIBILITY,
    )

    // --- 1. Every action schema in single-source BridgeActionRegistry ---

    @Test
    fun everyBridgeActionHasValidSchemaAndPassingExample() {
        for (action in BridgeAction.entries) {
            val schema = BridgeActionRegistry.schemaFor(action)
            assertEquals(action, schema.action)
            val parsed = CommandParser.parseFirst(schema.exampleJson)
            assertTrue(
                "Example JSON for ${action.wireName} failed to parse: $parsed",
                parsed is CommandParseResult.Success,
            )
            assertEquals(action, (parsed as CommandParseResult.Success).action)
        }
        val catalog = BridgeActionRegistry.compactPromptCatalog()
        for (a in BridgeActionRegistry.promptActions) {
            assertTrue("Catalog missing ${a.wireName}", catalog.contains("${a.wireName}("))
        }
        assertTrue(catalog.contains("package*:string"))
        assertTrue(catalog.contains("parent_task_id"))
        assertTrue(catalog.contains("request_id"))
        assertTrue(catalog.contains("task_complete"))
        assertTrue(catalog.contains("task_failed"))
    }

    // --- 2. Exact Task G failure reproduction & unknown/missing params ---

    @Test
    fun rejectsTaskGOpenAppUnknownParamsWithSchemaHint() {
        val exactTaskGReply =
            """{"protocol":"LUIMAS_V1","task_id":"req_1_9f4d","action":"open_app","parameters":{"package_name":"com.android.settings","app_name":"Settings"}}"""
        val res = CommandParser.parseFirst(exactTaskGReply)
        assertTrue(res is CommandParseResult.Rejected)
        val rej = res as CommandParseResult.Rejected
        assertEquals("UNKNOWN_PARAMETER", rej.errorCode)
        assertEquals(BridgeAction.OPEN_APP, rej.action)
        assertTrue(rej.reason.contains("app_name"))
        assertTrue(rej.reason.contains("package_name"))
        assertNotNull(rej.expectedSchema)
        assertTrue(rej.expectedSchema!!.contains("package (REQUIRED, string"))
        assertTrue(rej.expectedSchema!!.contains(""""package":"com.android.settings""""))
    }

    @Test
    fun rejectsMissingAndUnknownParametersAcrossActions() {
        val cases = listOf(
            """{"protocol":"LUIMAS_V1","task_id":"m1","action":"open_app","parameters":{}}""" to "MISSING_PACKAGE",
            """{"protocol":"LUIMAS_V1","task_id":"m2","action":"scroll","parameters":{}}""" to "MISSING_DIRECTION",
            """{"protocol":"LUIMAS_V1","task_id":"m3","action":"scroll","parameters":{"direction":"diagonal"}}""" to "INVALID_DIRECTION",
            """{"protocol":"LUIMAS_V1","task_id":"m4","action":"enter_text","parameters":{}}""" to "MISSING_TEXT",
            """{"protocol":"LUIMAS_V1","task_id":"m5","action":"click_element","parameters":{}}""" to "MISSING_TARGET",
            """{"protocol":"LUIMAS_V1","task_id":"m6","action":"search_web","parameters":{}}""" to "MISSING_QUERY",
            """{"protocol":"LUIMAS_V1","task_id":"m7","action":"speak","parameters":{}}""" to "MISSING_TEXT",
            """{"protocol":"LUIMAS_V1","task_id":"m8","action":"wait","parameters":{}}""" to "MISSING_DURATION",
            """{"protocol":"LUIMAS_V1","task_id":"m9","action":"request_confirmation","parameters":{}}""" to "MISSING_REASON",
            """{"protocol":"LUIMAS_V1","task_id":"m10","action":"task_failed","parameters":{}}""" to "MISSING_REASON",
            """{"protocol":"LUIMAS_V1","task_id":"m11","action":"go_back","parameters":{"extra":true}}""" to "UNKNOWN_PARAMETER",
        )
        for ((json, expectedCode) in cases) {
            val res = CommandParser.parseFirst(json)
            assertTrue("Expected Rejected for $json, got $res", res is CommandParseResult.Rejected)
            val rej = res as CommandParseResult.Rejected
            assertEquals("Wrong error code for $json", expectedCode, rej.errorCode)
            assertNotNull("Missing expectedSchema for $json", rej.expectedSchema)
        }
    }

    // --- 3. Schema-aware prompts & bounded correction policy ---

    @Test
    fun promptsIncludeSchemasCorrelationAndCorrectionGuidance() {
        val initial = AutonomousBridgeLoop.buildInitialPrompt(
            parentTaskId = "pt_123",
            reqId = "req_1_abcd",
            goal = "Open Settings and inspect screen",
            maxSteps = 4,
            minCycles = 2,
        )
        assertTrue(initial.contains("parent_task_id=pt_123"))
        assertTrue(initial.contains("request_id=req_1_abcd"))
        assertTrue(initial.contains("open_app(package*:string)"))
        assertTrue(initial.contains("never package_name/app_name"))
        assertTrue(initial.contains("at least one verified device action"))

        val correction = AutonomousBridgeLoop.buildCorrectionPrompt(
            parentTaskId = "pt_123",
            reqId = "req_2_efgh",
            step = 1,
            correctionAttempt = 1,
            maxCorrections = 2,
            errorCode = "UNKNOWN_PARAMETER",
            errorReason = "Unknown parameter(s) for 'open_app': app_name, package_name",
            expectedSchema = BridgeActionRegistry.schemaHintForError(BridgeAction.OPEN_APP),
            executedSummary = "none",
        )
        assertTrue(correction.contains("correction=1/2"))
        assertTrue(correction.contains("NOT executed"))
        assertTrue(correction.contains("UNKNOWN_PARAMETER"))
        assertTrue(correction.contains(""""package":"com.android.settings""""))
        assertTrue(correction.contains("do NOT repeat"))

        val followUp = AutonomousBridgeLoop.buildFollowUpPrompt(
            parentTaskId = "pt_123",
            reqId = "req_3_ijkl",
            step = 2,
            goal = "Open Settings and inspect",
            lastResultJson = """{"status":"success"}""",
            activeTargetPackage = "com.android.settings",
            targetScreenSummary = "Network & internet",
        )
        assertTrue(followUp.contains("Active target app: com.android.settings"))
        assertTrue(followUp.contains("Network & internet"))
        assertTrue(followUp.contains("restore it before device actions"))

        assertTrue(AutonomousBridgeLoop.isRecoverableProtocolError("UNKNOWN_PARAMETER"))
        assertTrue(AutonomousBridgeLoop.isRecoverableProtocolError("MISSING_PACKAGE"))
        assertTrue(AutonomousBridgeLoop.isRecoverableProtocolError("PREMATURE_COMPLETE"))
        assertTrue(AutonomousBridgeLoop.isRecoverableProtocolError("NO_LUIMAS_JSON"))
        assertFalse(AutonomousBridgeLoop.isRecoverableProtocolError("FORBIDDEN_ACTION"))
        assertFalse(AutonomousBridgeLoop.isRecoverableProtocolError("PAYLOAD_TOO_LARGE"))
    }

    // --- 4. Target app restoration policy ---

    @Test
    fun targetAppRestorationPolicyMatchesDeviceScopedActions() {
        assertTrue(AutonomousBridgeLoop.requiresTargetApp(BridgeAction.READ_SCREEN))
        assertTrue(AutonomousBridgeLoop.requiresTargetApp(BridgeAction.INSPECT_SCREEN))
        assertTrue(AutonomousBridgeLoop.requiresTargetApp(BridgeAction.SCROLL))
        assertTrue(AutonomousBridgeLoop.requiresTargetApp(BridgeAction.CLICK_ELEMENT))
        assertTrue(AutonomousBridgeLoop.requiresTargetApp(BridgeAction.ENTER_TEXT))
        assertTrue(AutonomousBridgeLoop.requiresTargetApp(BridgeAction.GO_BACK))
        assertFalse(AutonomousBridgeLoop.requiresTargetApp(BridgeAction.OPEN_APP))
        assertFalse(AutonomousBridgeLoop.requiresTargetApp(BridgeAction.SEARCH_WEB))
        assertFalse(AutonomousBridgeLoop.requiresTargetApp(BridgeAction.GO_HOME))
        assertFalse(AutonomousBridgeLoop.requiresTargetApp(BridgeAction.SPEAK))
        assertFalse(AutonomousBridgeLoop.requiresTargetApp(BridgeAction.TASK_COMPLETE))
        assertFalse(AutonomousBridgeLoop.requiresTargetApp(BridgeAction.TASK_FAILED))
    }

    // --- 5. Unique probe IDs, stale/duplicate/echo rejection, streaming completion ---

    @Test
    fun uniqueProbeIdsAndResponseObserverRejectStaleDuplicateAndEcho() = runBlocking {
        val probeA = BridgeConstants.buildDiagProbeMessage("diag_u_101")
        val probeB = BridgeConstants.buildDiagProbeMessage("diag_u_102")
        assertNotEquals(probeA, probeB)
        assertTrue(probeA.contains("diag_u_101"))
        assertTrue(probeB.contains("diag_u_102"))

        val oldReply = """{"protocol":"LUIMAS_V1","task_id":"old_01","action":"noop","parameters":{"reason":"stale"}}"""
        val dupReply = """{"protocol":"LUIMAS_V1","task_id":"dup_01","action":"noop","parameters":{"reason":"dup"}}"""
        val echoPrompt = """LUIMAS_REQ req_9_xyz reply {"protocol":"LUIMAS_V1","task_id":"echo_1","action":"noop"}"""
        val freshReply = """{"protocol":"LUIMAS_V1","task_id":"fresh_02","action":"open_app","parameters":{"package":"com.android.settings"}}"""

        val sequence = ArrayDeque<String>(listOf(oldReply, dupReply, echoPrompt, freshReply, freshReply))
        var ticks = 0
        val dummyNode = com.phoneuse.screen.UiNode(
            windowId = 1,
            path = listOf(0),
            className = "android.widget.TextView",
            text = "",
            contentDescription = null,
            hint = null,
            viewId = null,
            bounds = com.phoneuse.screen.Bounds(40, 500, 1020, 700),
        )
        val obs = ChatGPTResponseObserver.awaitNextResponse(
            baselineAssistantText = oldReply,
            inspectNow = {
                val text = if (sequence.size > 1) sequence.removeFirst() else sequence.first()
                ticks++
                val msg = ChatMessageCandidate(
                    role = ChatMessageRole.ASSISTANT,
                    text = text,
                    node = dummyNode.copy(text = text),
                    confidence = 0.95f,
                    reason = "test tick $ticks",
                )
                ChatGPTInspection(
                    isChatGPTForeground = true,
                    totalNodeCount = 12,
                    inputField = null,
                    sendButton = null,
                    stopButton = null,
                    voiceModeIndicators = emptyList(),
                    isVoiceModeLikely = false,
                    isStreamingLikely = false,
                    messages = listOf(msg),
                    lastAssistantMessage = msg,
                    lastUserMessage = null,
                    notes = emptyList(),
                )
            },
            isCancelled = { false },
            timeoutMs = 3_000L,
            quietWindowMs = 150L,
            pollIntervalMs = 60L,
            ignoredFingerprints = setOf(ChatGPTResponseObserver.fingerprint(dupReply)),
            expectedUserPromptPrefix = "LUIMAS_REQ req_9_xyz",
        )
        assertEquals(BridgeResponseState.COMPLETED, obs.state)
        assertFalse(obs.isCurrentlyStreaming)
        assertTrue(obs.wasStreamingObserved)
        assertEquals(freshReply, obs.assistantText)
    }

    // --- 6. Honest verification audits (SEARCH_WEB, SPEAK, ENTER_TEXT, SCROLL) ---

    @Test
    fun actionVerifierEnforcesHonestEvidenceForSearchSpeakTextAndScroll() {
        val before = screenState("ai.luimas.assistant", hash = 1, text = "Luimas bridge")
        val sameAfter = screenState("ai.luimas.assistant", hash = 1, text = "Luimas bridge")
        val browserAfter = screenState("com.android.chrome", hash = 2, text = "Android 16 features - Google Search")
        val scrolledAfter = screenState("ai.luimas.assistant", hash = 3, text = "Scrolled content")

        val searchCmd = BridgeCommand("LUIMAS_V1", "sw", "search_web", buildJsonObject { put("query", "Android 16 features") })
        val okOut = BridgeActionOutcome(true, ExecutionBackend.NONE, "dispatched")
        assertEquals(
            VerificationVerdict.UNCERTAIN,
            ActionVerifier.verify(searchCmd, BridgeAction.SEARCH_WEB, okOut, before, sameAfter).verdict,
        )
        assertEquals(
            VerificationVerdict.VERIFIED,
            ActionVerifier.verify(searchCmd, BridgeAction.SEARCH_WEB, okOut, before, browserAfter).verdict,
        )

        val speakCmd = BridgeCommand("LUIMAS_V1", "sp", "speak", buildJsonObject { put("text", "Hello") })
        val queuedOut = BridgeActionOutcome(true, ExecutionBackend.NONE, "queued", data = mapOf("tts_state" to "queued_or_unavailable"))
        val speakingOut = BridgeActionOutcome(true, ExecutionBackend.NONE, "speaking", data = mapOf("tts_state" to "speaking"))
        assertEquals(VerificationVerdict.UNCERTAIN, ActionVerifier.verify(speakCmd, BridgeAction.SPEAK, queuedOut, null, null).verdict)
        assertEquals(VerificationVerdict.VERIFIED, ActionVerifier.verify(speakCmd, BridgeAction.SPEAK, speakingOut, null, null).verdict)

        val enterCmd = BridgeCommand("LUIMAS_V1", "en", "enter_text", buildJsonObject { put("text", "abc") })
        val inProcessOut = BridgeActionOutcome(true, ExecutionBackend.NONE, "callback", data = mapOf("verification_mode" to "in_process_callback"))
        val a11yOut = BridgeActionOutcome(true, ExecutionBackend.ACCESSIBILITY, "readback", data = mapOf("verification_mode" to "accessibility_readback"))
        assertEquals(VerificationVerdict.UNCERTAIN, ActionVerifier.verify(enterCmd, BridgeAction.ENTER_TEXT, inProcessOut, null, null).verdict)
        assertEquals(VerificationVerdict.VERIFIED, ActionVerifier.verify(enterCmd, BridgeAction.ENTER_TEXT, a11yOut, null, null).verdict)

        val scrollCmd = BridgeCommand("LUIMAS_V1", "sc", "scroll", buildJsonObject { put("direction", "down") })
        assertEquals(VerificationVerdict.UNCERTAIN, ActionVerifier.verify(scrollCmd, BridgeAction.SCROLL, okOut, before, sameAfter).verdict)
        assertEquals(VerificationVerdict.VERIFIED, ActionVerifier.verify(scrollCmd, BridgeAction.SCROLL, okOut, before, scrolledAfter).verdict)
    }

    // --- 7. Accurate step accounting & emergency stop / confirmation gates ---

    @Test
    fun taskSessionManagerCountsExecutedCommandsAccuratelyAndRejectsDuplicates() {
        val mgr = TaskSessionManager(maxLoopRepeats = 3)
        mgr.startSession("Phase 2.1 Test", userAuthorized = true, maxSteps = 5)
        assertEquals(0, mgr.current()!!.stepsExecuted)

        val c1 = BridgeCommand("LUIMAS_V1", "t1", "open_app", buildJsonObject { put("package", "com.android.settings") })
        assertTrue(mgr.admitCommand(c1) is AdmissionResult.Accepted)
        assertEquals(1, mgr.current()!!.stepsExecuted)

        val dup = BridgeCommand("LUIMAS_V1", "t1", "read_screen")
        assertTrue(mgr.admitCommand(dup) is AdmissionResult.Rejected)
        assertEquals(1, mgr.current()!!.stepsExecuted)

        val c2 = BridgeCommand("LUIMAS_V1", "t2", "read_screen")
        assertTrue(mgr.admitCommand(c2) is AdmissionResult.Accepted)
        assertEquals(2, mgr.current()!!.stepsExecuted)

        val done = mgr.completeActive()
        assertEquals(2, done!!.stepsExecuted)
    }

    @Test
    fun securityManagerBlocksAllActionsOnEmergencyStopAndGatesSensitiveClicks() {
        val sm = SecurityManager()
        val session = TaskSession("s_1", "test", userAuthorized = true)
        val cmd = BridgeCommand("LUIMAS_V1", "c_1", "click_element", buildJsonObject { put("target_text", "Confirm booking") })

        val confirm = sm.evaluateCommand(cmd, BridgeAction.CLICK_ELEMENT, session, "com.example.travel")
        assertTrue(confirm is SecurityDecision.RequiresConfirmation)

        sm.triggerEmergencyStop("user stop")
        val denied = sm.evaluateCommand(cmd, BridgeAction.CLICK_ELEMENT, session, "com.example.travel", userConfirmedSensitive = true)
        assertTrue(denied is SecurityDecision.Denied)
        assertEquals("EMERGENCY_STOPPED", (denied as SecurityDecision.Denied).errorCode)
    }
}
