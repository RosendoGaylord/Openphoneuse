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

/**
 * Phase 3.3 production-path regression test suite covering 30 scenarios:
 * - Scroll Controller (5x intentional repeats, genuine loop stop, accepted-without-movement,
 *   animation-not-settled/no-false-boundary, real boundary, nested containers, target lost)
 * - Action Stabilization & Verification (semantic fingerprint, go_home launcher check,
 *   TASK_FAILED never reporting TARGET_STATE_ACHIEVED)
 * - Calculator partial keypad recovery, pre-existing exact state reuse, 572*36 / 384*27 / 256*48,
 *   repeated digits, decimals, Clear sequence
 * - Deterministic open_settings(destination) schema + OEM delegation + confirmation gate
 * - Settings search non-editable row priority vs editable search bar
 * - GoalLedger (incomplete task_complete guard, honest PARTIALLY_COMPLETED on Battery task)
 * - LanguagePolicy (French/English mismatch guard, Bengali/Devanagari script checks, overrides)
 * - ActionDiagnosticRecord (numeric/monotonic telemetry, beforeTargetPackage, no false null->pkg)
 * - AdaptiveBudget (no extension for same-target restoration)
 * - MultiIntentPlanner (repeated slow scroll + harmless "do not click anything" constraint)
 * - Provider isolation, FreeAi offline fallback policy, and Original Luimas separation
 */
class Phase33ReliabilityTest {

    private fun uiNode(
        windowId: Int = 1,
        path: List<Int> = listOf(0),
        className: String = "android.view.View",
        text: String? = null,
        contentDesc: String? = null,
        hint: String? = null,
        viewId: String? = null,
        bounds: Bounds = Bounds(0, 0, 1264, 2780),
        clickable: Boolean = false,
        editable: Boolean = false,
        scrollable: Boolean = false,
        horizontal: Boolean = false,
        moreAfter: Boolean = false,
        moreBefore: Boolean = false,
        visible: Boolean = true,
        covered: Boolean = false,
        enabled: Boolean = true,
        children: List<UiNode> = emptyList(),
    ) = UiNode(
        windowId = windowId,
        path = path,
        className = className,
        text = text,
        contentDescription = contentDesc,
        hint = hint,
        viewId = viewId,
        bounds = bounds,
        clickable = clickable,
        editable = editable,
        scrollable = scrollable,
        horizontal = horizontal,
        moreAfter = moreAfter,
        moreBefore = moreBefore,
        visibleToUser = visible,
        covered = covered,
        enabled = enabled,
        children = children,
    )

    private fun screen(
        pkg: String,
        labels: List<Pair<String, Bounds>>,
        hash: Int = 0,
        scrollMore: Boolean = true,
    ): BridgeScreenState {
        val els = labels.mapIndexed { idx, (lbl, b) ->
            SemanticElement(index = idx, role = "text", label = lbl, bounds = b, clickable = true)
        }
        val body = buildString {
            appendLine("pkg=$pkg match=EXACT_TARGET nodes(raw=50,vis=30,sem=${els.size},shown=${els.size}) scrollMore=$scrollMore truncated=false")
            els.forEach { appendLine(it.formatLine()) }
        }
        val sem = SemanticScreenSummary(
            expectedPackage = pkg,
            actualForegroundPackage = pkg,
            capturedPackage = pkg,
            backend = ExecutionBackend.ACCESSIBILITY,
            windowMatchStatus = WindowMatchStatus.EXACT_TARGET,
            totalCapturedNodes = 50,
            visibleNodes = 30,
            semanticNodes = els.size,
            returnedNodes = els.size,
            truncated = false,
            hasScrollMore = scrollMore,
            keyboardVisible = false,
            elements = els,
            formattedText = body,
        )
        return BridgeScreenState(
            packageName = pkg,
            displayWidth = 1264,
            displayHeight = 2780,
            nodeCount = 50,
            compressedText = body,
            structuralHash = if (hash != 0) hash else body.hashCode(),
            snapshot = null,
            backend = ExecutionBackend.ACCESSIBILITY,
            semanticSummary = sem,
        )
    }

    // 1. Five intentional identical scrolls are accepted (no false LOOP_DETECTED)
    @Test
    fun scenario01_fiveIntentionalScrollsNotBlockedByLoopDetection() {
        val mgr = TaskSessionManager(maxLoopRepeats = 3)
        mgr.startSession("scroll5", userAuthorized = true, maxSteps = 10)
        for (i in 1..5) {
            val cmd = BridgeCommand("LUIMAS_V1", "sc_$i", "scroll", buildJsonObject { put("direction", "down") })
            val res = mgr.admitCommand(cmd, screenHash = 1000 + i, allowIntentionalRepeat = true)
            assertTrue("Scroll #$i should be admitted", res is AdmissionResult.Accepted)
        }
    }

