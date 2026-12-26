package com.phoneuse.bridge

import com.phoneuse.screen.Bounds
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.UiNode
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase22ReliabilityTest {

    private fun node(
        windowId: Int = 1,
        path: List<Int> = emptyList(),
        text: String? = null,
        desc: String? = null,
        hint: String? = null,
        viewId: String? = null,
        className: String = "android.widget.TextView",
        bounds: Bounds = Bounds(0, 100, 1264, 220),
        clickable: Boolean = false,
        editable: Boolean = false,
        scrollable: Boolean = false,
        enabled: Boolean = true,
        visibleToUser: Boolean = true,
        moreAfter: Boolean = false,
        children: List<UiNode> = emptyList(),
    ) = UiNode(
        windowId = windowId,
        path = path,
        className = className,
        text = text,
        contentDescription = desc,
        hint = hint,
        viewId = viewId,
        bounds = bounds,
        clickable = clickable,
        editable = editable,
        scrollable = scrollable,
        enabled = enabled,
        visibleToUser = visibleToUser,
        moreAfter = moreAfter,
        children = children,
    )

    // --- 1. Target window selection with System UI overlays ---

    @Test
    fun selectsTargetAppAndExcludesStatusBarSystemUiOverlays() {
        val statusBar = node(
            windowId = 99,
            text = "10:42",
            bounds = Bounds(0, 0, 1264, 90),
            children = listOf(node(windowId = 99, text = "5G", bounds = Bounds(900, 0, 1000, 90))),
        )
        val settingsRoot = node(
            windowId = 2,
            className = "android.widget.FrameLayout",
            bounds = Bounds(0, 90, 1264, 2780),
            children = listOf(
                node(windowId = 2, text = "Settings", bounds = Bounds(40, 140, 500, 220)),
                node(windowId = 2, text = "Battery", bounds = Bounds(40, 1200, 500, 1300), clickable = true),
            ),
        )
        val snap = ScreenSnapshot(
            packageName = "com.android.settings",
            displayWidth = 1264,
            displayHeight = 2780,
            roots = listOf(settingsRoot, statusBar),
            systemWindowIds = setOf(99),
        )
        val summary = SemanticScreenBuilder.build(snap, expectedPackage = "com.android.settings")
        assertEquals(WindowMatchStatus.EXACT_TARGET, summary.windowMatchStatus)
        assertEquals("com.android.settings", summary.capturedPackage)
        assertTrue(summary.formattedText.contains("Battery"))
        assertFalse(summary.formattedText.contains("10:42"))
        assertFalse(summary.formattedText.contains("5G"))
    }

    @Test
    fun preservesInteractiveSystemDialogWhenPresent() {
        val dialog = node(
            windowId = 50,
            className = "android.widget.FrameLayout",
            bounds = Bounds(100, 800, 1164, 1500),
            children = listOf(
                node(windowId = 50, text = "Allow access?", bounds = Bounds(150, 900, 1000, 1000)),
                node(windowId = 50, text = "Allow", className = "android.widget.Button", bounds = Bounds(700, 1300, 1000, 1420), clickable = true),
            ),
        )
        val snap = ScreenSnapshot(
            packageName = "com.android.permissioncontroller",
            displayWidth = 1264,
            displayHeight = 2780,
            roots = listOf(dialog),
            systemWindowIds = setOf(50),
        )
        val sel = SemanticScreenBuilder.selectTargetRoots(snap, expectedPackage = "com.android.settings")
        assertEquals(WindowMatchStatus.SYSTEM_DIALOG, sel.status)
        assertEquals(1, sel.roots.size)
    }

    // --- 2. Null / mismatched captured package detection ---

    @Test
    fun detectsMismatchedAndNullCapturedPackageHonestly() {
        val chatGptRoot = node(windowId = 1, text = "Ask anything", bounds = Bounds(0, 200, 1264, 2400))
        val snap = ScreenSnapshot(
            packageName = BridgeConstants.CHATGPT_PACKAGE,
            displayWidth = 1264,
            displayHeight = 2780,
            roots = listOf(chatGptRoot),
        )
        val summary = SemanticScreenBuilder.build(snap, expectedPackage = "com.android.settings")
        assertEquals(WindowMatchStatus.MISMATCH, summary.windowMatchStatus)
        assertEquals(0, summary.returnedNodes)
        val state = BridgeScreenState(
            packageName = summary.capturedPackage,
            displayWidth = 1264,
            displayHeight = 2780,
            nodeCount = summary.totalCapturedNodes,
            compressedText = summary.formattedText,
            structuralHash = 0,
            snapshot = snap,
            backend = ExecutionBackend.ACCESSIBILITY,
            semanticSummary = summary,
        )
        val v = ActionVerifier.verify(
            BridgeCommand("LUIMAS_V1", "i1", "inspect_screen"),
            BridgeAction.INSPECT_SCREEN,
            BridgeActionOutcome(true, ExecutionBackend.ACCESSIBILITY, "read"),
            null,
            state,
        )
        assertEquals(VerificationVerdict.FAILED, v.verdict)
        assertEquals(VerificationStage.FAILED, v.stage)

        val empty = SemanticScreenBuilder.build(null, expectedPackage = "com.android.settings")
        assertEquals(WindowMatchStatus.EMPTY, empty.windowMatchStatus)
        assertNull(empty.capturedPackage)
    }

    // --- 3. Semantic element beyond 200 empty container nodes preserved without mid-line cut ---

    @Test
    fun preservesBatteryEntryBeyond200EmptyLayoutContainersAndNeverCutsMidLine() {
        // Wrap Battery deep inside 220 empty layout containers (simulating OxygenOS 16 Settings).
        val items = listOf(
            "Sound & vibration", "Notifications & Quick Settings", "Security and privacy",
            "Safety & emergency", "Location", "Digital Wellbeing & parental controls",
            "Apps", "Battery", "Accessibility & convenience", "OnePlus AI",
            "System & update", "About device",
        ).mapIndexed { i, title ->
            node(
                windowId = 1,
                path = listOf(i),
                className = "android.widget.LinearLayout",
                bounds = Bounds(0, 200 + i * 160, 1264, 340 + i * 160),
                clickable = true,
                children = listOf(
                    node(windowId = 1, path = listOf(i, 0), text = title, bounds = Bounds(60, 230 + i * 160, 900, 310 + i * 160)),
                ),
            )
        }
        var deep: UiNode = node(windowId = 1, className = "androidx.recyclerview.widget.RecyclerView", bounds = Bounds(0, 180, 1264, 2700), scrollable = true, moreAfter = true, children = items)
        repeat(220) {
            deep = node(windowId = 1, className = "android.widget.FrameLayout", bounds = Bounds(0, 180, 1264, 2700), children = listOf(deep))
        }
        val snap = ScreenSnapshot("com.android.settings", 1264, 2780, listOf(deep))
        val summary = SemanticScreenBuilder.build(snap, expectedPackage = "com.android.settings", maxElements = 80, maxChars = 1_800)

        assertTrue("Expected >220 raw nodes, got ${summary.totalCapturedNodes}", summary.totalCapturedNodes > 220)
        assertTrue(summary.semanticNodes >= 12)
        assertTrue("Preview must include Battery: ${summary.formattedText}", summary.formattedText.contains("Battery"))
        assertTrue(summary.hasScrollMore)
        // Verify every line is complete (balanced quotes if element line).
        summary.formattedText.lines().filter { it.startsWith("[") }.forEach { line ->
            val quotes = line.count { it == '"' }
            assertEquals("Line truncated mid-quote: $line", 2, quotes)
        }
    }

    // --- 4. Actionable parent lookup ---

    @Test
    fun findSemanticNodeClimbsToClickableParentRow() {
        val textChild = node(windowId = 1, path = listOf(0, 0), text = "Battery", bounds = Bounds(80, 1200, 400, 1280), clickable = false)
        val row = node(windowId = 1, path = listOf(0), className = "android.widget.LinearLayout", bounds = Bounds(0, 1180, 1264, 1320), clickable = true, children = listOf(textChild))
        val resolved = SemanticScreenBuilder.findSemanticNode(listOf(row), targetText = "Battery")
        assertEquals(row, resolved)
    }

    // --- 5 & 6. Calculator state persistence failure & native keypad planning/evaluation ---

    @Test
    fun keypadPlannerEvaluates256Times48AndMatchesFormattedResult() {
        assertEquals("12288", KeypadPlanner.evaluateArithmetic("256*48"))
        assertEquals("12288", KeypadPlanner.evaluateArithmetic("256 × 48"))
        assertEquals("0.15", KeypadPlanner.evaluateArithmetic("3/20"))
        assertNull(KeypadPlanner.evaluateArithmetic("256*48; rm -rf /"))
        assertFalse(KeypadPlanner.isValidExpression("2+2 && reboot"))

        val seq = KeypadPlanner.planSequence("256*48", clearFirst = true, pressEquals = true)
        assertNotNull(seq)
        assertEquals(
            listOf(
                KeypadToken.CLEAR, KeypadToken.D2, KeypadToken.D5, KeypadToken.D6,
                KeypadToken.MULTIPLY, KeypadToken.D4, KeypadToken.D8, KeypadToken.EQUALS,
            ),
            seq,
        )
        assertTrue(KeypadPlanner.screenContainsNumericResult("Result: 12,288", "12288"))
        assertFalse(KeypadPlanner.screenContainsNumericResult("Result: 0.15", "12288"))

        val eqEl = SemanticElement(1, "Button", "=", contentDesc = "equals", resourceId = "com.oneplus.calculator:id/eq", bounds = Bounds(900, 2200, 1150, 2400), clickable = true)
        val mulEl = SemanticElement(2, "Button", "×", contentDesc = "multiply", resourceId = "com.oneplus.calculator:id/op_mul", bounds = Bounds(900, 1500, 1150, 1700), clickable = true)
        assertEquals(eqEl, KeypadPlanner.findKeypadElement(listOf(eqEl, mulEl), KeypadToken.EQUALS))
        assertEquals(mulEl, KeypadPlanner.findKeypadElement(listOf(eqEl, mulEl), KeypadToken.MULTIPLY))
    }

    @Test
    fun verifierFailsCalculatorSequenceWhenStateDidNotPersist() {
        val cmd = BridgeCommand("LUIMAS_V1", "calc1", "enter_keypad_sequence", buildJsonObject { put("expression", "256*48") })
        val staleOut = BridgeActionOutcome(
            ok = true,
            backend = ExecutionBackend.ACCESSIBILITY,
            message = "Pressed keys",
            data = mapOf("expected_result" to "12288", "observed_result" to "0.15", "result_verified" to "false", "state_persisted" to "false"),
        )
        val staleAfter = BridgeScreenState("com.oneplus.calculator", 1264, 2780, 30, "3÷20\n0.15", 1, null, ExecutionBackend.ACCESSIBILITY)
        val failed = ActionVerifier.verify(cmd, BridgeAction.ENTER_KEYPAD_SEQUENCE, staleOut, null, staleAfter)
        assertEquals(VerificationVerdict.FAILED, failed.verdict)
        assertEquals(VerificationStage.FAILED, failed.stage)

        val goodOut = staleOut.copy(data = mapOf("expected_result" to "12288", "observed_result" to "12288", "result_verified" to "true", "state_persisted" to "true"))
        val goodAfter = staleAfter.copy(compressedText = "256×48\n12,288")
        val ok = ActionVerifier.verify(cmd, BridgeAction.ENTER_KEYPAD_SEQUENCE, goodOut, null, goodAfter)
        assertEquals(VerificationVerdict.VERIFIED, ok.verdict)
        assertEquals(VerificationStage.TARGET_STATE_ACHIEVED, ok.stage)
    }

    // --- 7. Installed app resolver ---

    @Test
    fun resolvesActualInstalledPackageNamesWithoutGuessing() {
        val catalog = listOf(
            InstalledAppEntry("Calculator", "com.oneplus.calculator"),
            InstalledAppEntry("Settings", "com.android.settings"),
            InstalledAppEntry("Chrome", "com.android.chrome"),
            InstalledAppEntry("Gmail", "com.google.android.gm"),
        )
        val calc = BridgeAppResolver.resolveFromCatalog("calculator", catalog)
        assertTrue(calc is AppResolveResult.Exact)
        assertEquals("com.oneplus.calculator", (calc as AppResolveResult.Exact).app.packageName)

        val alias = BridgeAppResolver.resolveFromCatalog("calc", catalog)
        assertEquals("com.oneplus.calculator", (alias as AppResolveResult.Exact).app.packageName)

        val relevant = BridgeAppResolver.findRelevantInCatalog("Open Calculator and calculate 256*48", catalog)
        assertEquals(1, relevant.size)
        assertEquals("com.oneplus.calculator", relevant.first().packageName)
        assertTrue(BridgeAppResolver.formatPromptHint(relevant).contains("com.oneplus.calculator"))

        val ambig = BridgeAppResolver.resolveFromCatalog(
            "camera",
            listOf(InstalledAppEntry("Camera", "com.oneplus.camera"), InstalledAppEntry("Camera", "com.example.cam")),
        )
        assertTrue(ambig is AppResolveResult.Ambiguous)
    }

    // --- 8 & 9. Composer EMPTY_FIELD and PARTIAL_MATCH detection ---

    @Test
    fun detectsEmptyAndPartialComposerTextForRecovery() {
        val prompt = "LUIMAS_REQ req_3_abcd Open Chrome and search population of India."
        assertEquals(TextVerificationStatus.EMPTY_FIELD, ChatGPTNodeInspector.compareComposerText("", "Ask anything", prompt))
        assertEquals(TextVerificationStatus.EMPTY_FIELD, ChatGPTNodeInspector.compareComposerText("Ask anything", "Ask anything", prompt))
        assertEquals(TextVerificationStatus.PARTIAL_MATCH, ChatGPTNodeInspector.compareComposerText(prompt.take(25), "Ask anything", prompt))
        assertEquals(TextVerificationStatus.EXACT_MATCH, ChatGPTNodeInspector.compareComposerText(prompt, "Ask anything", prompt))
    }

    // --- 10. Duplicate-send prevention ---

    @Test
    fun probeInChatPreventsDuplicateRetryAndSend() {
        val prompt = "LUIMAS_REQ req_3_abcd Open Chrome and search population of India."
        val msg = ChatMessageCandidate(ChatMessageRole.USER, prompt, node(text = prompt), 0.9f, "user")
        val insp = ChatGPTInspection(
            isChatGPTForeground = true,
            totalNodeCount = 10,
            inputField = null,
            sendButton = null,
            stopButton = null,
            voiceModeIndicators = emptyList(),
            isVoiceModeLikely = false,
            isStreamingLikely = false,
            messages = listOf(msg),
            lastAssistantMessage = null,
            lastUserMessage = msg,
            notes = emptyList(),
        )
        assertTrue(ChatGPTNodeInspector.isProbeVisibleInChat(insp, prompt))
    }

    // --- 11. Browser search verification stages ---

    @Test
    fun browserSearchDistinguishesDispatchedUiChangedAndTargetAchieved() {
        val cmd = BridgeCommand("LUIMAS_V1", "s1", "search_web", buildJsonObject { put("query", "population of India") })
        val okOut = BridgeActionOutcome(true, ExecutionBackend.NONE, "dispatched")
        val before = BridgeScreenState("ai.luimas.assistant", 1264, 2780, 10, "Luimas", 1, null, ExecutionBackend.ACCESSIBILITY)
        val chromeLoading = BridgeScreenState("com.android.chrome", 1264, 2780, 10, "New tab", 2, null, ExecutionBackend.ACCESSIBILITY)
        val chromeResults = BridgeScreenState("com.android.chrome", 1264, 2780, 40, "population of India - 1.4 billion", 3, null, ExecutionBackend.ACCESSIBILITY)

        assertEquals(VerificationStage.DISPATCHED, ActionVerifier.verify(cmd, BridgeAction.SEARCH_WEB, okOut, before, before).stage)
        assertEquals(VerificationStage.UI_CHANGED, ActionVerifier.verify(cmd, BridgeAction.SEARCH_WEB, okOut, before, chromeLoading).stage)
        assertEquals(VerificationStage.TARGET_STATE_ACHIEVED, ActionVerifier.verify(cmd, BridgeAction.SEARCH_WEB, okOut, before, chromeResults).stage)
    }

    // --- 12. scroll_and_click schema & verification ---

    @Test
    fun scrollAndClickValidatesAndVerifiesDestinationChange() {
        val okJson = """{"protocol":"LUIMAS_V1","task_id":"sc1","action":"scroll_and_click","parameters":{"target_text":"Battery","direction":"down","max_scrolls":4}}"""
        assertTrue(CommandParser.parseFirst(okJson) is CommandParseResult.Success)
        val badJson = """{"protocol":"LUIMAS_V1","task_id":"sc2","action":"scroll_and_click","parameters":{"max_scrolls":12}}"""
        assertTrue(CommandParser.parseFirst(badJson) is CommandParseResult.Rejected)

        val cmd = (CommandParser.parseFirst(okJson) as CommandParseResult.Success).command
        val before = BridgeScreenState("com.android.settings", 1264, 2780, 20, "Apps\nSound", 1, null, ExecutionBackend.ACCESSIBILITY)
        val after = BridgeScreenState("com.android.settings", 1264, 2780, 20, "Battery usage\n95%", 2, null, ExecutionBackend.ACCESSIBILITY)
        val out = BridgeActionOutcome(true, ExecutionBackend.ACCESSIBILITY, "clicked Battery", data = mapOf("clicked" to "true", "scrolls_performed" to "1"))
        val v = ActionVerifier.verify(cmd, BridgeAction.SCROLL_AND_CLICK, out, before, after)
        assertEquals(VerificationVerdict.VERIFIED, v.verdict)
        assertEquals(VerificationStage.TARGET_STATE_ACHIEVED, v.stage)
    }

    // --- 13. AdaptiveBudget extension, hard limit, timeout & no-progress ---

    @Test
    fun adaptiveBudgetExtendsOnProgressAndEnforcesHardMaxTimeoutAndNoProgress() {
        var now = 0L
        val b = AdaptiveBudget(initialSteps = 4, hardMaxSteps = 8, extensionStep = 2, maxNoProgressSteps = 3, overallTimeoutMs = 10_000L) { now }
        assertTrue(b.recordStep(madeProgress = true)) // 1/4
        assertTrue(b.recordStep(madeProgress = true)) // 2/4
        assertTrue(b.recordStep(madeProgress = true)) // 3/4 -> extends to 6
        assertEquals(6, b.currentLimit)
        assertEquals(1, b.extensionsUsed)
        assertTrue(b.recordStep(madeProgress = true)) // 4/6
        assertTrue(b.recordStep(madeProgress = true)) // 5/6 -> extends to 8 (hardMax)
        assertEquals(8, b.currentLimit)
        assertTrue(b.recordStep(madeProgress = true)) // 6/8
        assertTrue(b.recordStep(madeProgress = true)) // 7/8
        assertFalse(b.recordStep(madeProgress = true)) // 8/8 -> stop at hardMax

        val noProg = AdaptiveBudget(initialSteps = 6, hardMaxSteps = 10, maxNoProgressSteps = 2)
        assertTrue(noProg.recordStep(madeProgress = false))
        assertFalse(noProg.recordStep(madeProgress = false))

        var t = 0L
        val timed = AdaptiveBudget(initialSteps = 6, overallTimeoutMs = 1_000L) { t }
        t = 1_500L
        assertFalse(timed.recordStep(madeProgress = true))
    }

    // --- 14. execute_batch validation (no nested batches, no duplicate IDs, no shell) ---

    @Test
    fun executeBatchValidatesSubCommandsAndRejectsNestedOrForbidden() {
        val valid = """{"protocol":"LUIMAS_V1","task_id":"b1","action":"execute_batch","parameters":{"steps":[{"protocol":"LUIMAS_V1","task_id":"s1","action":"open_app","parameters":{"package":"com.oneplus.calculator"}},{"protocol":"LUIMAS_V1","task_id":"s2","action":"enter_keypad_sequence","parameters":{"expression":"256*48"}}]}}"""
        assertTrue(CommandParser.parseFirst(valid) is CommandParseResult.Success)

        val nested = """{"protocol":"LUIMAS_V1","task_id":"b2","action":"execute_batch","parameters":{"steps":[{"protocol":"LUIMAS_V1","task_id":"s1","action":"execute_batch","parameters":{"steps":[]}}]}}"""
        assertTrue(CommandParser.parseFirst(nested) is CommandParseResult.Rejected)

        val forbidden = """{"protocol":"LUIMAS_V1","task_id":"b3","action":"execute_batch","parameters":{"steps":[{"protocol":"LUIMAS_V1","task_id":"s1","action":"shell","parameters":{}}]}}"""
        assertTrue(CommandParser.parseFirst(forbidden) is CommandParseResult.Rejected)

        val dupIds = """{"protocol":"LUIMAS_V1","task_id":"b4","action":"execute_batch","parameters":{"steps":[{"protocol":"LUIMAS_V1","task_id":"same","action":"noop"},{"protocol":"LUIMAS_V1","task_id":"same","action":"go_back"}]}}"""
        assertEquals("DUPLICATE_TASK_ID", (CommandParser.parseFirst(dupIds) as CommandParseResult.Rejected).errorCode)
    }

    // --- 15. Shizuku semantic XML parsing ---

    @Test
    fun shizukuXmlParserProducesStructuredSemanticSummaryAndExcludesSystemUi() {
        val xml = """
            <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
            <hierarchy rotation="0">
              <node package="com.android.systemui" class="android.widget.TextView" text="09:15" bounds="[0,0][200,80]" clickable="false" enabled="true" />
              <node package="com.android.settings" class="android.widget.TextView" text="Battery" resource-id="android:id/title" bounds="[80,1200][500,1280]" clickable="true" enabled="true" />
            </hierarchy>
        """.trimIndent()
        val parsed = SemanticScreenBuilder.parseUiAutomatorXml(xml, expectedPackage = "com.android.settings", displayWidth = 1264, displayHeight = 2780)
        assertEquals(WindowMatchStatus.EXACT_TARGET, parsed.windowMatchStatus)
        assertEquals("com.android.settings", parsed.capturedPackage)
        assertTrue(parsed.formattedText.contains("Battery"))
        assertFalse(parsed.formattedText.contains("09:15"))
    }

    // --- 16. TaskSessionManager failActive vs completeActive ---

    @Test
    fun failedSessionIsNeverMarkedCompletedAndRejectsFurtherCommands() {
        val mgr = TaskSessionManager()
        mgr.startSession("Test fail", userAuthorized = true, maxSteps = 5)
        val cmd = BridgeCommand("LUIMAS_V1", "x1", "open_app", buildJsonObject { put("package", "com.android.settings") })
        assertTrue(mgr.admitCommand(cmd) is AdmissionResult.Accepted)
        val failed = mgr.failActive("EMPTY_FIELD")!!
        assertTrue(failed.failed)
        assertFalse(failed.completed)
        assertFalse(failed.isActive)
        assertEquals(1, failed.stepsExecuted)

        // completeActive must NOT overwrite a failed session!
        val afterCompleteAttempt = mgr.completeActive()!!
        assertTrue(afterCompleteAttempt.failed)
        assertFalse(afterCompleteAttempt.completed)
        assertTrue(mgr.admitCommand(BridgeCommand("LUIMAS_V1", "x2", "noop")) is AdmissionResult.Rejected)
    }

    // --- 17. Target-app restoration policy ---

    @Test
    fun requiresTargetAppIncludesNewDeviceScopedActions() {
        assertTrue(AutonomousBridgeLoop.requiresTargetApp(BridgeAction.SCROLL_AND_CLICK))
        assertTrue(AutonomousBridgeLoop.requiresTargetApp(BridgeAction.ENTER_KEYPAD_SEQUENCE))
        // Batches must restore an active target before executing nested UI actions.
        assertTrue(AutonomousBridgeLoop.requiresTargetApp(BridgeAction.EXECUTE_BATCH))
    }

    // --- 18. SecurityManager confirmation & emergency stop for new actions ---

    @Test
    fun securityManagerGatesScrollAndClickKeypadAndEmergencyStop() {
        val sm = SecurityManager()
        val session = TaskSession("s22", "test", userAuthorized = true)

        val sensitiveScroll = BridgeCommand("LUIMAS_V1", "sc", "scroll_and_click", buildJsonObject { put("target_text", "Confirm booking") })
        assertTrue(sm.evaluateCommand(sensitiveScroll, BridgeAction.SCROLL_AND_CLICK, session, "com.example.app") is SecurityDecision.RequiresConfirmation)

        val badKeypad = BridgeCommand("LUIMAS_V1", "kp", "enter_keypad_sequence", buildJsonObject { put("expression", "rm -rf") })
        assertTrue(sm.evaluateCommand(badKeypad, BridgeAction.ENTER_KEYPAD_SEQUENCE, session, "com.oneplus.calculator") is SecurityDecision.Denied)

        sm.triggerEmergencyStop("stop")
        val okKeypad = BridgeCommand("LUIMAS_V1", "kp2", "enter_keypad_sequence", buildJsonObject { put("expression", "256*48") })
        assertEquals("EMERGENCY_STOPPED", (sm.evaluateCommand(okKeypad, BridgeAction.ENTER_KEYPAD_SEQUENCE, session, "com.oneplus.calculator") as SecurityDecision.Denied).errorCode)
    }

    // --- 19. T11 ChatGPT diagnostic probe regression ---

    @Test
    fun existingT11DiagnosticProbeAndUniqueProbeHelperRemainValid() {
        assertTrue(ChatGPTNodeInspector.isDiagProbeText(BridgeConstants.DIAG_PROBE_MESSAGE))
        val unique = BridgeConstants.buildDiagProbeMessage("diag_p22_01")
        assertTrue(ChatGPTNodeInspector.isDiagProbeText(unique))
        assertTrue(unique.contains("diag_p22_01"))
        val expectedReply = """{"protocol":"LUIMAS_V1","task_id":"diag_p22_01","action":"noop","parameters":{"reason":"ok"}}"""
        assertTrue(CommandParser.parseFirst(expectedReply) is CommandParseResult.Success)
    }
}
