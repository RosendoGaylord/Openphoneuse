package com.phoneuse.bridge

import com.phoneuse.screen.Bounds
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.UiNode
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase2BridgeTest {

    private fun node(
        path: List<Int>,
        text: String? = null,
        desc: String? = null,
        viewId: String? = null,
        className: String = "android.widget.TextView",
        bounds: Bounds = Bounds(0, 0, 1080, 100),
        clickable: Boolean = false,
        editable: Boolean = false,
        enabled: Boolean = true,
        visibleToUser: Boolean = true,
        children: List<UiNode> = emptyList(),
    ) = UiNode(
        windowId = 1,
        path = path,
        className = className,
        text = text,
        contentDescription = desc,
        hint = null,
        viewId = viewId,
        bounds = bounds,
        clickable = clickable,
        editable = editable,
        enabled = enabled,
        visibleToUser = visibleToUser,
        children = children,
    )

    private fun screenState(
        pkg: String?,
        hash: Int,
        compressed: String = "",
        roots: List<UiNode> = emptyList(),
    ) = BridgeScreenState(
        packageName = pkg,
        displayWidth = 1080,
        displayHeight = 2400,
        nodeCount = roots.size.coerceAtLeast(if (compressed.isNotEmpty()) 1 else 0),
        compressedText = compressed,
        structuralHash = hash,
        snapshot = ScreenSnapshot(
            packageName = pkg,
            displayWidth = 1080,
            displayHeight = 2400,
            roots = roots,
        ),
        backend = ExecutionBackend.ACCESSIBILITY,
    )

    private fun activeSession(sessionId: String = "sess_p2") = TaskSession(
        sessionId = sessionId,
        label = "Phase 2 test goal",
        userAuthorized = true,
        maxSteps = 10,
    )

    // --- 1. Protocol extension & backward compatibility ---

    @Test
    fun phase2ActionsParseAndValidateStrictly() {
        val samples = listOf(
            """{"protocol":"LUIMAS_V1","task_id":"p2_01","parent_task_id":"pt_abc","request_id":"req_1","step_index":1,"action":"inspect_screen","parameters":{"max_nodes":150,"include_bounds":true}}""" to BridgeAction.INSPECT_SCREEN,
            """{"protocol":"LUIMAS_V1","task_id":"p2_02","action":"click_element","parameters":{"content_desc":"Search"}}""" to BridgeAction.CLICK_ELEMENT,
            """{"protocol":"LUIMAS_V1","task_id":"p2_03","action":"enter_text","parameters":{"text":"hello","target_hint":"Safe test field"}}""" to BridgeAction.ENTER_TEXT,
            """{"protocol":"LUIMAS_V1","task_id":"p2_04","action":"go_back"}""" to BridgeAction.GO_BACK,
            """{"protocol":"LUIMAS_V1","task_id":"p2_05","action":"go_home"}""" to BridgeAction.GO_HOME,
            """{"protocol":"LUIMAS_V1","task_id":"p2_06","action":"search_web","parameters":{"query":"weather in Bengaluru","browser_package":"com.android.chrome"}}""" to BridgeAction.SEARCH_WEB,
            """{"protocol":"LUIMAS_V1","task_id":"p2_07","action":"speak","parameters":{"text":"Done opening Settings","language":"en-IN"}}""" to BridgeAction.SPEAK,
            """{"protocol":"LUIMAS_V1","task_id":"p2_08","action":"request_confirmation","parameters":{"category":"BOOKING","reason":"Confirm train ticket booking"}}""" to BridgeAction.REQUEST_CONFIRMATION,
            """{"protocol":"LUIMAS_V1","task_id":"p2_09","action":"task_complete","parameters":{"summary":"All steps succeeded"}}""" to BridgeAction.TASK_COMPLETE,
            """{"protocol":"LUIMAS_V1","task_id":"p2_10","action":"task_failed","parameters":{"reason":"Element disappeared","error_code":"NOT_FOUND"}}""" to BridgeAction.TASK_FAILED,
        )
        for ((json, expected) in samples) {
            val res = CommandParser.parseFirst(json)
            assertTrue("Expected Success for ${expected.wireName}, got $res", res is CommandParseResult.Success)
            val ok = res as CommandParseResult.Success
            assertEquals(expected, ok.action)
        }
        assertTrue(BridgeAction.TASK_COMPLETE.isTerminal)
        assertTrue(BridgeAction.TASK_FAILED.isTerminal)
        assertTrue(BridgeAction.FINISH.isTerminal)
        assertFalse(BridgeAction.OPEN_APP.isTerminal)
    }

    @Test
    fun phase1ActionsRemainBackwardCompatible() {
        val phase1 = listOf(
            """{"protocol":"LUIMAS_V1","task_id":"t1","action":"open_app","parameters":{"package":"com.android.settings"}}""" to BridgeAction.OPEN_APP,
            """{"protocol":"LUIMAS_V1","task_id":"t2","action":"read_screen"}""" to BridgeAction.READ_SCREEN,
            """{"protocol":"LUIMAS_V1","task_id":"t3","action":"type_text","parameters":{"text":"abc"}}""" to BridgeAction.TYPE_TEXT,
            """{"protocol":"LUIMAS_V1","task_id":"t4","action":"tap","parameters":{"index":0}}""" to BridgeAction.TAP,
            """{"protocol":"LUIMAS_V1","task_id":"t5","action":"back"}""" to BridgeAction.BACK,
            """{"protocol":"LUIMAS_V1","task_id":"t6","action":"home"}""" to BridgeAction.HOME,
            """{"protocol":"LUIMAS_V1","task_id":"t7","action":"finish","parameters":{"summary":"ok"}}""" to BridgeAction.FINISH,
        )
        for ((json, expected) in phase1) {
            val res = CommandParser.parseFirst(json) as CommandParseResult.Success
            assertEquals(expected, res.action)
        }
    }

    @Test
    fun rejectsForbiddenDestructiveActionsAndInvalidCorrelationIds() {
        for (bad in listOf("delete_file", "wipe", "factory_reset", "shell", "uninstall_app")) {
            val res = CommandParser.parseFirst("""{"protocol":"LUIMAS_V1","task_id":"x1","action":"$bad"}""")
            assertTrue("Expected Rejected for $bad", res is CommandParseResult.Rejected)
            assertEquals("FORBIDDEN_ACTION", (res as CommandParseResult.Rejected).errorCode)
        }
        val badParent = CommandParser.parseFirst(
            """{"protocol":"LUIMAS_V1","task_id":"x2","parent_task_id":"bad id!","action":"noop"}""",
        ) as CommandParseResult.Rejected
        assertEquals("INVALID_PARENT_TASK_ID", badParent.errorCode)

        val badReq = CommandParser.parseFirst(
            """{"protocol":"LUIMAS_V1","task_id":"x3","request_id":"../etc/passwd","action":"noop"}""",
        ) as CommandParseResult.Rejected
        assertEquals("INVALID_REQUEST_ID", badReq.errorCode)
    }

    @Test
    fun bridgeResultSerializesCorrelationFields() {
        val result = BridgeResult.success(
            taskId = "step_2",
            result = "Opened Calculator",
            executor = ExecutionBackend.ACCESSIBILITY,
            verified = true,
            parentTaskId = "pt_1234",
            requestId = "req_2",
            stepIndex = 2,
        )
        val json = result.toJson(pretty = false)
        assertTrue(json.contains(""""parent_task_id":"pt_1234""""))
        assertTrue(json.contains(""""request_id":"req_2""""))
        assertTrue(json.contains(""""step_index":2"""))
    }

    // --- 2. SecurityManager booking/privacy/redaction ---

    @Test
    fun securityManagerGatesBookingEmailShareAndSensitiveSearch() {
        val sm = SecurityManager()
        val session = activeSession()

        val bookingCmd = BridgeCommand(
            "LUIMAS_V1", "b1", "click_element",
            buildJsonObject { put("target_text", "Confirm booking") },
        )
        assertTrue(
            sm.evaluateCommand(bookingCmd, BridgeAction.CLICK_ELEMENT, session, "com.example.travel")
                is SecurityDecision.RequiresConfirmation,
        )
        assertEquals(
            SecurityDecision.Allowed,
            sm.evaluateCommand(
                bookingCmd, BridgeAction.CLICK_ELEMENT, session, "com.example.travel",
                userConfirmedSensitive = true,
            ),
        )

        val shareCmd = BridgeCommand(
            "LUIMAS_V1", "s1", "click_element",
            buildJsonObject { put("target_text", "Share location") },
        )
        assertTrue(
            sm.evaluateCommand(shareCmd, BridgeAction.CLICK_ELEMENT, session, "com.example.maps")
                is SecurityDecision.RequiresConfirmation,
        )

        val emailCmd = BridgeCommand(
            "LUIMAS_V1", "e1", "click_element",
            buildJsonObject { put("target_text", "Send email") },
        )
        assertTrue(
            sm.evaluateCommand(emailCmd, BridgeAction.CLICK_ELEMENT, session, "com.google.android.gm")
                is SecurityDecision.RequiresConfirmation,
        )

        val safeSearch = BridgeCommand(
            "LUIMAS_V1", "q1", "search_web",
            buildJsonObject { put("query", "OnePlus 12R Android 16 tips") },
        )
        assertEquals(
            SecurityDecision.Allowed,
            sm.evaluateCommand(safeSearch, BridgeAction.SEARCH_WEB, session, "ai.luimas.assistant"),
        )

        val secretSearch = BridgeCommand(
            "LUIMAS_V1", "q2", "search_web",
            buildJsonObject { put("query", "OTP is 482910 for bank") },
        )
        val secretDecision = sm.evaluateCommand(secretSearch, BridgeAction.SEARCH_WEB, session, "ai.luimas.assistant")
        assertTrue(secretDecision is SecurityDecision.RequiresConfirmation)
        assertEquals("PRIVACY", (secretDecision as SecurityDecision.RequiresConfirmation).category)

        val reqConfirm = BridgeCommand(
            "LUIMAS_V1", "rc1", "request_confirmation",
            buildJsonObject { put("category", "MONEY"); put("reason", "Approve payment") },
        )
        assertTrue(
            sm.evaluateCommand(reqConfirm, BridgeAction.REQUEST_CONFIRMATION, session, "com.example.shop")
                is SecurityDecision.RequiresConfirmation,
        )

        val pwEntry = BridgeCommand(
            "LUIMAS_V1", "pw1", "enter_text",
            buildJsonObject { put("text", "secret"); put("target_hint", "Enter password") },
        )
        assertTrue(
            sm.evaluateCommand(pwEntry, BridgeAction.ENTER_TEXT, session, "com.example.login")
                is SecurityDecision.Denied,
        )
    }

    @Test
    fun redactSensitiveScreenTextMasksSecrets() {
        val sm = SecurityManager()
        val raw = "Your OTP is 739204. Card 4111 2222 3333 4444 password=MyPass123! token Bearer abcdefghijklmno12345 sk-testsecretkey123456"
        val redacted = sm.redactSensitiveScreenText(raw)
        assertFalse(redacted.contains("739204"))
        assertFalse(redacted.contains("4111 2222 3333 4444"))
        assertFalse(redacted.contains("MyPass123!"))
        assertFalse(redacted.contains("sk-testsecretkey123456"))
        assertTrue(redacted.contains("[OTP_REDACTED]"))
        assertTrue(redacted.contains("[CARD_REDACTED]"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    // --- 3. ChatGPTResponseObserver streaming flag & duplicate rejection ---

    @Test
    fun responseObserverSeparatesCurrentAndHistoricalStreamingAndSkipsDuplicates() {
        val completedObs = StreamObservation(
            state = BridgeResponseState.COMPLETED,
            assistantText = "hello",
            isCurrentlyStreaming = false,
            wasStreamingObserved = true,
        )
        assertFalse(completedObs.isCurrentlyStreaming)
        assertTrue(completedObs.wasStreamingObserved)

        val fp1 = ChatGPTResponseObserver.fingerprint("  Hello\u200B\u00A0  World \n ")
        val fp2 = ChatGPTResponseObserver.fingerprint("Hello World")
        val fp3 = ChatGPTResponseObserver.fingerprint("different reply")
        assertEquals(fp1, fp2)
        assertNotEquals(fp1, fp3)

        val dupReply = """{"protocol":"LUIMAS_V1","task_id":"dup1","action":"noop"}"""
        val ignored = setOf(ChatGPTResponseObserver.fingerprint(dupReply))
        val (state, saw) = ChatGPTResponseObserver.evaluateStep(
            baselineAssistantText = null,
            currentState = BridgeResponseState.WAITING_FOR_RESPONSE,
            sawStreaming = false,
            sample = ChatGPTResponseObserver.PollSample(
                elapsedMs = 1_500L,
                latestAssistantText = dupReply,
                stopButtonVisible = false,
                lastTextChangeAtMs = 100L,
                nowMs = 4_000L,
            ),
            quietWindowMs = 1_800L,
            timeoutMs = 60_000L,
            ignoredFingerprints = ignored,
        )
        assertEquals(BridgeResponseState.WAITING_FOR_RESPONSE, state)
        assertFalse(saw)

        val freshReply = """{"protocol":"LUIMAS_V1","task_id":"new1","action":"noop"}"""
        val (doneState, sawFresh) = ChatGPTResponseObserver.evaluateStep(
            baselineAssistantText = null,
            currentState = BridgeResponseState.STREAMING,
            sawStreaming = true,
            sample = ChatGPTResponseObserver.PollSample(
                elapsedMs = 3_000L,
                latestAssistantText = freshReply,
                stopButtonVisible = false,
                lastTextChangeAtMs = 1_000L,
                nowMs = 3_000L,
            ),
            quietWindowMs = 1_800L,
            timeoutMs = 60_000L,
            ignoredFingerprints = ignored,
        )
        assertEquals(BridgeResponseState.COMPLETED, doneState)
        assertTrue(sawFresh)
    }

    // --- 4. BridgePrefs conversation ID extraction ---

    @Test
    fun extractsConversationIdFromUrlOrBareId() {
        assertEquals(
            "67abc123-def4-5678-9012-abcdefabcdef",
            BridgePrefs.extractConversationId("https://chatgpt.com/c/67abc123-def4-5678-9012-abcdefabcdef?utm=1"),
        )
        assertEquals(
            "abc123-def456",
            BridgePrefs.extractConversationId("  abc123-def456  "),
        )
        assertEquals("", BridgePrefs.extractConversationId(""))
        assertEquals("", BridgePrefs.extractConversationId("https://example.com/not-chatgpt"))
        assertEquals("", BridgePrefs.extractConversationId("bad id with spaces!"))
    }

    // --- 5. Semantic element resolution ---

    @Test
    fun findSemanticNodePrioritizesResourceIdThenContentDescThenTextThenIndex() {
        val byIndex = node(path = listOf(0), text = "First", clickable = true)
        val byText = node(path = listOf(1), text = "Settings", clickable = true)
        val byDesc = node(path = listOf(2), desc = "Send message", clickable = true)
        val byResId = node(path = listOf(3), viewId = "com.openai.chatgpt:id/composer_input", editable = true)
        val hidden = node(path = listOf(4), text = "Settings", clickable = true, visibleToUser = false)
        val roots = listOf(byIndex, byText, byDesc, byResId, hidden)

        assertEquals(byResId, BridgeActionExecutor.findSemanticNode(roots, resourceId = "composer_input", targetText = "Settings"))
        assertEquals(byDesc, BridgeActionExecutor.findSemanticNode(roots, contentDesc = "send message"))
        assertEquals(byText, BridgeActionExecutor.findSemanticNode(roots, targetText = "Settings"))
        assertEquals(byIndex, BridgeActionExecutor.findSemanticNode(roots, index = 0))
        assertNull(BridgeActionExecutor.findSemanticNode(roots, index = 99))
    }

    // --- 6. ActionVerifier Phase 2 checks ---

    @Test
    fun actionVerifierHandlesPhase2ActionsAndNestedTextNodes() {
        val container = node(
            path = emptyList(),
            text = null,
            children = listOf(
                node(path = listOf(0), text = "Hello Luimas!", editable = true),
            ),
        )
        val before = screenState("ai.luimas.assistant", hash = 10, compressed = "before", roots = emptyList())
        val after = screenState("ai.luimas.assistant", hash = 20, compressed = "after", roots = listOf(container))
        val okOutcome = BridgeActionOutcome(true, ExecutionBackend.ACCESSIBILITY, "ok")

        val enterCmd = BridgeCommand("LUIMAS_V1", "et1", "enter_text", buildJsonObject { put("text", "Hello Luimas!") })
        assertEquals(
            VerificationVerdict.VERIFIED,
            ActionVerifier.verify(enterCmd, BridgeAction.ENTER_TEXT, okOutcome, before, after).verdict,
        )

        val inspectCmd = BridgeCommand("LUIMAS_V1", "in1", "inspect_screen")
        assertEquals(
            VerificationVerdict.VERIFIED,
            ActionVerifier.verify(inspectCmd, BridgeAction.INSPECT_SCREEN, okOutcome, null, after).verdict,
        )

        val clickCmd = BridgeCommand("LUIMAS_V1", "ck1", "click_element", buildJsonObject { put("target_text", "OK") })
        assertEquals(
            VerificationVerdict.VERIFIED,
            ActionVerifier.verify(clickCmd, BridgeAction.CLICK_ELEMENT, okOutcome, before, after).verdict,
        )

        val backCmd = BridgeCommand("LUIMAS_V1", "bk1", "go_back")
        assertEquals(
            VerificationVerdict.VERIFIED,
            ActionVerifier.verify(backCmd, BridgeAction.GO_BACK, okOutcome, before, after).verdict,
        )

        val homeCmd = BridgeCommand("LUIMAS_V1", "hm1", "go_home")
        assertEquals(
            VerificationVerdict.FAILED,
            ActionVerifier.verify(homeCmd, BridgeAction.GO_HOME, okOutcome, before, after).verdict,
        )
        val launcherAfter = screenState("com.android.launcher", hash = 25, compressed = "home")
        assertEquals(
            VerificationVerdict.VERIFIED,
            ActionVerifier.verify(homeCmd, BridgeAction.GO_HOME, okOutcome, before, launcherAfter).verdict,
        )

        val browserAfter = screenState("com.android.chrome", hash = 30, compressed = "search")
        val searchCmd = BridgeCommand("LUIMAS_V1", "sw1", "search_web", buildJsonObject { put("query", "android") })
        assertEquals(
            VerificationVerdict.VERIFIED,
            ActionVerifier.verify(searchCmd, BridgeAction.SEARCH_WEB, okOutcome, before, browserAfter).verdict,
        )

        val completeCmd = BridgeCommand("LUIMAS_V1", "tc1", "task_complete", buildJsonObject { put("summary", "done") })
        assertEquals(
            VerificationVerdict.VERIFIED,
            ActionVerifier.verify(completeCmd, BridgeAction.TASK_COMPLETE, okOutcome, null, null).verdict,
        )

        val failOutcome = BridgeActionOutcome(false, ExecutionBackend.NONE, "boom", "TASK_FAILED")
        val failCmd = BridgeCommand("LUIMAS_V1", "tf1", "task_failed", buildJsonObject { put("reason", "boom") })
        assertNotNull(ActionVerifier.verify(failCmd, BridgeAction.TASK_FAILED, failOutcome, null, null))
        assertEquals(
            VerificationVerdict.FAILED,
            ActionVerifier.verify(failCmd, BridgeAction.TASK_FAILED, failOutcome, null, null).verdict,
        )
    }
}