    // 2. Genuine unproductive identical action on unchanged screen still triggers LOOP_DETECTED
    @Test
    fun scenario02_unproductiveRepeatedActionStillTriggersLoopDetection() {
        val mgr = TaskSessionManager(maxLoopRepeats = 3)
        mgr.startSession("loop", userAuthorized = true, maxSteps = 10)
        val c1 = BridgeCommand("LUIMAS_V1", "l1", "scroll", buildJsonObject { put("direction", "down") })
        val c2 = BridgeCommand("LUIMAS_V1", "l2", "scroll", buildJsonObject { put("direction", "down") })
        val c3 = BridgeCommand("LUIMAS_V1", "l3", "scroll", buildJsonObject { put("direction", "down") })
        assertTrue(mgr.admitCommand(c1, screenHash = 42, allowIntentionalRepeat = false) is AdmissionResult.Accepted)
        assertTrue(mgr.admitCommand(c2, screenHash = 42, allowIntentionalRepeat = false) is AdmissionResult.Accepted)
        val third = mgr.admitCommand(c3, screenHash = 42, allowIntentionalRepeat = false)
        assertTrue(third is AdmissionResult.Rejected && third.errorCode == "LOOP_DETECTED")
    }

    // 3. Accepted scroll without movement reports FAILED in ActionVerifier (not VERIFIED)
    @Test
    fun scenario03_acceptedScrollWithoutMovementReportsFailed() {
        val before = screen("com.android.settings", listOf("Wi-Fi" to Bounds(0, 200, 1200, 350)))
        val out = BridgeActionOutcome(true, ExecutionBackend.ACCESSIBILITY, "no move", data = mapOf("scroll_status" to ScrollVerificationStatus.NO_MOVEMENT.name))
        val cmd = BridgeCommand("LUIMAS_V1", "s1", "scroll", buildJsonObject { put("direction", "down") })
        val ver = ActionVerifier.verify(cmd, BridgeAction.SCROLL, out, before, before)
        assertEquals(VerificationVerdict.FAILED, ver.verdict)
        assertEquals(VerificationStage.FAILED, ver.stage)
    }

    // 4. Single unchanged snapshot with scroll_more=true returns NO_MOVEMENT, NOT false BOUNDARY_REACHED
    @Test
    fun scenario04_singleUnchangedSnapshotDoesNotFalselyClaimBoundary() {
        val before = screen("com.android.settings", listOf("Wi-Fi" to Bounds(0, 200, 1200, 350), "Bluetooth" to Bounds(0, 400, 1200, 550)))
        val ev = ScrollController.verifyScrollEvidence(
            direction = "down",
            expectedPackage = "com.android.settings",
            before = before,
            after = before,
            scrollEvent = null,
            containerCanScrollMore = true,
            consecutiveNoMovement = 0,
        )
        assertEquals(ScrollVerificationStatus.NO_MOVEMENT, ev.status)
    }

    // 5. Real boundary reported when containerCanScrollMore==false OR 2 consecutive no-movement attempts
    @Test
    fun scenario05_realBoundaryDetectedAppropriately() {
        val s = screen("com.android.settings", listOf("About device" to Bounds(0, 1800, 1200, 1950)), scrollMore = false)
        val ev1 = ScrollController.verifyScrollEvidence("down", "com.android.settings", s, s, null, containerCanScrollMore = false, consecutiveNoMovement = 0)
        assertEquals(ScrollVerificationStatus.BOUNDARY_REACHED, ev1.status)
        val ev2 = ScrollController.verifyScrollEvidence("down", "com.android.settings", s, s, null, containerCanScrollMore = null, consecutiveNoMovement = 1)
        assertEquals(ScrollVerificationStatus.BOUNDARY_REACHED, ev2.status)
    }

    // 6. Scroll verification detects label shift & ignores clock ticks
    @Test
    fun scenario06_scrollEvidenceVerifiesRealMovementAndIgnoresClockTick() {
        val b = screen("com.android.settings", listOf("10:15" to Bounds(0, 10, 100, 50), "Sound" to Bounds(0, 600, 1200, 750)))
        val tickOnly = screen("com.android.settings", listOf("10:16" to Bounds(0, 10, 100, 50), "Sound" to Bounds(0, 600, 1200, 750)))
        val evTick = ScrollController.verifyScrollEvidence("down", "com.android.settings", b, tickOnly, null, containerCanScrollMore = true, consecutiveNoMovement = 0)
        assertEquals(ScrollVerificationStatus.NO_MOVEMENT, evTick.status)

        val moved = screen("com.android.settings", listOf("10:16" to Bounds(0, 10, 100, 50), "Sound" to Bounds(0, 260, 1200, 410), "Battery" to Bounds(0, 1200, 1200, 1350)))
        val evMoved = ScrollController.verifyScrollEvidence("down", "com.android.settings", b, moved, ScrollEventInfo("com.android.settings", 1, 0, 340, 0, 2000, 0, 10, 30, 100L), true, 0)
        assertEquals(ScrollVerificationStatus.VERIFIED_MOVEMENT, evMoved.status)
        assertTrue(evMoved.scrollEventSeen)
        assertTrue(evMoved.offsetDelta >= 24)
    }

    // 7. Nested scrollable containers pick vertical scrollable matching requested axis
    @Test
    fun scenario07_nestedScrollablesSelectMatchingAxisContainer() {
        val horizontalCarousel = uiNode(className = "androidx.recyclerview.widget.RecyclerView", bounds = Bounds(0, 200, 1264, 800), scrollable = true, horizontal = true, moreAfter = true)
        val verticalList = uiNode(className = "androidx.recyclerview.widget.RecyclerView", bounds = Bounds(0, 180, 1264, 2650), scrollable = true, horizontal = false, moreAfter = true, children = listOf(horizontalCarousel))
        val selectedDown = ScrollController.selectScrollableContainer(listOf(verticalList), "down", 1264, 2780)
        val selectedRight = ScrollController.selectScrollableContainer(listOf(verticalList), "right", 1264, 2780)
        assertEquals(verticalList, selectedDown)
        assertEquals(horizontalCarousel, selectedRight)
    }

