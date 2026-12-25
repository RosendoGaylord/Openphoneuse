package com.phoneuse.bridge

import com.phoneuse.screen.Bounds
import com.phoneuse.screen.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase32MultiIntentTest {

    // --- A & B: Single & All-Four Multi-Intent Device Info Queries ---

    @Test
    fun extractsAllFourDeviceInfoQueriesFromExactPhysicalBugPrompt() {
        val plan = MultiIntentPlanner.plan(
            "Tell me my current battery percentage, available RAM, free storage space, and Android version.",
        )
        assertTrue("Expected fully local plan, got unresolved=${plan.unresolvedIntents}", plan.isFullyLocal)
        assertEquals(4, plan.intents.size)
        val caps = plan.readOnlyNativeQueries.map { it.capability }
        assertEquals(
            listOf("get_battery_info", "get_memory_info", "get_storage_info", "get_device_info"),
            caps,
        )
    }

    @Test
    fun individualDeviceInfoQueriesRemainSingleIntentAndZeroUnresolved() {
        assertEquals(
            listOf("get_battery_info"),
            MultiIntentPlanner.plan("What is my battery percentage?").readOnlyNativeQueries.map { it.capability },
        )
        assertEquals(
            listOf("get_memory_info"),
            MultiIntentPlanner.plan("How much RAM is available?").readOnlyNativeQueries.map { it.capability },
        )
        assertEquals(
            listOf("get_storage_info"),
            MultiIntentPlanner.plan("How much free storage space do I have?").readOnlyNativeQueries.map { it.capability },
        )
        assertEquals(
            listOf("get_device_info"),
            MultiIntentPlanner.plan("Which Android version am I using?").readOnlyNativeQueries.map { it.capability },
        )
    }

    // --- C: Mixed Supported + Unresolved (No Silent Dropping!) ---

    @Test
    fun mixedCommandPreservesUnresolvedClauseInsteadOfDroppingIt() {
        val plan = MultiIntentPlanner.plan("Tell me my battery percentage and summarize my latest email.")
        assertFalse(plan.isFullyLocal)
        assertTrue(plan.hasPartialLocal)
        assertEquals(1, plan.supportedIntents.size)
        assertEquals(1, plan.unresolvedIntents.size)
        assertTrue(plan.unresolvedIntents.first().rawText.contains("summarize my latest email"))
    }

    // --- D, E, F: Multilingual Natural Arithmetic & Answer-Only vs Calculator UI ---

    @Test
    fun englishBengaliAndHindiNaturalArithmeticWorkSafely() {
        // Exact failing physical command!
        val en = MultiIntentPlanner.plan("Calculate 256 multiplied by 48 and tell me the answer.")
        assertTrue(en.isFullyLocal)
        val calcEn = en.intents.single() as SubIntent.Calculate
        assertEquals("256*48", calcEn.expression)
        assertEquals("12288", calcEn.expectedResult)
        assertFalse("Answer-only math should NOT open Calculator", calcEn.openCalculatorApp)

        // Explicit Calculator launch path preserved
        val openCalc = MultiIntentPlanner.plan(
            "Open Calculator and calculate 256 * 48",
            resolveCalculator = { "com.oneplus.calculator" },
        )
        assertTrue(openCalc.isFullyLocal)
        val calcUi = openCalc.intents.single() as SubIntent.Calculate
        assertTrue(calcUi.openCalculatorApp)
        assertEquals("com.oneplus.calculator", calcUi.calculatorPackage)
        assertEquals("12288", calcUi.expectedResult)

        // Bengali digits + words
        assertEquals("12288", MultilingualArithmetic.evaluateSafe("২৫৬ গুণ ৪৮")?.second)
        assertEquals("150", MultilingualArithmetic.evaluateSafe("হিসাব করো ১০০ যোগ ৫০".removePrefix("হিসাব করো "))?.second)
        assertEquals("40", MultilingualArithmetic.evaluateSafe("১০০ বিয়োগ ৬০")?.second)
        assertEquals("12", MultilingualArithmetic.evaluateSafe("৯৬ ভাগ ৮")?.second)

        // Hindi digits + words
        assertEquals("12288", MultilingualArithmetic.evaluateSafe("२५६ गुणा ४८")?.second)
        assertEquals("150", MultilingualArithmetic.evaluateSafe("100 जोड़ 50")?.second)
        assertEquals("40", MultilingualArithmetic.evaluateSafe("100 घटा 60")?.second)
        assertEquals("12", MultilingualArithmetic.evaluateSafe("96 भाग 8")?.second)

        // Precedence, decimals, parentheses, negative numbers, spoken English words
        assertEquals("14", MultilingualArithmetic.evaluateSafe("2 + 3 * 4")?.second)
        assertEquals("20", MultilingualArithmetic.evaluateSafe("(2 + 3) * 4")?.second)
        assertEquals("-5", MultilingualArithmetic.evaluateSafe("-10 + 5")?.second)
        assertEquals("7.5", MultilingualArithmetic.evaluateSafe("15 divided by 2")?.second)
        assertEquals("100", MultilingualArithmetic.evaluateSafe("twenty five times four")?.second)

        // Reject unsafe / ambiguous / division-by-zero
        assertNull(MultilingualArithmetic.evaluateSafe("10 / 0"))
        assertNull(MultilingualArithmetic.evaluateSafe("2 + 2; rm -rf /"))
        assertNull(MultilingualArithmetic.evaluateSafe("calculate something ambiguous"))
    }

    // --- G & H: Settings Search Non-Editable Result Priority & Battery Destination ---

    @Test
    fun findSemanticNodeClicksSearchResultRowInsteadOfEditableSearchBox() {
        val searchBox = UiNode(
            windowId = 1,
            path = listOf(0),
            className = "android.widget.EditText",
            text = "Battery",
            contentDescription = null,
            hint = "Search settings",
            viewId = "com.android.settings:id/search_src_text",
            editable = true,
            clickable = true,
            enabled = true,
            visibleToUser = true,
            bounds = Bounds(40, 120, 900, 220),
        )
        val resultTitle = UiNode(
            windowId = 1,
            path = listOf(1, 0),
            className = "android.widget.TextView",
            text = "Battery",
            contentDescription = null,
            hint = null,
            viewId = "android:id/title",
            editable = false,
            clickable = false,
            enabled = true,
            visibleToUser = true,
            bounds = Bounds(80, 340, 500, 410),
        )
        val resultRow = UiNode(
            windowId = 1,
            path = listOf(1),
            className = "android.widget.LinearLayout",
            text = null,
            contentDescription = null,
            hint = null,
            viewId = "com.android.settings:id/result_row",
            clickable = true,
            enabled = true,
            visibleToUser = true,
            bounds = Bounds(0, 320, 1080, 460),
            children = listOf(resultTitle),
        )
        val picked = SemanticScreenBuilder.findSemanticNode(
            roots = listOf(searchBox, resultRow),
            targetText = "Battery",
        )
        assertNotNull(picked)
        assertEquals(
            "Must click the non-editable search result container, NOT the EditText search bar!",
            "com.android.settings:id/result_row",
            picked!!.viewId,
        )
    }

    @Test
    fun batterySettingsWithPercentageProducesBothRequiredSubgoals() {
        val plan = MultiIntentPlanner.plan("Open Battery settings and tell me my battery percentage.")
        assertTrue(plan.isFullyLocal)
        assertEquals(2, plan.intents.size)
        assertTrue(plan.intents[0] is SubIntent.OpenSettings)
        assertEquals("battery", (plan.intents[0] as SubIntent.OpenSettings).destination.key)
        assertTrue(plan.intents[1] is SubIntent.DeviceInfoQuery)
        assertEquals("get_battery_info", (plan.intents[1] as SubIntent.DeviceInfoQuery).capability)
    }

    // --- I: Clock-Invariant Progress & Adaptive Budget Stop Reason ---

    @Test
    fun progressClassifierIgnoresClockAndBatteryChurnAndDetectsRealProgress() {
        val before = "app=com.android.settings\n[1] Text \"Settings\"\n[2] Text \"12:34\"\n[3] Text \"33%\""
        val clockTick = "app=com.android.settings\n[1] Text \"Settings\"\n[2] Text \"12:35\"\n[3] Text \"34%\""
        val h1 = ProgressClassifier.semanticFingerprint(before)
        val h2 = ProgressClassifier.semanticFingerprint(clockTick)
        assertEquals("Clock and % churn must NOT change semantic fingerprint", h1, h2)

        val noProg = ProgressClassifier.assess(
            action = BridgeAction.SCROLL,
            execStatus = BridgeResult.STATUS_SUCCESS,
            verified = false,
            beforePackage = "com.android.settings",
            afterPackage = "com.android.settings",
            beforeSemanticHash = h1,
            afterSemanticHash = h2,
            afterScreenPreview = clockTick,
        )
        assertFalse(noProg.madeProgress)
        assertEquals(ProgressKind.NO_PROGRESS_SAME_SCREEN, noProg.kind)

        val fgHop = ProgressClassifier.assess(
            action = BridgeAction.CLICK_ELEMENT,
            execStatus = BridgeResult.STATUS_SUCCESS,
            verified = true,
            beforePackage = "com.android.settings",
            afterPackage = "com.oplus.battery",
            beforeSemanticHash = h1,
            afterSemanticHash = h1,
            afterScreenPreview = clockTick,
        )
        assertTrue(fgHop.madeProgress)
        assertEquals(ProgressKind.FOREGROUND_CHANGED, fgHop.kind)
    }

    @Test
    fun adaptiveBudgetTracksExtensionReasonAndHonestStopMessage() {
        val b = AdaptiveBudget(initialSteps = 3, hardMaxSteps = 6, extensionStep = 2, maxNoProgressSteps = 3, overallTimeoutMs = 60_000L)
        assertTrue(b.recordStep(true, "opened settings"))
        assertTrue(b.recordStep(true, "search results appeared")) // triggers +2 extension
        assertEquals(1, b.extensionsUsed)
        assertEquals(5, b.currentLimit)
        assertTrue(b.lastExtensionReason.contains("search results appeared"))
        assertTrue(b.budgetLabel().contains("2/5"))
    }

    // --- M & N: Action Diagnostic Redaction & Step Accounting ---

    @Test
    fun actionDiagnosticRecordRedactsTokensAndFormatsCompactly() {
        val rec = ActionDiagnosticRecord(
            sessionId = "sess_1",
            parentTaskId = "pt_1",
            requestId = "req_1",
            step = 1,
            executionMode = "LOCAL_ONLY",
            selectedProvider = "local_deterministic",
            action = "get_battery_info",
            sanitizedParams = "Authorization: Bearer sk-verysecret1234567890abcdef",
            backend = "native_android_api",
            execStatus = "success",
            verificationStage = "TARGET_STATE_ACHIEVED",
            completedSubgoals = 4,
            finalStatus = "COMPLETED",
        )
        val line = BridgeEventLog.redact(rec.formatCompact())
        assertTrue(line.contains("sess=sess_1"))
        assertTrue(line.contains("backend=native_android_api"))
        assertTrue(line.contains("sub(ok=4,fail=0,unres=0)"))
        assertFalse(line.contains("sk-verysecret1234567890abcdef"))
    }

    @Test
    fun taskSessionManagerCountsEveryAdmittedLocalStep() {
        val mgr = TaskSessionManager()
        mgr.startSession("multi_info", userAuthorized = true, maxSteps = 10)
        listOf("get_battery_info", "get_memory_info", "get_storage_info", "get_device_info").forEachIndexed { idx, action ->
            val cmd = BridgeCommand("LUIMAS_V1", "info_${idx + 1}", action)
            assertTrue(mgr.admitCommand(cmd) is AdmissionResult.Accepted)
        }
        assertEquals(4, mgr.current()?.stepsExecuted)
        val done = mgr.completeActive()
        assertEquals(true, done?.completed)
        assertEquals(4, done?.stepsExecuted)
    }
}
