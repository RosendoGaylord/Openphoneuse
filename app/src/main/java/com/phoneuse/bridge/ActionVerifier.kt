package com.phoneuse.bridge

import com.phoneuse.screen.UiNode
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Deterministic post-action verifier with explicit [VerificationStage] granularity:
 * DISPATCHED -> ACCEPTED -> UI_CHANGED -> TARGET_STATE_ACHIEVED | UNCERTAIN | FAILED.
 *
 * Design informed by minitap-ai/mobile-use verifier/post-validation patterns (Apache 2.0):
 * never equate an action dispatch or generic UI change with verified task success.
 */
object ActionVerifier {

    fun verify(
        command: BridgeCommand,
        action: BridgeAction,
        outcome: BridgeActionOutcome,
        before: BridgeScreenState?,
        after: BridgeScreenState?,
    ): VerificationOutcome {
        val params = command.parameters
        fun str(key: String) = (params[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val expectedPkg = str("package") ?: str("browser_package")
        val observedPkg = after?.packageName

        if (!outcome.ok) {
            return VerificationOutcome(
                verdict = VerificationVerdict.FAILED,
                evidence = outcome.message.ifBlank { "Executor reported failure (${outcome.errorCode ?: "UNKNOWN"})" },
                beforeHash = before?.structuralHash,
                afterHash = after?.structuralHash,
                stage = VerificationStage.FAILED,
                expectedPackage = expectedPkg,
                observedPackage = observedPkg,
            )
        }

        return when (action) {
            BridgeAction.OPEN_APP -> {
                when {
                    expectedPkg != null && observedPkg == expectedPkg -> VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        "Foreground package confirmed as '$observedPkg'",
                        before?.structuralHash,
                        after.structuralHash,
                        stage = VerificationStage.TARGET_STATE_ACHIEVED,
                        expectedPackage = expectedPkg,
                        observedPackage = observedPkg,
                    )
                    observedPkg != null -> VerificationOutcome(
                        VerificationVerdict.FAILED,
                        "Expected '$expectedPkg' in foreground, observed '$observedPkg'",
                        before?.structuralHash,
                        after.structuralHash,
                        stage = VerificationStage.FAILED,
                        expectedPackage = expectedPkg,
                        observedPackage = observedPkg,
                    )
                    else -> VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        "App launch dispatched for '$expectedPkg' but foreground package could not be confirmed",
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.DISPATCHED,
                        expectedPackage = expectedPkg,
                        observedPackage = null,
                    )
                }
            }

            BridgeAction.READ_SCREEN, BridgeAction.INSPECT_SCREEN -> {
                val summary = after?.semanticSummary
                when {
                    summary != null && summary.windowMatchStatus == WindowMatchStatus.MISMATCH -> VerificationOutcome(
                        VerificationVerdict.FAILED,
                        "Window mismatch: expected '${summary.expectedPackage}', captured '${summary.capturedPackage}'",
                        before?.structuralHash,
                        after.structuralHash,
                        stage = VerificationStage.FAILED,
                        expectedPackage = summary.expectedPackage,
                        observedPackage = summary.capturedPackage,
                    )
                    after != null && (after.nodeCount > 0 || after.screenshotBytes != null) -> VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        outcome.message.ifBlank { "Read ${after.nodeCount} UI nodes via ${after.backend.displayName}" },
                        before?.structuralHash,
                        after.structuralHash,
                        stage = VerificationStage.TARGET_STATE_ACHIEVED,
                        observedPackage = observedPkg,
                    )
                    else -> VerificationOutcome(
                        VerificationVerdict.FAILED,
                        "Screen read returned no accessible content or screenshot",
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.FAILED,
                        observedPackage = observedPkg,
                    )
                }
            }

            BridgeAction.SCROLL -> {
                val statusStr = outcome.data["scroll_status"]
                val verifiedCount = outcome.data["verified_count"]?.toIntOrNull()
                val requestedCount = outcome.data["requested_count"]?.toIntOrNull()
                when {
                    statusStr == ScrollVerificationStatus.VERIFIED_MOVEMENT.name -> VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        outcome.message.ifBlank { "Scroll movement verified (${verifiedCount ?: 1}/${requestedCount ?: 1})" },
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.UI_CHANGED,
                        observedPackage = observedPkg,
                    )
                    statusStr == ScrollVerificationStatus.BOUNDARY_REACHED.name -> VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        outcome.message.ifBlank { "Scroll boundary reached" },
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.ACCEPTED,
                        observedPackage = observedPkg,
                    )
                    statusStr == ScrollVerificationStatus.NO_MOVEMENT.name ||
                        statusStr == ScrollVerificationStatus.INSUFFICIENT_MOVEMENT.name ||
                        statusStr == ScrollVerificationStatus.TARGET_LOST.name ||
                        statusStr == ScrollVerificationStatus.GESTURE_CANCELLED.name -> VerificationOutcome(
                        VerificationVerdict.FAILED,
                        outcome.message.ifBlank { "Scroll did not verify movement ($statusStr)" },
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.FAILED,
                        observedPackage = observedPkg,
                    )
                    before == null || after == null -> VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        "Scroll dispatched without both before/after snapshots",
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.DISPATCHED,
                        observedPackage = observedPkg,
                    )
                    ProgressClassifier.semanticFingerprint(before.compressedText) != ProgressClassifier.semanticFingerprint(after.compressedText) -> VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        "Visible semantic screen content changed after scroll",
                        before.structuralHash,
                        after.structuralHash,
                        stage = VerificationStage.UI_CHANGED,
                        observedPackage = observedPkg,
                    )
                    else -> VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        "Screen content unchanged after scroll",
                        before.structuralHash,
                        after.structuralHash,
                        stage = VerificationStage.ACCEPTED,
                        observedPackage = observedPkg,
                    )
                }
            }

            BridgeAction.SCROLL_AND_CLICK -> {
                val target = str("target_text") ?: str("content_desc") ?: str("resource_id").orEmpty()
                val clickedOk = outcome.data["clicked"] == "true"
                val destChanged = before != null && after != null &&
                    (before.packageName != after.packageName ||
                        ProgressClassifier.semanticFingerprint(before.compressedText) != ProgressClassifier.semanticFingerprint(after.compressedText))
                val destMatchesTarget = target.isNotBlank() && after?.compressedText?.contains(target, ignoreCase = true) == true
                when {
                    clickedOk && destChanged -> VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        outcome.message.ifBlank { "Found '$target', clicked, and destination screen updated" },
                        before?.structuralHash,
                        after.structuralHash,
                        stage = if (destMatchesTarget) VerificationStage.TARGET_STATE_ACHIEVED else VerificationStage.UI_CHANGED,
                        observedPackage = observedPkg,
                    )
                    clickedOk -> VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        "Clicked '$target', but destination screen change was not yet confirmed",
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.ACCEPTED,
                        observedPackage = observedPkg,
                    )
                    else -> VerificationOutcome(
                        VerificationVerdict.FAILED,
                        outcome.message.ifBlank { "Could not locate/click '$target'" },
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.FAILED,
                        observedPackage = observedPkg,
                    )
                }
            }

            BridgeAction.ENTER_KEYPAD_SEQUENCE -> {
                val expectedResult = outcome.data["expected_result"]
                val observedResult = outcome.data["observed_result"]
                val resultVerified = outcome.data["result_verified"] == "true"
                val expr = str("expression").orEmpty()
                when {
                    resultVerified && !expectedResult.isNullOrBlank() -> VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        "Keypad '$expr' verified: result=$expectedResult (observed in app UI)",
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.TARGET_STATE_ACHIEVED,
                        observedPackage = observedPkg,
                    )
                    !expectedResult.isNullOrBlank() && after != null &&
                        KeypadPlanner.screenContainsNumericResult(after.compressedText, expectedResult) -> VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        "Keypad '$expr' verified: result=$expectedResult present on screen",
                        before?.structuralHash,
                        after.structuralHash,
                        stage = VerificationStage.TARGET_STATE_ACHIEVED,
                        observedPackage = observedPkg,
                    )
                    outcome.data["state_persisted"] == "false" -> VerificationOutcome(
                        VerificationVerdict.FAILED,
                        "Keypad sequence '$expr' did not persist expected result '$expectedResult' (observed='${observedResult ?: "none"}')",
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.FAILED,
                        observedPackage = observedPkg,
                    )
                    else -> VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        "Keypad sequence '$expr' dispatched; expected result '${expectedResult ?: "?"}' not confirmed (observed='${observedResult ?: "none"}')",
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.UI_CHANGED,
                        observedPackage = observedPkg,
                    )
                }
            }

            BridgeAction.EXECUTE_BATCH -> {
                val verifiedCount = outcome.data["verified_steps"]?.toIntOrNull() ?: 0
                val totalCount = outcome.data["total_steps"]?.toIntOrNull() ?: 0
                if (totalCount > 0 && verifiedCount == totalCount) {
                    VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        outcome.message.ifBlank { "Batch succeeded ($verifiedCount/$totalCount verified)" },
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.TARGET_STATE_ACHIEVED,
                        observedPackage = observedPkg,
                    )
                } else {
                    VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        outcome.message.ifBlank { "Batch executed ($verifiedCount/$totalCount steps verified)" },
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.UI_CHANGED,
                        observedPackage = observedPkg,
                    )
                }
            }

            BridgeAction.TYPE_TEXT, BridgeAction.ENTER_TEXT -> {
                val mode = outcome.data["verification_mode"]
                if (mode == "accessibility_readback") {
                    return VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        outcome.message,
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.TARGET_STATE_ACHIEVED,
                        observedPackage = observedPkg,
                    )
                }
                if (mode == "in_process_callback") {
                    return VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        outcome.message,
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.ACCEPTED,
                        observedPackage = observedPkg,
                    )
                }
                val expected = str("text").orEmpty()
                if (after?.snapshot == null) {
                    return VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        "Text entry dispatched; no post-action tree available to verify readback",
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.DISPATCHED,
                        observedPackage = observedPkg,
                    )
                }
                val found = findMatchingText(after.snapshot.appRoots, expected)
                if (found) {
                    VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        "Requested text verified in visible editable/UI node",
                        before?.structuralHash,
                        after.structuralHash,
                        stage = VerificationStage.TARGET_STATE_ACHIEVED,
                        observedPackage = observedPkg,
                    )
                } else {
                    VerificationOutcome(
                        VerificationVerdict.FAILED,
                        "Requested text was not observed in the post-action UI hierarchy",
                        before?.structuralHash,
                        after.structuralHash,
                        stage = VerificationStage.FAILED,
                        observedPackage = observedPkg,
                    )
                }
            }

            BridgeAction.HOME, BridgeAction.GO_HOME -> {
                when {
                    TargetNavigationTracker.isLauncherPackage(observedPkg) -> VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        "Home launcher confirmed ($observedPkg)",
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.TARGET_STATE_ACHIEVED,
                        observedPackage = observedPkg,
                    )
                    observedPkg == null -> VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        "Home dispatched; foreground package could not be confirmed",
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.DISPATCHED,
                    )
                    else -> VerificationOutcome(
                        VerificationVerdict.FAILED,
                        "Home did not reach launcher (observed '$observedPkg' still in foreground)",
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.FAILED,
                        observedPackage = observedPkg,
                    )
                }
            }

            BridgeAction.TAP, BridgeAction.CLICK_ELEMENT,
            BridgeAction.BACK, BridgeAction.GO_BACK,
            -> {
                if (before == null || after == null) {
                    VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        "${action.wireName} dispatched without before/after comparison",
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.DISPATCHED,
                        observedPackage = observedPkg,
                    )
                } else if (before.packageName != after.packageName ||
                    ProgressClassifier.semanticFingerprint(before.compressedText) != ProgressClassifier.semanticFingerprint(after.compressedText)
                ) {
                    VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        "UI changed after ${action.wireName} (${before.packageName ?: "?"} -> ${after.packageName ?: "?"})",
                        before.structuralHash,
                        after.structuralHash,
                        stage = VerificationStage.UI_CHANGED,
                        observedPackage = observedPkg,
                    )
                } else {
                    VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        "No visible semantic UI change detected after ${action.wireName}",
                        before.structuralHash,
                        after.structuralHash,
                        stage = VerificationStage.ACCEPTED,
                        observedPackage = observedPkg,
                    )
                }
            }

            BridgeAction.SEARCH_WEB -> {
                val query = str("query").orEmpty()
                val queryTerms = query.split(Regex("""\s+""")).filter { it.length >= 3 }
                val textMatchesQuery = query.isNotBlank() && after?.compressedText?.let { txt ->
                    txt.contains(query, ignoreCase = true) ||
                        (queryTerms.isNotEmpty() && queryTerms.count { txt.contains(it, ignoreCase = true) } >= (queryTerms.size + 1) / 2)
                } == true
                val switchedToOther = observedPkg != null && observedPkg != before?.packageName && observedPkg != "ai.luimas.assistant"
                val browserMatches = expectedPkg == null || observedPkg == expectedPkg
                when {
                    switchedToOther && browserMatches && textMatchesQuery -> VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        "Browser '$observedPkg' loaded search results matching '$query'",
                        before?.structuralHash,
                        after.structuralHash,
                        stage = VerificationStage.TARGET_STATE_ACHIEVED,
                        expectedPackage = expectedPkg,
                        observedPackage = observedPkg,
                    )
                    switchedToOther && browserMatches -> VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        "Search opened in '$observedPkg' (page text did not yet confirm query terms)",
                        before?.structuralHash,
                        after.structuralHash,
                        stage = VerificationStage.UI_CHANGED,
                        expectedPackage = expectedPkg,
                        observedPackage = observedPkg,
                    )
                    textMatchesQuery -> VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        "Search query '$query' observed on screen in '${observedPkg ?: "browser"}'",
                        before?.structuralHash,
                        after.structuralHash,
                        stage = VerificationStage.TARGET_STATE_ACHIEVED,
                        expectedPackage = expectedPkg,
                        observedPackage = observedPkg,
                    )
                    else -> VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        "Search intent dispatched but browser/search state could not be confirmed",
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.DISPATCHED,
                        expectedPackage = expectedPkg,
                        observedPackage = observedPkg,
                    )
                }
            }

            BridgeAction.SPEAK -> {
                val ttsState = outcome.data["tts_state"]
                when (ttsState) {
                    "completed" -> VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        outcome.message,
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.TARGET_STATE_ACHIEVED,
                    )
                    "speaking" -> VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        outcome.message,
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.UI_CHANGED,
                    )
                    else -> VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        outcome.message.ifBlank { "TTS dispatched; active speech not confirmed" },
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.DISPATCHED,
                    )
                }
            }

            BridgeAction.GET_BATTERY_INFO,
            BridgeAction.GET_MEMORY_INFO,
            BridgeAction.GET_STORAGE_INFO,
            BridgeAction.GET_DEVICE_INFO,
            BridgeAction.GET_NETWORK_INFO,
            BridgeAction.RESOLVE_INSTALLED_APP,
            BridgeAction.GET_FOREGROUND_ACTIVITY,
            -> VerificationOutcome(
                VerificationVerdict.VERIFIED,
                outcome.message.ifBlank { "${action.wireName} retrieved via ${outcome.data["source"] ?: "native_api"}" },
                before?.structuralHash,
                after?.structuralHash,
                stage = VerificationStage.TARGET_STATE_ACHIEVED,
                observedPackage = outcome.data["package"] ?: observedPkg,
            )

            BridgeAction.OPEN_SETTINGS -> {
                val destVerified = outcome.data["destination_verified"] == "true"
                val destKey = str("destination").orEmpty()
                if (destVerified) {
                    VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        outcome.message.ifBlank { "Settings destination '$destKey' verified" },
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.TARGET_STATE_ACHIEVED,
                        observedPackage = outcome.data["foreground_package"] ?: observedPkg,
                    )
                } else {
                    VerificationOutcome(
                        VerificationVerdict.FAILED,
                        outcome.message.ifBlank { "Settings destination '$destKey' could not be verified" },
                        before?.structuralHash,
                        after?.structuralHash,
                        stage = VerificationStage.FAILED,
                        observedPackage = outcome.data["foreground_package"] ?: observedPkg,
                    )
                }
            }

            BridgeAction.TASK_FAILED -> VerificationOutcome(
                VerificationVerdict.FAILED,
                outcome.message.ifBlank { "Task failed" },
                before?.structuralHash,
                after?.structuralHash,
                stage = VerificationStage.FAILED,
            )

            BridgeAction.REQUEST_CONFIRMATION,
            BridgeAction.WAIT,
            BridgeAction.FINISH,
            BridgeAction.TASK_COMPLETE,
            BridgeAction.NOOP,
            -> VerificationOutcome(
                VerificationVerdict.VERIFIED,
                outcome.message.ifBlank { "${action.wireName} completed" },
                before?.structuralHash,
                after?.structuralHash,
                stage = VerificationStage.TARGET_STATE_ACHIEVED,
            )
        }
    }

    private fun findMatchingText(roots: List<UiNode>, expected: String): Boolean {
        if (expected.isEmpty()) return true
        val normExp = ChatGPTNodeInspector.normalizeForCompare(expected)
        val stack = ArrayDeque<UiNode>()
        roots.forEach(stack::addLast)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            val t = n.text
            if (t != null && (t == expected || ChatGPTNodeInspector.normalizeForCompare(t) == normExp || (n.editable && t.contains(expected)))) {
                return true
            }
            n.children.forEach(stack::addLast)
        }
        return false
    }
}