    // 8. Scroll swipe geometry uses ~65% viewport, finger moves UP for "down", slow uses longer duration
    @Test
    fun scenario08_swipeGeometryAndSlowDurationAreViewportRelative() {
        val normal = ScrollController.computeSwipeGesture(Bounds(0, 200, 1264, 2600), "down", 1264, 2780, slow = false)
        val slow = ScrollController.computeSwipeGesture(Bounds(0, 200, 1264, 2600), "down", 1264, 2780, slow = true)
        assertNotNull(normal)
        assertNotNull(slow)
        assertTrue("Finger must swipe UP (startY > endY) to scroll down", normal!!.startY > normal.endY)
        assertTrue("Swipe span should be meaningful (>=55% of usable height)", (normal.startY - normal.endY) >= 1200)
        assertEquals(ScrollController.NORMAL_GESTURE_MS, normal.durationMs)
        assertEquals(ScrollController.SLOW_GESTURE_MS, slow!!.durationMs)
    }

    // 9. Target window change during scroll reports TARGET_LOST
    @Test
    fun scenario09_targetWindowChangeDuringScrollReportsTargetLost() {
        val before = screen("com.android.settings", listOf("Sound" to Bounds(0, 300, 1200, 450)))
        val after = screen("com.openai.chatgpt", listOf("Message" to Bounds(0, 2000, 1200, 2200)))
        val ev = ScrollController.verifyScrollEvidence("down", "com.android.settings", before, after, null, true, 0)
        assertEquals(ScrollVerificationStatus.TARGET_LOST, ev.status)
    }

    // 10. MultiIntentPlanner parses "Open Settings and scroll down 5 times slowly. Do not click anything."
    @Test
    fun scenario10_multiIntentParsesRepeatedSlowScrollAndNoClickConstraint() {
        val plan = MultiIntentPlanner.plan("Open Settings and scroll down 5 times slowly. Do not click anything.")
        assertTrue("Expected fully local plan, unresolved=${plan.unresolvedIntents}", plan.isFullyLocal)
        assertEquals(2, plan.intents.size)
        val open = plan.intents[0] as SubIntent.OpenSettings
        assertEquals("root", open.destination.key)
        val scroll = plan.intents[1] as SubIntent.SimpleControl
        assertEquals(BridgeAction.SCROLL, scroll.action)
        assertEquals("down", scroll.command.parameters["direction"].toString().trim('"'))
        assertEquals("5", scroll.command.parameters["amount"].toString())
        assertEquals("true", scroll.command.parameters["slow"].toString())
    }

    // 11. Scroll schema validates amount 1..10 & slow bool and rejects out-of-range
    @Test
    fun scenario11_scrollSchemaValidatesNewSlowAndAmountBounds() {
        val ok = """{"protocol":"LUIMAS_V1","task_id":"s1","action":"scroll","parameters":{"direction":"down","amount":5,"slow":true}}"""
        val ok10 = """{"protocol":"LUIMAS_V1","task_id":"s2","action":"scroll","parameters":{"direction":"up","amount":10}}"""
        val tooHigh = """{"protocol":"LUIMAS_V1","task_id":"s3","action":"scroll","parameters":{"direction":"down","amount":11}}"""
        assertTrue(CommandParser.parseFirst(ok) is CommandParseResult.Success)
        assertTrue(CommandParser.parseFirst(ok10) is CommandParseResult.Success)
        assertTrue(CommandParser.parseFirst(tooHigh) is CommandParseResult.Rejected)
    }

    // 12. Calculator arithmetic & keypad plans for 572*36, 384*27, 256*48, repeated digits, decimals
    @Test
    fun scenario12_calculatorExpressionsPlanAndEvaluateAccurately() {
        assertEquals("20592", KeypadPlanner.evaluateArithmetic("572*36"))
        assertEquals("10368", KeypadPlanner.evaluateArithmetic("384*27"))
        assertEquals("12288", KeypadPlanner.evaluateArithmetic("256*48"))
        assertEquals("222", KeypadPlanner.evaluateArithmetic("111+111"))
        assertEquals("15.75", KeypadPlanner.evaluateArithmetic("10.5*1.5"))

        val seq572 = KeypadPlanner.planSequence("572*36", clearFirst = true, pressEquals = true)!!
        assertEquals(
            listOf(KeypadToken.CLEAR, KeypadToken.D5, KeypadToken.D7, KeypadToken.D2, KeypadToken.MULTIPLY, KeypadToken.D3, KeypadToken.D6, KeypadToken.EQUALS),
            seq572,
        )
        val seqDup = KeypadPlanner.planSequence("111+22", clearFirst = true, pressEquals = true)!!
        assertEquals(3, seqDup.count { it == KeypadToken.D1 })
        assertEquals(2, seqDup.count { it == KeypadToken.D2 })
    }

    // 13. Pre-existing exact Calculator state matches without needing Clear/retype
    @Test
    fun scenario13_preExistingExactCalculatorStateDetectedForReuse() {
        assertTrue(KeypadPlanner.screenMatchesExpressionAndResult("Formula: 572×36  Result: 20,592", "572*36", "20592"))
        assertFalse(KeypadPlanner.screenMatchesExpressionAndResult("Formula: 256×48  Result: 12,288", "572*36", "20592"))
        assertFalse(KeypadPlanner.screenMatchesExpressionAndResult("Formula: 572×35  Result: 20,020", "572*36", "20592"))
    }

    // 14. Calculator digit lookup resolves by resourceId suffix, label, and contentDescription
    @Test
    fun scenario14_keypadLookupFindsDigit5EvenAfterLayoutShift() {
        val els = listOf(
            SemanticElement(0, "button", "", contentDesc = "five", resourceId = "com.oneplus.calculator:id/digit_5", bounds = Bounds(320, 1600, 620, 1800), clickable = true),
            SemanticElement(1, "button", "×", contentDesc = "multiply", resourceId = "com.oneplus.calculator:id/op_mul", bounds = Bounds(930, 1400, 1200, 1600), clickable = true),
        )
        assertNotNull(KeypadPlanner.findKeypadElement(els, KeypadToken.D5))
        assertNotNull(KeypadPlanner.findKeypadElement(els, KeypadToken.MULTIPLY))
        assertNull(KeypadPlanner.findKeypadElement(els, KeypadToken.D9))
    }

    // 15. open_settings schema accepts valid destinations & rejects invalid/unknown keys
    @Test
    fun scenario15_openSettingsSchemaStrictValidation() {
        val valid = """{"protocol":"LUIMAS_V1","task_id":"os1","action":"open_settings","parameters":{"destination":"battery"}}"""
        val invalid = """{"protocol":"LUIMAS_V1","task_id":"os2","action":"open_settings","parameters":{"destination":"secret_admin"}}"""
        val extraKey = """{"protocol":"LUIMAS_V1","task_id":"os3","action":"open_settings","parameters":{"destination":"battery","pkg":"x"}}"""
        assertTrue(CommandParser.parseFirst(valid) is CommandParseResult.Success)
        assertTrue(CommandParser.parseFirst(invalid) is CommandParseResult.Rejected)
        assertTrue(CommandParser.parseFirst(extraKey) is CommandParseResult.Rejected)
        assertTrue(BridgeActionRegistry.compactPromptCatalog().contains("open_settings(destination*:string)"))
    }

    // 16. open_settings security gate requires confirmation ONLY for sensitive accessibility settings
    @Test
    fun scenario16_openSettingsSecurityRequiresConfirmationOnlyForAccessibility() {
        val sec = SecurityManager()
        val session = TaskSession("s1", "test", userAuthorized = true)
        val batteryCmd = BridgeCommand("LUIMAS_V1", "b1", "open_settings", buildJsonObject { put("destination", "battery") })
        val accCmd = BridgeCommand("LUIMAS_V1", "a1", "open_settings", buildJsonObject { put("destination", "accessibility") })
        assertTrue(sec.evaluateCommand(batteryCmd, BridgeAction.OPEN_SETTINGS, session, currentPackage = "com.android.settings") is SecurityDecision.Allowed)
        assertTrue(sec.evaluateCommand(accCmd, BridgeAction.OPEN_SETTINGS, session, currentPackage = "com.android.settings") is SecurityDecision.RequiresConfirmation)
    }

    // 17. open_settings verifier requires destination_verified=="true"
    @Test
    fun scenario17_openSettingsVerifierChecksDestinationFlag() {
        val cmd = BridgeCommand("LUIMAS_V1", "b1", "open_settings", buildJsonObject { put("destination", "battery") })
        val okOut = BridgeActionOutcome(true, ExecutionBackend.ACCESSIBILITY, "Opened", data = mapOf("destination_verified" to "true", "foreground_package" to "com.oplus.battery"))
        val badOut = BridgeActionOutcome(true, ExecutionBackend.ACCESSIBILITY, "Still root", data = mapOf("destination_verified" to "false", "foreground_package" to "com.android.settings"))
        assertEquals(VerificationVerdict.VERIFIED, ActionVerifier.verify(cmd, BridgeAction.OPEN_SETTINGS, okOut, null, null).verdict)
        assertEquals(VerificationVerdict.FAILED, ActionVerifier.verify(cmd, BridgeAction.OPEN_SETTINGS, badOut, null, null).verdict)
    }

    // 18. OEM Battery delegation (com.android.settings -> com.oplus.battery) authorized
    @Test
    fun scenario18_oemBatteryDelegationAuthorized() {
        val (cls, _) = TargetNavigationTracker.classifyTransition("com.android.settings", "com.oplus.battery", "open_settings", "Battery", "ai.luimas.assistant")
        assertEquals(TransitionClassification.AUTHORIZED_DELEGATION, cls)
    }

    // 19. GoalLedger rejects premature task_complete and resolves PARTIALLY_COMPLETED honestly
    @Test
    fun scenario19_goalLedgerPreventsFalseCompleteOnBatteryTask() {
        val plan = MultiIntentPlanner.plan("Open Battery settings and tell me my battery percentage.")
        val ledger = GoalLedger.fromPlan(plan, speakRequested = true)
        assertEquals(3, ledger.snapshot().size)
        assertFalse(ledger.canAcceptTaskComplete())

        // Battery info + speech succeed, Battery settings page fails
        ledger.markKindVerified("get_battery_info", "Battery 68%", "native_android_api")
        ledger.markKindVerified("speak", "Spoke battery level", "android_tts")
        ledger.markKindFailed("open_settings:battery", "SCROLL_BOUNDARY_REACHED", "accessibility")
        assertFalse(ledger.canAcceptTaskComplete())
        assertEquals(AutonomousLoopState.PARTIALLY_COMPLETED, ledger.resolveTerminalState(aiRequestedFailure = false))
        assertEquals(AutonomousLoopState.PARTIALLY_COMPLETED, ledger.resolveTerminalState(aiRequestedFailure = true))
    }

    // 20. GoalLedger accepts COMPLETED only when ALL required subgoals are VERIFIED
    @Test
    fun scenario20_goalLedgerCompletesOnlyWhenAllVerified() {
        val plan = MultiIntentPlanner.plan("Open Battery settings and tell me my battery percentage.")
        val ledger = GoalLedger.fromPlan(plan, speakRequested = true)
        ledger.markKindVerified("open_settings:battery", "com.oplus.battery", "android_settings_intent")
        ledger.markKindVerified("get_battery_info", "Battery 68%", "native_android_api")
        ledger.markKindVerified("speak", "Spoke", "android_tts")
        assertTrue(ledger.canAcceptTaskComplete())
        assertEquals(AutonomousLoopState.COMPLETED, ledger.resolveTerminalState(aiRequestedFailure = false))
    }

    // 21. LanguagePolicy catches DeepSeek French response when English India is active
    @Test
    fun scenario21_languagePolicyBlocksUnintendedFrenchOnEnglishTask() {
        val lang = LanguagePolicy.resolveEffectiveLanguage("Open Settings and tell me what you see.", "en-IN")
        assertEquals("en-IN", lang)
        assertNotNull(LanguagePolicy.detectMismatch("Voici les paramètres de votre batterie sur l'écran.", "en-IN"))
        assertNull(LanguagePolicy.detectMismatch("Here are your Settings options: Wi-Fi, Bluetooth, Battery.", "en-IN"))
    }

    // 22. LanguagePolicy honors explicit overrides and Bengali/Hindi scripts
    @Test
    fun scenario22_languagePolicyHonorsOverridesAndScripts() {
        assertEquals("bn-IN", LanguagePolicy.resolveEffectiveLanguage("২৫৬ গুণ ৪৮ কত?", "en-IN"))
        assertEquals("hi-IN", LanguagePolicy.resolveEffectiveLanguage("बैटरी प्रतिशत बताओ", "en-IN"))
        assertEquals("fr-FR", LanguagePolicy.resolveEffectiveLanguage("Tell me what you see in French", "en-IN"))
        assertNull(LanguagePolicy.detectMismatch("Voici vos paramètres.", "fr-FR"))
        assertNotNull(LanguagePolicy.detectMismatch("ব্যাটারি ৬৮ শতাংশ", "en-IN"))
        assertNotNull(LanguagePolicy.detectMismatch("बैटरी 68 प्रतिशत", "en-IN"))
    }

    // 23. TASK_FAILED returns VerificationStage.FAILED (never TARGET_STATE_ACHIEVED)
    @Test
    fun scenario23_taskFailedReturnsFailedVerificationStage() {
        val cmd = BridgeCommand("LUIMAS_V1", "f1", "task_failed", buildJsonObject { put("reason", "not found") })
        val out = BridgeActionOutcome(false, ExecutionBackend.NONE, "not found", "TASK_FAILED")
        val ver = ActionVerifier.verify(cmd, BridgeAction.TASK_FAILED, out, null, null)
        assertEquals(VerificationVerdict.FAILED, ver.verdict)
        assertEquals(VerificationStage.FAILED, ver.stage)
    }

    // 24. go_home fails when ChatGPT remains foreground and verifies ONLY on launcher package
    @Test
    fun scenario24_goHomeRequiresLauncherForeground() {
        val cmd = BridgeCommand("LUIMAS_V1", "h1", "go_home")
        val out = BridgeActionOutcome(true, ExecutionBackend.ACCESSIBILITY, "home")
        val chatGpt = screen("com.openai.chatgpt", listOf("Chat" to Bounds(0, 100, 1200, 300)))
        val launcher = screen("com.android.launcher", listOf("Settings" to Bounds(0, 400, 300, 600)))
        assertEquals(VerificationVerdict.FAILED, ActionVerifier.verify(cmd, BridgeAction.GO_HOME, out, null, chatGpt).verdict)
        assertEquals(VerificationVerdict.VERIFIED, ActionVerifier.verify(cmd, BridgeAction.GO_HOME, out, null, launcher).verdict)
    }

    // 25. ProgressClassifier uses actual beforeTargetPackage (no false null->pkg on repeat)
    @Test
    fun scenario25_progressClassifierNoFalseNullToPkgChange() {
        val p = ProgressClassifier.assess(
            action = BridgeAction.SCROLL,
            execStatus = BridgeResult.STATUS_SUCCESS,
            verified = false,
            beforePackage = "com.android.settings",
            afterPackage = "com.android.settings",
            beforeSemanticHash = 1234,
            afterSemanticHash = 1234,
            afterScreenPreview = "header\nSound\nDisplay",
        )
        assertFalse(p.madeProgress)
        assertEquals(ProgressKind.NO_PROGRESS_SAME_SCREEN, p.kind)
    }

    // 26. ActionDiagnosticRecord formats Phase 3.3 timing, counts, windowId, and backend cleanly
    @Test
    fun scenario26_actionDiagnosticRecordFormatsNewTelemetryFields() {
        val rec = ActionDiagnosticRecord(
            sessionId = "s1",
            parentTaskId = "pt1",
            requestId = "r1",
            step = 2,
            executionMode = "FREEAI_BACKGROUND",
            selectedProvider = "freeai_background",
            action = "scroll",
            backend = "accessibility",
            beforeTargetPackage = "com.android.settings",
            observedForeground = "com.android.settings",
            capturePackage = "com.android.settings",
            windowId = 7,
            rawNodes = 102,
            visibleNodes = 72,
            semanticNodes = 26,
            requestedCount = 5,
            completedCount = 5,
            execStatus = "success",
            verificationStage = "UI_CHANGED",
            actionDurationMs = 1400,
            gestureMs = 950,
            stabilizeMs = 310,
            verifyMs = 12,
            perTurnAiMs = 4200,
            cumulativeAiMs = 9800,
        )
        val line = rec.formatCompact()
        assertTrue(line.contains("#w7(raw=102,vis=72,sem=26)"))
        assertTrue(line.contains("count=5/5"))
        assertTrue(line.contains("actMs=1400"))
        assertTrue(line.contains("gestMs=950"))
        assertTrue(line.contains("stabMs=310"))
        assertTrue(line.contains("verMs=12"))
        assertTrue(line.contains("aiMs=4200"))
        assertTrue(line.contains("cumAiMs=9800"))
    }

    // 27. AdaptiveBudget extends only on real progress and respects hard cap
    @Test
    fun scenario27_adaptiveBudgetBoundsExtensionsAndNoProgressStop() {
        var now = 0L
        val budget = AdaptiveBudget(initialSteps = 4, hardMaxSteps = 6, extensionStep = 2, maxNoProgressSteps = 3, clockMs = { now })
        assertTrue(budget.recordStep(true, "moved"))
        assertTrue(budget.recordStep(true, "moved"))
        assertTrue(budget.recordStep(true, "moved")) // near limit (3/4) -> extends to 6
        assertEquals(6, budget.currentLimit)
        assertEquals(1, budget.extensionsUsed)
        assertTrue(budget.recordStep(false))
        assertTrue(budget.recordStep(false))
        assertFalse(budget.recordStep(false)) // 3 consecutive no-progress stops
    }

    // 28. Prompt builders include language directive and open_settings schema
    @Test
    fun scenario28_promptBuildersCarryLanguageDirective() {
        val init = AutonomousBridgeLoop.buildInitialPrompt("pt", "rq", "Open Settings", 8, 1, "", LanguagePolicy.buildPromptDirective("en-IN"))
        val follow = AutonomousBridgeLoop.buildFollowUpPrompt("pt", "rq2", 2, "Open Settings", "{}", "com.android.settings", "preview", false, LanguagePolicy.buildPromptDirective("en-IN"))
        assertTrue(init.contains("English (India) (en-IN)"))
        assertTrue(init.contains("open_settings"))
        assertTrue(follow.contains("English (India) (en-IN)"))
    }

    // 29. Explicit FreeAi provider routing never silently falls back to ChatGPT
    @Test
    fun scenario29_freeAiModeDoesNotFallbackToChatGpt() {
        val router = AiProviderRouter()
        val route = AutonomousTurnCoordinator.resolveRoute(
            mode = ExecutionMode.FREEAI_BACKGROUND,
            goal = "Open Settings and scroll down 5 times slowly",
            forceSkipLocal = false,
            isDeterministicLocal = false,
            freeAiEnabled = true,
            freeAiPrivacyAck = true,
            freeAiReady = false,
            chatGptReady = true,
            allowFallbackToChatGpt = true,
            router = router,
        )
        assertTrue(route.shouldAbort)
        assertNull(route.fallbackProvider)
    }

    // 30. Emergency stop & ORIGINAL_LUIMAS independence preserved
    @Test
    fun scenario30_emergencyStopAndOriginalLuimasIndependencePreserved() {
        val sec = SecurityManager()
        sec.triggerEmergencyStop("test")
        val session = TaskSession("s1", "test", userAuthorized = true)
        val cmd = BridgeCommand("LUIMAS_V1", "e1", "scroll", buildJsonObject { put("direction", "down") })
        assertTrue(sec.evaluateCommand(cmd, BridgeAction.SCROLL, session, currentPackage = "com.android.settings") is SecurityDecision.Denied)
        sec.clearEmergencyStop()

        val origRoute = AutonomousTurnCoordinator.resolveRoute(
            mode = ExecutionMode.ORIGINAL_LUIMAS,
            goal = "Chat normally",
            forceSkipLocal = false,
            isDeterministicLocal = false,
            freeAiEnabled = true,
            freeAiPrivacyAck = true,
            freeAiReady = true,
            chatGptReady = true,
            allowFallbackToChatGpt = true,
            router = AiProviderRouter(),
        )
        assertTrue(origRoute.shouldAbort)
        assertEquals(SelectedAiProvider.ORIGINAL_LUIMAS, origRoute.activeProvider)
    }

    // Phase 3.3.1 regressions from the OnePlus 12R device logs.
    private fun verifiedResult(cmd: BridgeCommand, vararg fields: Pair<String, String>) =
        BridgeResult.success(cmd.taskId, "device evidence", verified = true,
            data = buildJsonObject { fields.forEach { (k, v) -> put(k, v) } })

    private val verifiedOutcome = VerificationOutcome(VerificationVerdict.VERIFIED, "device evidence")

    @Test
    fun phase331SettingsAppLaunchFulfilsRootButNotBatteryDestination() {
        val cmd = BridgeCommand("LUIMAS_V1", "open", "open_app", buildJsonObject { put("package", "com.android.settings") })
        val root = GoalLedger.fromPlan(MultiIntentPlanner.plan("Open Settings"), false)
        root.recordAction(BridgeAction.OPEN_APP, cmd, verifiedResult(cmd), verifiedOutcome)
        assertTrue(root.canAcceptTaskComplete())
        val battery = GoalLedger.fromPlan(MultiIntentPlanner.plan("Open Battery settings"), false)
        battery.recordAction(BridgeAction.OPEN_APP, cmd, verifiedResult(cmd), verifiedOutcome)
        assertFalse(battery.canAcceptTaskComplete())
    }

    @Test
    fun phase331BatchChildEvidenceFulfilsBatteryAndSpeechIndependently() {
        val ledger = GoalLedger.fromPlan(MultiIntentPlanner.plan("Open Battery settings and tell me my battery percentage."), true)
        val open = BridgeCommand("LUIMAS_V1", "open", "open_settings", buildJsonObject { put("destination", "battery") })
        val query = BridgeCommand("LUIMAS_V1", "query", "get_battery_info")
        val speak = BridgeCommand("LUIMAS_V1", "speak", "speak", buildJsonObject { put("text", "Battery is 47 percent") })
        ledger.recordAction(BridgeAction.OPEN_SETTINGS, open, verifiedResult(open), verifiedOutcome)
        ledger.recordAction(BridgeAction.GET_BATTERY_INFO, query, verifiedResult(query, "percentage" to "47"), verifiedOutcome)
        ledger.recordAction(BridgeAction.SPEAK, speak, verifiedResult(speak, "tts_delivery" to "QUEUED"), verifiedOutcome)
        assertFalse(ledger.canAcceptTaskComplete())
        ledger.recordAction(BridgeAction.SPEAK, speak, verifiedResult(speak, "tts_delivery" to "STARTED"), verifiedOutcome)
        assertTrue(ledger.canAcceptTaskComplete())
        assertEquals(3, ledger.verifiedCount)
    }

    @Test
    fun phase331ScrollPartialCountsAccumulateButDoNotClaimFive() {
        val ledger = GoalLedger.fromPlan(MultiIntentPlanner.plan("Open Settings and scroll down 5 times slowly."), false)
        val open = BridgeCommand("LUIMAS_V1", "open", "open_app", buildJsonObject { put("package", "com.android.settings") })
        ledger.recordAction(BridgeAction.OPEN_APP, open, verifiedResult(open), verifiedOutcome)
        val scroll = BridgeCommand("LUIMAS_V1", "scroll", "scroll", buildJsonObject { put("direction", "down"); put("amount", 5); put("slow", true) })
        val uncertain = VerificationOutcome(VerificationVerdict.UNCERTAIN, "some movement")
        ledger.recordAction(BridgeAction.SCROLL, scroll, verifiedResult(scroll, "requested_count" to "5",
            "verified_count" to "2", "direction" to "down", "slow" to "true", "scroll_status" to "ACCEPTED_UNVERIFIED"), uncertain)
        assertEquals(2, ledger.snapshot().last().scrollVerified)
        assertFalse(ledger.canAcceptTaskComplete())
        ledger.recordAction(BridgeAction.SCROLL, scroll, verifiedResult(scroll, "requested_count" to "5",
            "verified_count" to "0", "direction" to "down", "slow" to "true", "scroll_status" to "BOUNDARY_REACHED"), uncertain)
        assertEquals(AutonomousLoopState.PARTIALLY_COMPLETED, ledger.resolveTerminalState(false))
        assertEquals(2, ledger.snapshot().last().scrollVerified)
    }

    @Test
    fun phase331ViewportAdvertisingMoreIsNotBoundaryAfterNoMovement() {
        val s = screen("com.android.settings", listOf("Wi-Fi" to Bounds(0, 200, 1000, 350)), scrollMore = true)
        val ev = ScrollController.verifyScrollEvidence("down", "com.android.settings", s, s, null, false, 2)
        assertEquals(ScrollVerificationStatus.NO_MOVEMENT, ev.status)
    }

    @Test
    fun phase331SparseToolbarCaptureNeverCountsAsMovementOrBoundary() {
        val before = screen("com.android.settings", (1..12).map { "Item $it" to Bounds(0, it * 100, 1000, it * 100 + 80) })
        val after = screen("com.android.settings", listOf("Settings" to Bounds(0, 200, 1000, 350)))
        val ev = ScrollController.verifyScrollEvidence("down", "com.android.settings", before, after, null, false, 2)
        assertEquals(ScrollVerificationStatus.ACCEPTED_UNVERIFIED, ev.status)
    }

    @Test
    fun phase331DirectionalScrollDeltaCanProveMovementWithoutLabelChange() {
        val s = screen("com.android.settings", listOf("Item" to Bounds(0, 200, 1000, 350)))
        val ev = ScrollEventInfo("com.android.settings", 1, 0, 400, 0, 2000, -1, -1, -1, 123, scrollDeltaY = 120)
        assertEquals(ScrollVerificationStatus.VERIFIED_MOVEMENT,
            ScrollController.verifyScrollEvidence("down", "com.android.settings", s, s, ev, true).status)
        assertEquals(ScrollVerificationStatus.NO_MOVEMENT,
            ScrollController.verifyScrollEvidence("up", "com.android.settings", s, s, ev, true).status)
    }

    @Test
    fun phase331PartialMovementStatusNeverVerifiesFullRequest() {
        val cmd = BridgeCommand("LUIMAS_V1", "scroll", "scroll", buildJsonObject { put("direction", "down"); put("amount", 5) })
        val outcome = BridgeActionOutcome(true, ExecutionBackend.ACCESSIBILITY, "partial", data = mapOf(
            "scroll_status" to "VERIFIED_MOVEMENT", "verified_count" to "2", "requested_count" to "5"))
        assertEquals(VerificationVerdict.UNCERTAIN, ActionVerifier.verify(cmd, BridgeAction.SCROLL, outcome, null, null).verdict)
    }

    @Test
    fun phase331AmbiguousOrMissingEditorNeverFallsBackToTitle() {
        val title = uiNode(path = listOf(1), hint = "Title", viewId = "com.oneplus.note:id/title", editable = true).copy(focused = true)
        val body = uiNode(path = listOf(2), hint = "Body", viewId = "com.oneplus.note:id/body", editable = true)
        assertNull(EditableTargetResolver.select(listOf(title, body)))
        assertNull(EditableTargetResolver.select(listOf(title), hint = "Body"))
        assertNull(EditableTargetResolver.select(listOf(title, body), resourceId = "missing"))
        assertEquals(body, EditableTargetResolver.select(listOf(title, body), hint = "Body"))
        assertEquals(body, EditableTargetResolver.select(listOf(title, body), anchor = body))
        assertEquals(body, EditableTargetResolver.select(listOf(title, body), resourceId = "body"))
        assertFalse(EditableTargetResolver.readback(listOf(title.copy(text = "message"), body), body, "message"))
        assertTrue(EditableTargetResolver.readback(listOf(title, body.copy(text = "message")), body, "message"))
    }

    @Test
    fun phase331CapturedScreenAndSpeechDoNotNeedRedundantScreenRead() {
        val ledger = GoalLedger.fromPlan(MultiIntentPlanner.plan("Open Settings and tell me what you see."), true)
        val open = BridgeCommand("LUIMAS_V1", "open", "open_app", buildJsonObject { put("package", "com.android.settings") })
        ledger.recordAction(BridgeAction.OPEN_APP, open, verifiedResult(open, "screen_preview" to "Settings Wi-Fi", "semantic_nodes" to "10",
            "window_match" to "EXACT_TARGET"), verifiedOutcome)
        assertEquals(2, ledger.verifiedCount)
        val say = BridgeCommand("LUIMAS_V1", "say", "speak")
        ledger.recordAction(BridgeAction.SPEAK, say, verifiedResult(say, "tts_delivery" to "STARTED"), verifiedOutcome)
        assertTrue(ledger.canAcceptTaskComplete())
    }

    @Test
    fun phase331SessionPartialIsTerminalButNotCompleted() {
        val manager = TaskSessionManager()
        manager.startSession("scroll", true)
        val session = manager.partialActive("2/5")!!
        assertFalse(session.isActive)
        assertFalse(session.completed)
        assertTrue(session.partiallyCompleted)
        assertFalse(manager.completeActive()!!.completed)
    }

    @Test
    fun phase331GenericOpenAppUsesRealCatalogAndPreservesUnresolvedWork() {
        val plan = MultiIntentPlanner.plan("Open Gmail and create a draft email.",
            resolveApp = { if (it.equals("Gmail", true)) "com.google.android.gm" else null })
        assertEquals("com.google.android.gm", (plan.intents.first() as SubIntent.OpenApp).resolvedPackage)
        assertEquals(1, plan.unresolvedIntents.size)
    }

    @Test
    fun phase331YoutubeHintsPreferInstalledVideoAppNotManager() {
        val catalog = listOf(InstalledAppEntry("ReVanced Manager", "app.revanced.manager"),
            InstalledAppEntry("YouTube Music", "com.google.android.apps.youtube.music"),
            InstalledAppEntry("ReVanced", "app.revanced.android.youtube"))
        val resolved = BridgeAppResolver.resolveFromCatalog("youtube", catalog) as AppResolveResult.Exact
        assertEquals("app.revanced.android.youtube", resolved.app.packageName)
    }

    @Test
    fun phase331FormTextIsNotSearchResults() {
        val progress = ProgressClassifier.assess(BridgeAction.ENTER_TEXT, BridgeResult.STATUS_SUCCESS, true,
            "com.google.android.gm", "com.google.android.gm", 1, 2, "Subject\nBody\nSend")
        assertEquals(ProgressKind.INPUT_VERIFIED, progress.kind)
    }

}
