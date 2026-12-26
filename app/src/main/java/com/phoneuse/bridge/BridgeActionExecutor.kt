package com.phoneuse.bridge

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.phoneuse.app.ReadAloud
import com.phoneuse.screen.UiNode
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URLEncoder
import java.util.Locale

/**
 * Executes validated LUIMAS_V1 semantic actions using fresh target-window Accessibility nodes
 * (primary), optional Shizuku semantic XML/input fallback, native keypad execution for custom
 * formula apps, local bounded scroll-and-search, multi-action batch execution, and existing
 * `ReadAloud` TTS.
 *
 * Never exposes unrestricted shell execution or bypasses [SecurityManager].
 */
class BridgeActionExecutor(
    private val context: Context,
    private val bridge: ChatGPTCommunicationBridge,
    private val prefs: BridgePrefs,
    private val safeFieldWriter: ((String) -> Boolean)? = null,
    val appResolver: BridgeAppResolver = BridgeAppResolver(context),
    val nativeInfo: NativeDeviceInfoBackend = NativeDeviceInfoBackend(context, appResolver),
    val structuredShell: StructuredShellBackend = StructuredShellBackend(bridge.shizukuManager),
) {
    /**
     * Resolves an installed Calculator package using [BridgeAppResolver] (existing [com.phoneuse.taskmemory.PhoneIndex]),
     * falling back to known OEM package names only if the catalog is empty.
     */
    fun findCalculatorPackage(): String? {
        when (val res = appResolver.resolve("calculator")) {
            is AppResolveResult.Exact -> return res.app.packageName
            is AppResolveResult.Ambiguous -> res.candidates.firstOrNull()?.let { return it.packageName }
            is AppResolveResult.NotFound -> Unit
        }
        val pm = context.packageManager
        val known = listOf(
            "com.oneplus.calculator",
            "com.coloros.calculator",
            "com.google.android.calculator",
            "com.android.calculator2",
            "com.sec.android.app.popupcalculator",
        )
        return known.firstOrNull { pm.getLaunchIntentForPackage(it) != null }
    }

    @Volatile
    private var cachedSnapshot: Pair<Long, BridgeScreenState>? = null

    fun invalidateSnapshotCache() {
        cachedSnapshot = null
    }

    /**
     * Restores [packageName] (and optional exact non-launcher [activityComponent]) to foreground.
     * Supports OEM delegated destinations like `com.oplus.battery` that have no launcher intent.
     */
    suspend fun restoreTargetApp(
        packageName: String,
        activityComponent: String? = null,
        fallbackPackages: List<String> = emptyList(),
    ): BridgeActionOutcome {
        invalidateSnapshotCache()
        val current = bridge.accessibilityExecutor.inspectForegroundWindow()
        if (current.packageName == packageName) {
            return BridgeActionOutcome(true, ExecutionBackend.ACCESSIBILITY, "Target app '$packageName' already in foreground")
        }

        // 1. Standard launcher intent (fast path for normal apps).
        val hasLauncher = context.packageManager.getLaunchIntentForPackage(packageName) != null
        if (hasLauncher) {
            val launched = if (bridge.accessibilityExecutor.isAvailable()) {
                bridge.accessibilityExecutor.openApp(packageName)
            } else if (bridge.shizukuExecutor.isAvailable()) {
                bridge.shizukuExecutor.openApp(packageName)
            } else {
                launchViaContext(packageName)
            }
            if (launched.ok) {
                val after = bridge.accessibilityExecutor.awaitForegroundPackage(packageName, timeoutMs = 3_500L)
                if (after.packageName == packageName) {
                    return BridgeActionOutcome(true, launched.backend, "Restored target app '$packageName' to foreground")
                }
            }
        }

        // 2. Non-launcher delegated activity restoration via exact Shizuku component (e.g. com.oplus.battery/.BatteryActivity).
        if (!activityComponent.isNullOrBlank() && bridge.shizukuExecutor.isAvailable()) {
            val compRes = bridge.shizukuExecutor.restoreComponent(activityComponent)
            if (compRes.ok) {
                val after = bridge.accessibilityExecutor.awaitForegroundPackage(packageName, timeoutMs = 3_000L)
                if (after.packageName == packageName) {
                    return BridgeActionOutcome(true, ExecutionBackend.SHIZUKU, "Restored non-launcher destination '$activityComponent'")
                }
            }
        }

        // 3. Fallback to parent/original target package in the task stack (e.g. com.android.settings).
        for (alt in fallbackPackages) {
            if (alt == packageName) continue
            val altHasLauncher = context.packageManager.getLaunchIntentForPackage(alt) != null
            if (!altHasLauncher) continue
            val launched = if (bridge.accessibilityExecutor.isAvailable()) {
                bridge.accessibilityExecutor.openApp(alt)
            } else {
                launchViaContext(alt)
            }
            if (launched.ok) {
                val after = bridge.accessibilityExecutor.awaitForegroundPackage(alt, timeoutMs = 3_000L)
                if (after.packageName == packageName || after.packageName == alt) {
                    return BridgeActionOutcome(
                        true,
                        launched.backend,
                        "Restored task via parent '$alt' (foreground='${after.packageName}')",
                        data = mapOf("restored_package" to (after.packageName ?: alt)),
                    )
                }
            }
        }

        val finalFg = bridge.accessibilityExecutor.inspectForegroundWindow().packageName
        return BridgeActionOutcome(
            ok = false,
            backend = ExecutionBackend.ACCESSIBILITY,
            message = "Tried to restore '$packageName' (non-launcher=${!hasLauncher}), observed '${finalFg ?: "unknown"}'",
            errorCode = "TARGET_RESTORE_FAILED",
        )
    }

    /**
     * Captures a target-aware semantic screen state (Accessibility primary -> Shizuku semantic XML fallback),
     * always reading full raw nodes internally so lower viewport items (e.g. "Battery") are never truncated.
     *
     * Performance guard (Phase 2.3): never triggers an expensive 5–10s Shizuku `uiautomator dump` when
     * `allowShizukuFallback == false` or when Luimas itself is in front before launching another app.
     */
    suspend fun captureTargetScreen(
        expectedPackage: String? = null,
        maxElements: Int = 80,
        maxChars: Int = 2_000,
        allowShizukuFallback: Boolean = true,
        allowCache: Boolean = true,
    ): BridgeScreenState? {
        if (allowCache) {
            val cached = cachedSnapshot
            if (cached != null && System.currentTimeMillis() - cached.first <= 450L) {
                val pkgOk = expectedPackage == null || cached.second.packageName == expectedPackage
                if (pkgOk && (cached.second.semanticSummary?.returnedNodes ?: 0) > 0) {
                    return cached.second
                }
            }
        }

        val redactor: (String) -> String = { bridge.securityManager.redactSensitiveScreenText(it) }
        val a11y = if (bridge.accessibilityExecutor.isAvailable()) {
            bridge.accessibilityExecutor.readTargetSnapshot(
                expectedPackage = expectedPackage,
                maxElements = maxElements,
                maxChars = maxChars,
                timeoutMs = 2_200L,
                redactor = redactor,
            )
        } else null

        val a11ySummary = a11y?.semanticSummary
        val ownInFront = a11y?.snapshot?.ownAppInFront == true
        val a11yUsable = a11y != null && a11ySummary != null &&
            a11ySummary.returnedNodes > 0 &&
            a11ySummary.windowMatchStatus != WindowMatchStatus.MISMATCH &&
            a11ySummary.windowMatchStatus != WindowMatchStatus.EMPTY
        if (a11yUsable) {
            cachedSnapshot = System.currentTimeMillis() to a11y
            return a11y
        }

        if (allowShizukuFallback && !ownInFront && bridge.shizukuExecutor.isAvailable()) {
            val shizuku = bridge.shizukuExecutor.readTargetScreen(
                expectedPackage = expectedPackage,
                maxElements = maxElements,
                maxChars = maxChars,
            )
            if (shizuku != null && (shizuku.semanticSummary?.returnedNodes ?: 0) > 0) {
                cachedSnapshot = System.currentTimeMillis() to shizuku
                return shizuku
            }
        }
        return a11y
    }

    /** Executes one already-validated [BridgeCommand] and verifies the actual post-action result. */
    suspend fun execute(
        command: BridgeCommand,
        action: BridgeAction,
        session: TaskSession,
        userConfirmedSensitive: Boolean = false,
        safeFieldCallback: ((String) -> Boolean)? = safeFieldWriter,
        expectedTargetPackage: String? = null,
        onBatchChildResult: ((BridgeAction, BridgeCommand, BridgeResult, VerificationOutcome) -> Unit)? = null,
    ): Pair<BridgeResult, VerificationOutcome> {
        val startMonotonic = MonotonicClock.nowMs()
        // Phase 2.3 perf fix: OPEN_APP and SEARCH_WEB only need a lightweight foreground package check,
        // NEVER an expensive pre-launch Accessibility/Shizuku UI dump (fixes 1.17s -> 12.85s regression!).
        val before = if (action in needsBeforeSnapshot) {
            captureTargetScreen(expectedPackage = expectedTargetPackage, maxElements = 90, maxChars = 2_200, allowShizukuFallback = false, allowCache = false)
        } else null
        val currentPkg = before?.packageName ?: bridge.accessibilityExecutor.foregroundPackage()

        val params = command.parameters
        fun str(key: String) = (params[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        fun intVal(key: String) = (params[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        fun longVal(key: String) = (params[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        fun boolVal(key: String) = (params[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

        // Resolve semantic target node (with clickable-parent climbing) for SecurityManager + click.
        val semanticRoots = before?.snapshot?.let {
            SemanticScreenBuilder.selectTargetRoots(it, expectedTargetPackage).roots
        }.orEmpty()
        val semanticNode = if (action == BridgeAction.CLICK_ELEMENT || action == BridgeAction.TAP) {
            findSemanticNode(
                semanticRoots,
                targetText = str("target_text"),
                contentDesc = str("content_desc"),
                resourceId = str("resource_id"),
                index = intVal("index"),
            )
        } else if (action == BridgeAction.ENTER_TEXT || action == BridgeAction.TYPE_TEXT) {
            val index = intVal("index")
            val anchor = index?.let { i -> before?.semanticSummary?.elements?.firstOrNull { it.index == i }?.node }
            if (index != null && anchor == null) null else EditableTargetResolver.select(
                semanticRoots, str("target_hint") ?: str("content_desc"), str("resource_id"), anchor,
            )
        } else null
        val targetLabel = listOfNotNull(
            semanticNode?.text,
            semanticNode?.hint,
            semanticNode?.viewId,
            semanticNode?.contentDescription,
            str("target_text"),
            str("content_desc"),
            str("target_hint"),
        ).joinToString(" ").trim().takeIf { it.isNotEmpty() }

        val decision = bridge.securityManager.evaluateCommand(
            command = command,
            action = action,
            session = session,
            currentPackage = currentPkg,
            targetLabel = targetLabel,
            targetIsPasswordOrProtected = semanticNode?.password == true,
            userConfirmedSensitive = userConfirmedSensitive,
        )
        when (decision) {
            is SecurityDecision.Denied -> {
                val res = BridgeResult.failure(
                    command.taskId, BridgeResult.STATUS_DENIED, decision.reason, decision.errorCode,
                    parentTaskId = command.parentTaskId, requestId = command.requestId, stepIndex = command.stepIndex,
                )
                return res to VerificationOutcome(VerificationVerdict.FAILED, decision.reason, stage = VerificationStage.FAILED)
            }
            is SecurityDecision.RequiresConfirmation -> {
                val res = BridgeResult.failure(
                    command.taskId, BridgeResult.STATUS_NEEDS_CONFIRMATION, "${decision.category}: ${decision.reason}", "NEEDS_CONFIRMATION",
                    parentTaskId = command.parentTaskId, requestId = command.requestId, stepIndex = command.stepIndex,
                )
                return res to VerificationOutcome(VerificationVerdict.UNCERTAIN, decision.reason, stage = VerificationStage.UNCERTAIN)
            }
            SecurityDecision.Allowed -> Unit
        }
        if (action in mutatingActions) invalidateSnapshotCache()

        var readStateForAfter: BridgeScreenState? = null
        val outcome = when (action) {
            BridgeAction.NOOP -> BridgeActionOutcome(true, ExecutionBackend.NONE, str("reason") ?: "No-op acknowledged")

            BridgeAction.GET_BATTERY_INFO -> toOutcome(runDeviceInfo("get_battery_info"))
            BridgeAction.GET_MEMORY_INFO -> toOutcome(runDeviceInfo("get_memory_info"))
            BridgeAction.GET_STORAGE_INFO -> toOutcome(runDeviceInfo("get_storage_info"))
            BridgeAction.GET_DEVICE_INFO -> toOutcome(runDeviceInfo("get_device_info"))
            BridgeAction.GET_NETWORK_INFO -> toOutcome(runDeviceInfo("get_network_info"))
            BridgeAction.RESOLVE_INSTALLED_APP -> toOutcome(nativeInfo.resolveInstalledApp(str("query").orEmpty()))
            BridgeAction.GET_FOREGROUND_ACTIVITY -> {
                val a11yPkg = bridge.accessibilityExecutor.foregroundPackage()
                val shizukuComp = if (a11yPkg == null && bridge.shizukuExecutor.isAvailable()) {
                    bridge.shizukuExecutor.foregroundComponent()
                } else null
                val pkg = a11yPkg ?: shizukuComp?.first
                val comp = shizukuComp?.second.orEmpty()
                if (pkg != null) {
                    BridgeActionOutcome(
                        ok = true,
                        backend = if (a11yPkg != null) ExecutionBackend.ACCESSIBILITY else ExecutionBackend.SHIZUKU,
                        message = "Foreground: $pkg${comp.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: ""}",
                        data = mapOf("package" to pkg, "component" to comp, "source" to if (a11yPkg != null) "accessibility" else "shizuku_shell"),
                    )
                } else {
                    BridgeActionOutcome(false, ExecutionBackend.NONE, "Foreground activity unavailable", "FOREGROUND_UNKNOWN")
                }
            }

            BridgeAction.OPEN_APP -> {
                val pkg = str("package").orEmpty()
                if (bridge.accessibilityExecutor.isAvailable()) {
                    bridge.accessibilityExecutor.openApp(pkg)
                } else if (bridge.shizukuExecutor.isAvailable()) {
                    bridge.shizukuExecutor.openApp(pkg)
                } else {
                    launchViaContext(pkg)
                }
            }

            BridgeAction.READ_SCREEN, BridgeAction.INSPECT_SCREEN -> {
                val maxElements = (intVal("max_nodes") ?: 80).coerceIn(20, 120)
                val state = captureTargetScreen(expectedPackage = expectedTargetPackage, maxElements = maxElements, maxChars = 2_000)
                readStateForAfter = state
                if (state != null) {
                    val sem = state.semanticSummary
                    val safeText = bridge.securityManager.redactSensitiveScreenText(state.compressedText)
                    val ok = sem == null || sem.windowMatchStatus != WindowMatchStatus.MISMATCH
                    BridgeActionOutcome(
                        ok = ok,
                        backend = state.backend,
                        message = if (sem != null) {
                            "Captured ${sem.returnedNodes}/${sem.semanticNodes} semantic nodes (raw=${sem.totalCapturedNodes}, vis=${sem.visibleNodes}, match=${sem.windowMatchStatus}, pkg=${sem.capturedPackage ?: "null"})"
                        } else {
                            "Read ${state.nodeCount} nodes from ${state.packageName ?: "unknown"}"
                        },
                        errorCode = if (ok) null else "WINDOW_MISMATCH",
                        data = buildMap {
                            put("package", state.packageName ?: "")
                            put("expected_package", expectedTargetPackage ?: "")
                            put("captured_package", sem?.capturedPackage ?: state.packageName ?: "")
                            put("window_match", sem?.windowMatchStatus?.name ?: "UNKNOWN")
                            put("node_count", state.nodeCount.toString())
                            put("raw_nodes", (sem?.totalCapturedNodes ?: state.nodeCount).toString())
                            put("visible_nodes", (sem?.visibleNodes ?: 0).toString())
                            put("semantic_nodes", (sem?.semanticNodes ?: 0).toString())
                            put("returned_nodes", (sem?.returnedNodes ?: 0).toString())
                            put("scroll_more", (sem?.hasScrollMore ?: false).toString())
                            put("screen_preview", safeText)
                            put("truncated", state.truncated.toString())
                        },
                    )
                } else {
                    BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "Unable to read screen", "READ_FAILED")
                }
            }

            BridgeAction.OPEN_SETTINGS -> {
                val key = str("destination")?.lowercase(Locale.ROOT).orEmpty()
                val dest = MultiIntentPlanner.settingsDestinations.firstOrNull { it.key == key }
                if (dest == null) {
                    BridgeActionOutcome(false, ExecutionBackend.NONE, "Unknown Settings destination '$key'", "INVALID_DESTINATION")
                } else {
                    openSettingsDestination(dest)
                }
            }

            BridgeAction.SCROLL -> {
                val dir = str("direction") ?: "down"
                val amount = (intVal("amount") ?: 1).coerceIn(1, 10)
                val slow = boolVal("slow") ?: false
                val seq = executeScrollSequence(
                    expectedPkg = expectedTargetPackage ?: currentPkg,
                    direction = dir,
                    requestedCount = amount,
                    slow = slow,
                )
                readStateForAfter = seq.lastAfterState
                BridgeActionOutcome(
                    ok = seq.result.finalStatus == ScrollVerificationStatus.VERIFIED_MOVEMENT ||
                        seq.result.finalStatus == ScrollVerificationStatus.BOUNDARY_REACHED ||
                        seq.result.finalStatus == ScrollVerificationStatus.ACCEPTED_UNVERIFIED,
                    backend = seq.result.backendUsed,
                    message = seq.result.detail,
                    errorCode = when (seq.result.finalStatus) {
                        ScrollVerificationStatus.VERIFIED_MOVEMENT -> null
                        ScrollVerificationStatus.BOUNDARY_REACHED -> "SCROLL_BOUNDARY_REACHED"
                        else -> seq.result.finalStatus.name
                    },
                    durationMs = seq.result.totalDurationMs,
                    data = mapOf(
                        "scroll_status" to seq.result.finalStatus.name,
                        "requested_count" to seq.result.requestedCount.toString(),
                        "attempted_count" to seq.result.attemptedCount.toString(),
                        "verified_count" to seq.result.verifiedMovementCount.toString(),
                        "direction" to seq.result.direction,
                        "slow" to seq.result.slow.toString(),
                        "boundary_reached" to seq.result.boundaryReached.toString(),
                        "gesture_ms" to seq.totalGestureMs.toString(),
                        "stabilize_ms" to seq.totalStabilizeMs.toString(),
                    ),
                )
            }

            BridgeAction.SCROLL_AND_CLICK -> {
                executeScrollAndClick(
                    expectedPkg = expectedTargetPackage,
                    targetText = str("target_text"),
                    contentDesc = str("content_desc"),
                    resourceId = str("resource_id"),
                    direction = str("direction") ?: "down",
                    maxScrolls = (intVal("max_scrolls") ?: 4).coerceIn(1, 6),
                )
            }

            BridgeAction.CLICK_ELEMENT -> {
                if (semanticNode == null) {
                    // Fallback to Shizuku bounds tap if Shizuku XML finds the element when Accessibility missed it.
                    val shizukuMatch = findInShizukuElements(
                        expectedPkg = expectedTargetPackage,
                        targetText = str("target_text"),
                        contentDesc = str("content_desc"),
                        resourceId = str("resource_id"),
                    )
                    if (shizukuMatch != null) {
                        bridge.shizukuExecutor.tap(shizukuMatch.bounds.centerX, shizukuMatch.bounds.centerY)
                    } else {
                        BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "Semantic element not found on current screen", "ELEMENT_NOT_FOUND")
                    }
                } else {
                    bridge.accessibilityExecutor.clickNodeWithParent(semanticNode)
                }
            }

            BridgeAction.TAP -> {
                if (semanticNode != null) {
                    bridge.accessibilityExecutor.clickNodeWithParent(semanticNode)
                } else {
                    val x = intVal("x")
                    val y = intVal("y")
                    if (x != null && y != null) {
                        if (bridge.accessibilityExecutor.isAvailable()) {
                            bridge.accessibilityExecutor.tap(x, y)
                        } else {
                            bridge.shizukuExecutor.tap(x, y)
                        }
                    } else {
                        BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "Target element not found", "ELEMENT_NOT_FOUND")
                    }
                }
            }

            BridgeAction.TYPE_TEXT, BridgeAction.ENTER_TEXT -> {
                val text = str("text").orEmpty()
                val hint = str("target_hint") ?: str("content_desc")
                val resId = str("resource_id")
                if (hint?.contains("safe test field", ignoreCase = true) == true) {
                    val ownAttempt = bridge.accessibilityExecutor.typeAndVerifyOwnSafeField(text, targetLabel = hint)
                    if (ownAttempt.ok) {
                        ownAttempt
                    } else if (safeFieldCallback != null) {
                        val ok = safeFieldCallback(text)
                        BridgeActionOutcome(
                            ok = ok,
                            backend = ExecutionBackend.NONE,
                            message = if (ok) {
                                "In-process safe field callback wrote ${text.length} chars (Accessibility path unavailable: ${ownAttempt.errorCode ?: ownAttempt.message})"
                            } else {
                                "Safe test field rejected text"
                            },
                            errorCode = if (ok) "IN_PROCESS_ONLY" else "SAFE_FIELD_FAILED",
                            data = mapOf("verification_mode" to "in_process_callback", "expected_length" to text.length.toString()),
                        )
                    } else {
                        ownAttempt
                    }
                } else {
                    val index = intVal("index")
                    val anchor = index?.let { i -> before?.semanticSummary?.elements?.firstOrNull { it.index == i }?.node }
                    val typed = bridge.accessibilityExecutor.typeTextWithWait(
                        text, targetHint = hint, resourceId = resId, index = index,
                        expectedPackage = expectedTargetPackage ?: currentPkg, anchor = semanticNode ?: anchor,
                    )
                    val looksLikeSearch = hint?.contains("search", ignoreCase = true) == true ||
                        resId?.contains("search", ignoreCase = true) == true
                    if (typed.ok && looksLikeSearch) {
                        val ready = awaitSearchResultsReady(expectedTargetPackage ?: currentPkg, before?.structuralHash ?: 0, timeoutMs = 1_800L)
                        if (ready != null) {
                            readStateForAfter = ready
                            typed.copy(
                                data = typed.data + mapOf(
                                    "search_results_ready" to "true",
                                    "captured_package" to (ready.packageName ?: ""),
                                    "screen_preview" to bridge.securityManager.redactSensitiveScreenText(ready.compressedText),
                                ),
                            )
                        } else typed
                    } else typed
                }
            }

            BridgeAction.ENTER_KEYPAD_SEQUENCE -> {
                executeKeypadSequence(
                    expectedPkg = expectedTargetPackage ?: currentPkg,
                    expression = str("expression").orEmpty(),
                    clearFirst = boolVal("clear_first") ?: true,
                    pressEquals = boolVal("press_equals") ?: true,
                )
            }

            BridgeAction.EXECUTE_BATCH -> {
                executeBatch(
                    steps = params["steps"] as? JsonArray ?: JsonArray(emptyList()),
                    parentCommand = command,
                    session = session,
                    expectedTargetPackage = expectedTargetPackage,
                    safeFieldCallback = safeFieldCallback,
                    onChildResult = onBatchChildResult,
                )
            }

            BridgeAction.BACK, BridgeAction.GO_BACK -> bridge.accessibilityExecutor.back()

            BridgeAction.HOME, BridgeAction.GO_HOME -> bridge.accessibilityExecutor.home()

            BridgeAction.WAIT -> {
                val ms = (longVal("duration_ms") ?: 500L).coerceIn(100L, 10_000L)
                delay(ms)
                BridgeActionOutcome(true, ExecutionBackend.NONE, "Waited ${ms}ms")
            }

            BridgeAction.SEARCH_WEB -> {
                val query = str("query").orEmpty()
                val browserPkg = str("browser_package")
                launchBrowserSearch(query, browserPkg)
            }

            BridgeAction.SPEAK -> {
                val text = str("text").orEmpty()
                val lang = str("language") ?: prefs.voiceLanguageTag
                val safe = bridge.securityManager.redactSensitiveScreenText(text)
                if (safe.isBlank()) {
                    BridgeActionOutcome(
                        false, ExecutionBackend.NONE, "Nothing speakable after blank/redaction check", "EMPTY_TTS_TEXT",
                        data = mapOf("tts_state" to TtsDeliveryState.FAILED.name.lowercase(Locale.ROOT)),
                    )
                } else {
                    val mismatch = LanguagePolicy.detectMismatch(safe, lang)
                    if (mismatch != null) {
                        BridgeEventLog.warn("LanguagePolicy", "Blocked mismatched TTS: $mismatch")
                        BridgeActionOutcome(
                            false, ExecutionBackend.NONE, "Language mismatch: $mismatch", "LANGUAGE_MISMATCH",
                            data = mapOf(
                                "tts_state" to TtsDeliveryState.FAILED.name.lowercase(Locale.ROOT),
                                "expected_language" to lang,
                                "mismatch_reason" to mismatch,
                            ),
                        )
                    } else {
                        ReadAloud.speak(context, safe, lang)
                        var started = ReadAloud.speaking.value
                        var waited = 0L
                        while (!started && waited < 450L) {
                            delay(75L)
                            waited += 75L
                            started = ReadAloud.speaking.value
                        }
                        val ttsState = if (started) "speaking" else "queued_or_unavailable"
                        val delivery = if (started) TtsDeliveryState.STARTED else TtsDeliveryState.QUEUED
                        BridgeActionOutcome(
                            ok = true,
                            backend = ExecutionBackend.NONE,
                            message = if (started) {
                                "TTS actively speaking (${safe.length} chars, lang=$lang)"
                            } else {
                                "TTS dispatched (${safe.length} chars, lang=$lang); engine not yet reporting active speech"
                            },
                            durationMs = waited,
                            data = mapOf(
                                "tts_state" to ttsState,
                                "tts_delivery" to delivery.name,
                                "char_count" to safe.length.toString(),
                                "language" to lang,
                                "source" to "android_tts",
                            ),
                        )
                    }
                }
            }

            BridgeAction.REQUEST_CONFIRMATION -> {
                BridgeActionOutcome(false, ExecutionBackend.NONE, str("reason") ?: "Confirmation required", "NEEDS_CONFIRMATION")
            }

            BridgeAction.FINISH, BridgeAction.TASK_COMPLETE -> {
                BridgeActionOutcome(true, ExecutionBackend.NONE, str("summary") ?: "Task completed")
            }

            BridgeAction.TASK_FAILED -> {
                BridgeActionOutcome(false, ExecutionBackend.NONE, str("reason") ?: "Task failed", str("error_code") ?: "TASK_FAILED")
            }
        }

        val postDispatchAt = MonotonicClock.nowMs()
        var extraStabilizeMs = 0L
        val after = when (action) {
            BridgeAction.OPEN_APP -> {
                val pkg = str("package")
                val fg = pkg?.let { bridge.accessibilityExecutor.awaitForegroundPackage(it, timeoutMs = 4_000L) }
                // Capture fast Accessibility semantic summary without triggering a 5-10s Shizuku UI dump.
                captureTargetScreen(
                    expectedPackage = fg?.packageName ?: pkg,
                    maxElements = 80,
                    maxChars = 2_000,
                    allowShizukuFallback = false,
                    allowCache = false,
                )
            }
            BridgeAction.SEARCH_WEB -> {
                val q = str("query").orEmpty()
                val bp = str("browser_package")
                bridge.accessibilityExecutor.awaitBrowserSearchReady(q, bp, currentPkg, timeoutMs = 4_500L)
            }
            BridgeAction.READ_SCREEN, BridgeAction.INSPECT_SCREEN, BridgeAction.SCROLL, BridgeAction.OPEN_SETTINGS -> readStateForAfter
            // Navigation actions may legitimately transition to a delegated OEM/system package
            // (e.g. com.android.settings -> com.oplus.battery); await stabilization first so we
            // don't capture mid-animation or switch back to ChatGPT before settling completes.
            BridgeAction.CLICK_ELEMENT, BridgeAction.SCROLL_AND_CLICK, BridgeAction.TAP,
            BridgeAction.BACK, BridgeAction.GO_BACK, BridgeAction.HOME, BridgeAction.GO_HOME,
            -> {
                extraStabilizeMs = BridgeEventBus.awaitStabilized(
                    sinceMs = postDispatchAt - outcome.durationMs.coerceAtLeast(0L),
                    quietWindowMs = 180L,
                    maxWaitMs = 750L,
                    isCancelled = { bridge.securityManager.isEmergencyStopped },
                )
                captureTargetScreen(expectedPackage = null, maxElements = 80, maxChars = 2_000, allowShizukuFallback = false, allowCache = false)
            }
            BridgeAction.TYPE_TEXT, BridgeAction.ENTER_TEXT, BridgeAction.ENTER_KEYPAD_SEQUENCE,
            -> readStateForAfter ?: captureTargetScreen(expectedPackage = expectedTargetPackage, maxElements = 80, maxChars = 2_000, allowShizukuFallback = false, allowCache = false)
            else -> null
        }

        val verifyStart = MonotonicClock.nowMs()
        val verification = ActionVerifier.verify(command, action, outcome, before, after)
        val verifyMs = (MonotonicClock.nowMs() - verifyStart).coerceAtLeast(0L)
        val status = when {
            action == BridgeAction.TASK_FAILED -> BridgeResult.STATUS_ERROR
            outcome.ok && verification.verdict != VerificationVerdict.FAILED -> BridgeResult.STATUS_SUCCESS
            else -> BridgeResult.STATUS_ERROR
        }
        val elapsedMs = (MonotonicClock.nowMs() - startMonotonic).coerceAtLeast(0L)
        val backendLabel = outcome.data["source"]?.takeIf { it.isNotBlank() }
            ?: outcome.backend.name.lowercase(Locale.ROOT)
        val dataJson = if (outcome.data.isNotEmpty() || after != null || elapsedMs >= 0L) {
            buildJsonObject {
                outcome.data.forEach { (k, v) -> put(k, v) }
                after?.packageName?.let { put("foreground_package", it) }
                after?.snapshot?.roots?.firstOrNull()?.windowId?.let { put("window_id", it) }
                after?.semanticSummary?.let { sem ->
                    put("captured_package", sem.capturedPackage ?: "")
                    put("window_match", sem.windowMatchStatus.name)
                    put("raw_nodes", sem.totalCapturedNodes)
                    put("visible_nodes", sem.visibleNodes)
                    put("semantic_nodes", sem.semanticNodes)
                    put("returned_nodes", sem.returnedNodes)
                    put("scroll_more", sem.hasScrollMore)
                }
                if (action == BridgeAction.OPEN_APP || action == BridgeAction.SEARCH_WEB ||
                    action == BridgeAction.SCROLL_AND_CLICK || action == BridgeAction.OPEN_SETTINGS ||
                    action == BridgeAction.SCROLL
                ) {
                    after?.compressedText?.takeIf { it.isNotBlank() }?.let {
                        put("screen_preview", bridge.securityManager.redactSensitiveScreenText(it))
                    }
                }
                put("backend_detail", backendLabel)
                put("action_duration_ms", outcome.durationMs.takeIf { it > 0L } ?: elapsedMs)
                if (extraStabilizeMs > 0L && "stabilize_ms" !in outcome.data) put("stabilize_ms", extraStabilizeMs)
                put("verify_ms", verifyMs)
                put("elapsed_ms", elapsedMs)
                put("verification", verification.verdict.name.lowercase(Locale.ROOT))
                put("verification_stage", verification.stage.name.lowercase(Locale.ROOT))
            }
        } else null

        val result = BridgeResult(
            protocol = BridgeConstants.PROTOCOL_VERSION,
            taskId = command.taskId,
            status = status,
            result = verification.evidence.ifBlank { outcome.message },
            errorCode = outcome.errorCode.takeIf { status != BridgeResult.STATUS_SUCCESS },
            executorUsed = backendLabel,
            verified = verification.verdict == VerificationVerdict.VERIFIED,
            parentTaskId = command.parentTaskId,
            requestId = command.requestId,
            stepIndex = command.stepIndex,
            data = dataJson,
        )
        return result to verification
    }

    private data class ScrollSeqBundle(
        val result: ScrollSequenceResult,
        val lastAfterState: BridgeScreenState?,
        val totalGestureMs: Long,
        val totalStabilizeMs: Long,
    )

    /**
     * Executes a bounded local scroll sequence (1..10 repeats) without requiring one AI turn per scroll.
     * Lifecycle per repeat: fresh pre-snapshot -> Accessibility scroll/swipe (65% viewport, slow option)
     * -> event-driven stabilization -> post-snapshot -> multi-signal evidence check -> Shizuku swipe fallback
     * only when Accessibility reports NO_MOVEMENT/SCROLL_FAILED.
     */
    private suspend fun captureSettledScrollViewport(expectedPkg: String?, baseline: BridgeScreenState?): BridgeScreenState? {
        var captured: BridgeScreenState? = null
        // Bounded fresh captures; OEM windows may briefly expose just the toolbar after task restoration.
        repeat(3) { attempt ->
            captured = captureTargetScreen(
                expectedPackage = expectedPkg, maxElements = 100, maxChars = 3_000,
                allowShizukuFallback = false, allowCache = false,
            )
            val state = captured
            if (state != null && (expectedPkg == null || state.packageName == expectedPkg) &&
                !ScrollController.isSparseTransition(baseline, state) &&
                (state.semanticSummary?.semanticNodes ?: 0) > 0 &&
                !(state.semanticSummary?.hasScrollMore == true &&
                    (state.semanticSummary?.semanticNodes ?: 0) <= 4)) return state
            if (attempt < 2) delay(220L)
        }
        // A toolbar-only capture still advertising further content is not a trustworthy baseline.
        return captured?.takeUnless {
            it.semanticSummary?.hasScrollMore == true && (it.semanticSummary?.semanticNodes ?: 0) <= 4
        }
    }

    private suspend fun executeScrollSequence(
        expectedPkg: String?,
        direction: String,
        requestedCount: Int,
        slow: Boolean,
    ): ScrollSeqBundle {
        val seqStart = MonotonicClock.nowMs()
        val count = requestedCount.coerceIn(1, 10)
        val dir = direction.lowercase(Locale.ROOT)
        val perStep = ArrayList<ScrollVerificationStatus>(count)
        var verifiedCount = 0
        var attemptedCount = 0
        var consecutiveNoMove = 0
        var boundaryReached = false
        var cancelled = false
        var targetLost = false
        var backendUsed = ExecutionBackend.ACCESSIBILITY
        var totalGestureMs = 0L
        var totalStabilizeMs = 0L
        totalStabilizeMs += BridgeEventBus.awaitStabilized(
            MonotonicClock.nowMs(), quietWindowMs = 280L, maxWaitMs = 850L,
            isCancelled = { bridge.securityManager.isEmergencyStopped },
        )
        var currentBefore = captureSettledScrollViewport(expectedPkg, null)
        var lastAfter = currentBefore

        for (idx in 1..count) {
            if (bridge.securityManager.isEmergencyStopped) {
                cancelled = true
                perStep.add(ScrollVerificationStatus.GESTURE_CANCELLED)
                break
            }
            if (currentBefore?.packageName == null || (expectedPkg != null && currentBefore?.packageName != expectedPkg)) {
                targetLost = true
                break
            }
            attemptedCount++
            val dispatchAt = MonotonicClock.nowMs()
            var stepEv: ScrollEventInfo? = null
            var canScrollMore: Boolean? = null
            var stepBackend = ExecutionBackend.ACCESSIBILITY
            var gestureMs = 0L
            var stabilizeMs = 0L
            var dispatchedOk = false

            if (bridge.accessibilityExecutor.isAvailable()) {
                val attempt = bridge.accessibilityExecutor.scrollOnceWithStabilization(
                    direction = dir,
                    slow = slow,
                    expectedPackage = expectedPkg,
                    isCancelled = { bridge.securityManager.isEmergencyStopped },
                )
                dispatchedOk = attempt.outcome.ok
                stepEv = attempt.scrollEvent
                canScrollMore = attempt.containerCanScrollMore
                gestureMs = attempt.gestureMs
                stabilizeMs = attempt.stabilizeMs
                stepBackend = attempt.outcome.backend
            } else if (bridge.shizukuExecutor.isAvailable()) {
                val (w, h) = bridge.shizukuExecutor.displaySize()
                val spec = ScrollController.computeSwipeGesture(
                    com.phoneuse.screen.Bounds(0, 0, w, h), dir, w, h, slow = slow,
                )
                if (spec != null) {
                    val sh = bridge.shizukuExecutor.swipe(spec.startX, spec.startY, spec.endX, spec.endY, spec.durationMs)
                    dispatchedOk = sh.ok
                    gestureMs = sh.durationMs
                    stepBackend = ExecutionBackend.SHIZUKU
                    stabilizeMs = BridgeEventBus.awaitStabilized(
                        dispatchAt, quietWindowMs = if (slow) ScrollController.SLOW_SETTLE_GAP_MS else 180L,
                        maxWaitMs = if (slow) 1_100L else 750L,
                        isCancelled = { bridge.securityManager.isEmergencyStopped },
                    )
                }
            }

            if (bridge.securityManager.isEmergencyStopped) {
                cancelled = true
                perStep.add(ScrollVerificationStatus.GESTURE_CANCELLED)
                break
            }

            var afterSnap = captureSettledScrollViewport(expectedPkg, currentBefore)
            canScrollMore = if (dispatchedOk) ScrollController.canScrollMore(afterSnap, dir) else null
            var evidence = ScrollController.verifyScrollEvidence(
                direction = dir,
                expectedPackage = expectedPkg,
                before = currentBefore,
                after = afterSnap,
                scrollEvent = stepEv,
                containerCanScrollMore = canScrollMore,
                consecutiveNoMovement = consecutiveNoMove,
            )

            // Restricted Shizuku swipe fallback when Accessibility scroll yielded zero movement and boundary isn't certain.
            if ((evidence.status == ScrollVerificationStatus.NO_MOVEMENT || !dispatchedOk) &&
                evidence.status != ScrollVerificationStatus.TARGET_LOST &&
                evidence.status != ScrollVerificationStatus.BOUNDARY_REACHED &&
                afterSnap?.packageName == currentBefore?.packageName &&
                !ScrollController.isSparseTransition(currentBefore, afterSnap) &&
                canScrollMore != false &&
                stepBackend == ExecutionBackend.ACCESSIBILITY &&
                bridge.shizukuExecutor.isAvailable() &&
                !bridge.securityManager.isEmergencyStopped
            ) {
                val width = afterSnap?.displayWidth ?: currentBefore?.displayWidth ?: 1080
                val height = afterSnap?.displayHeight ?: currentBefore?.displayHeight ?: 2400
                val roots = afterSnap?.snapshot?.let { SemanticScreenBuilder.selectTargetRoots(it, expectedPkg).roots }.orEmpty()
                val container = ScrollController.selectScrollableContainer(roots, dir, width, height)
                val spec = ScrollController.computeSwipeGesture(
                    container?.uncovered ?: container?.bounds ?: com.phoneuse.screen.Bounds(0, 0, width, height),
                    dir, width, height, slow = slow,
                )
                if (spec != null) {
                    val fbAt = MonotonicClock.nowMs()
                    val sh = bridge.shizukuExecutor.swipe(spec.startX, spec.startY, spec.endX, spec.endY, spec.durationMs)
                    if (sh.ok) {
                        stepBackend = ExecutionBackend.SHIZUKU
                        gestureMs += sh.durationMs
                        stabilizeMs += BridgeEventBus.awaitStabilized(
                            fbAt, quietWindowMs = if (slow) ScrollController.SLOW_SETTLE_GAP_MS else 180L,
                            maxWaitMs = if (slow) 1_100L else 750L,
                            isCancelled = { bridge.securityManager.isEmergencyStopped },
                        )
                        afterSnap = captureSettledScrollViewport(expectedPkg, currentBefore)
                        canScrollMore = ScrollController.canScrollMore(afterSnap, dir)
                        evidence = ScrollController.verifyScrollEvidence(
                            direction = dir,
                            expectedPackage = expectedPkg,
                            before = currentBefore,
                            after = afterSnap,
                            scrollEvent = BridgeEventBus.scrollEventSince(fbAt, expectedPkg) ?: stepEv,
                            containerCanScrollMore = canScrollMore,
                            consecutiveNoMovement = consecutiveNoMove,
                        )
                    }
                }
            }

            if (!dispatchedOk && stepBackend != ExecutionBackend.SHIZUKU &&
                evidence.status == ScrollVerificationStatus.VERIFIED_MOVEMENT) {
                evidence = ScrollEvidenceResult(ScrollVerificationStatus.ACCEPTED_UNVERIFIED, "Scroll dispatch not confirmed")
            }
            backendUsed = stepBackend
            totalGestureMs += gestureMs
            totalStabilizeMs += stabilizeMs
            perStep.add(evidence.status)
            lastAfter = afterSnap ?: lastAfter

            when (evidence.status) {
                ScrollVerificationStatus.VERIFIED_MOVEMENT -> {
                    verifiedCount++
                    consecutiveNoMove = 0
                    currentBefore = afterSnap ?: currentBefore
                }
                ScrollVerificationStatus.BOUNDARY_REACHED -> {
                    boundaryReached = true
                    break
                }
                ScrollVerificationStatus.TARGET_LOST -> {
                    targetLost = true
                    break
                }
                ScrollVerificationStatus.GESTURE_CANCELLED -> {
                    cancelled = true
                    break
                }
                else -> {
                    consecutiveNoMove++
                    if (consecutiveNoMove >= 2) break
                    // Do not replace a valid baseline with a transient sparse capture.
                    if (!ScrollController.isSparseTransition(currentBefore, afterSnap)) {
                        currentBefore = afterSnap ?: currentBefore
                    }
                }
            }
        }

        val finalStatus = when {
            cancelled -> ScrollVerificationStatus.GESTURE_CANCELLED
            targetLost -> ScrollVerificationStatus.TARGET_LOST
            boundaryReached -> ScrollVerificationStatus.BOUNDARY_REACHED
            verifiedCount == count -> ScrollVerificationStatus.VERIFIED_MOVEMENT
            verifiedCount > 0 -> ScrollVerificationStatus.ACCEPTED_UNVERIFIED
            else -> perStep.lastOrNull() ?: ScrollVerificationStatus.NO_MOVEMENT
        }
        val detail = buildString {
            append("Scroll ").append(dir)
            if (slow) append(" (slow)")
            append(": verified ").append(verifiedCount).append('/').append(count)
            append(" (attempted=").append(attemptedCount).append(", status=").append(finalStatus.name)
            if (boundaryReached) append(", boundary=true")
            append(", backend=").append(backendUsed.name.lowercase(Locale.ROOT)).append(')')
        }
        return ScrollSeqBundle(
            result = ScrollSequenceResult(
                requestedCount = count,
                attemptedCount = attemptedCount,
                verifiedMovementCount = verifiedCount,
                direction = dir,
                slow = slow,
                boundaryReached = boundaryReached,
                cancelled = cancelled,
                targetLost = targetLost,
                backendUsed = backendUsed,
                finalStatus = finalStatus,
                perStepStatuses = perStep,
                detail = detail,
                totalDurationMs = (MonotonicClock.nowMs() - seqStart).coerceAtLeast(0L),
            ),
            lastAfterState = lastAfter,
            totalGestureMs = totalGestureMs,
            totalStabilizeMs = totalStabilizeMs,
        )
    }

    /**
     * Bounded local scroll-and-search to locate and click a semantic element without spending
     * one AI round trip per scroll. Uses [ScrollController] so a single unchanged snapshot
     * never prematurely declares `SCROLL_BOUNDARY_REACHED` while `scroll_more=true`.
     */
    private suspend fun executeScrollAndClick(
        expectedPkg: String?,
        targetText: String?,
        contentDesc: String?,
        resourceId: String?,
        direction: String,
        maxScrolls: Int,
    ): BridgeActionOutcome {
        var prevSnap: BridgeScreenState? = null
        var consecutiveNoMove = 0
        var attempted = 0
        var totalGestureMs = 0L
        var totalStabilizeMs = 0L

        for (scrollIdx in 0..maxScrolls) {
            if (bridge.securityManager.isEmergencyStopped) {
                return BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "Emergency stop active", "EMERGENCY_STOPPED")
            }
            val snap = captureTargetScreen(
                expectedPackage = expectedPkg, maxElements = 120, maxChars = 2_400,
                allowShizukuFallback = false, allowCache = false,
            )
            val roots = snap?.snapshot?.let { SemanticScreenBuilder.selectTargetRoots(it, expectedPkg).roots }.orEmpty()
            val found = findSemanticNode(roots, targetText, contentDesc, resourceId, null)
            if (found != null) {
                val clickRes = bridge.accessibilityExecutor.clickNodeWithParent(found)
                return clickRes.copy(
                    message = if (clickRes.ok) {
                        "Found '${targetText ?: contentDesc ?: resourceId}' after $scrollIdx scroll(s) and clicked"
                    } else {
                        "Found '${targetText ?: contentDesc ?: resourceId}' after $scrollIdx scroll(s) but click failed: ${clickRes.message}"
                    },
                    data = mapOf(
                        "clicked" to clickRes.ok.toString(),
                        "scrolls_performed" to scrollIdx.toString(),
                        "gesture_ms" to totalGestureMs.toString(),
                        "stabilize_ms" to totalStabilizeMs.toString(),
                    ),
                )
            }
            if (scrollIdx == maxScrolls) break
            attempted++
            prevSnap = snap
            val attempt = if (bridge.accessibilityExecutor.isAvailable()) {
                bridge.accessibilityExecutor.scrollOnceWithStabilization(
                    direction = direction,
                    slow = false,
                    expectedPackage = expectedPkg,
                    isCancelled = { bridge.securityManager.isEmergencyStopped },
                )
            } else {
                val fb = bridge.shizukuExecutor.scroll(direction)
                AccessibilityExecutor.StabilizedScrollAttempt(fb, null, null, fb.durationMs, 0L, true)
            }
            totalGestureMs += attempt.gestureMs
            totalStabilizeMs += attempt.stabilizeMs
            if (!attempt.outcome.ok) {
                return attempt.outcome.copy(
                    data = mapOf(
                        "clicked" to "false",
                        "scrolls_performed" to scrollIdx.toString(),
                        "gesture_ms" to totalGestureMs.toString(),
                        "stabilize_ms" to totalStabilizeMs.toString(),
                    ),
                )
            }
            val afterSnap = captureTargetScreen(
                expectedPackage = expectedPkg, maxElements = 120, maxChars = 2_400,
                allowShizukuFallback = false, allowCache = false,
            )
            val ev = ScrollController.verifyScrollEvidence(
                direction = direction,
                expectedPackage = expectedPkg,
                before = prevSnap,
                after = afterSnap,
                scrollEvent = attempt.scrollEvent,
                containerCanScrollMore = ScrollController.canScrollMore(afterSnap, direction),
                consecutiveNoMovement = consecutiveNoMove,
            )
            when (ev.status) {
                ScrollVerificationStatus.VERIFIED_MOVEMENT -> consecutiveNoMove = 0
                ScrollVerificationStatus.BOUNDARY_REACHED -> return BridgeActionOutcome(
                    ok = false,
                    backend = afterSnap?.backend ?: snap?.backend ?: ExecutionBackend.ACCESSIBILITY,
                    message = "Reached scroll boundary after ${scrollIdx + 1} scroll(s); '${targetText ?: contentDesc ?: resourceId}' not found (${ev.reason})",
                    errorCode = "SCROLL_BOUNDARY_REACHED",
                    data = mapOf(
                        "clicked" to "false",
                        "scrolls_performed" to (scrollIdx + 1).toString(),
                        "scroll_status" to ev.status.name,
                    ),
                )
                ScrollVerificationStatus.TARGET_LOST, ScrollVerificationStatus.GESTURE_CANCELLED ->
                    return BridgeActionOutcome(false, attempt.outcome.backend, ev.reason, ev.status.name)
                else -> {
                    consecutiveNoMove++
                    if (consecutiveNoMove >= 2) break
                }
            }
        }
        return BridgeActionOutcome(
            ok = false,
            backend = ExecutionBackend.ACCESSIBILITY,
            message = "Element '${targetText ?: contentDesc ?: resourceId}' not found after $attempted scroll(s)",
            errorCode = "ELEMENT_NOT_FOUND",
            data = mapOf(
                "clicked" to "false",
                "scrolls_performed" to attempted.toString(),
                "gesture_ms" to totalGestureMs.toString(),
                "stabilize_ms" to totalStabilizeMs.toString(),
            ),
        )
    }

    /** Counts recognizable Calculator keypad elements (`0`..`9`, `+`, `-`, `×`, `÷`, `=`, `AC`). */
    private fun countKeypadButtons(elements: List<SemanticElement>): Int {
        val coreTokens = listOf(
            KeypadToken.D0, KeypadToken.D1, KeypadToken.D2, KeypadToken.D3, KeypadToken.D4,
            KeypadToken.D5, KeypadToken.D6, KeypadToken.D7, KeypadToken.D8, KeypadToken.D9,
            KeypadToken.PLUS, KeypadToken.MINUS, KeypadToken.MULTIPLY, KeypadToken.DIVIDE,
            KeypadToken.EQUALS, KeypadToken.CLEAR,
        )
        return coreTokens.count { KeypadPlanner.findKeypadElement(elements, it) != null }
    }

    /**
     * Waits for Calculator keypad accessibility tree to stabilize with >=10 usable buttons,
     * bypassing the 450ms snapshot cache and falling back to Shizuku XML when Accessibility
     * yields a partial keypad (observed on OnePlus 12R Android 16 after Clear / target restore).
     */
    private suspend fun awaitCalculatorKeypadReady(
        expectedPkg: String?,
        timeoutMs: Long = 2_000L,
        allowShizukuFallback: Boolean = true,
    ): BridgeScreenState? {
        val start = MonotonicClock.nowMs()
        var best: BridgeScreenState? = null
        var bestCount = -1
        while (MonotonicClock.nowMs() - start < timeoutMs) {
            if (bridge.securityManager.isEmergencyStopped) return best
            val snap = captureTargetScreen(
                expectedPackage = expectedPkg,
                maxElements = 120,
                maxChars = 2_400,
                allowShizukuFallback = false,
                allowCache = false,
            )
            val count = countKeypadButtons(snap?.semanticSummary?.elements.orEmpty())
            if (count > bestCount) {
                best = snap
                bestCount = count
            }
            if (count >= 10) return snap
            BridgeEventBus.awaitStabilized(MonotonicClock.nowMs() - 60L, quietWindowMs = 120L, maxWaitMs = 260L)
        }
        if (allowShizukuFallback && bestCount < 10 && bridge.shizukuExecutor.isAvailable()) {
            val shSnap = bridge.shizukuExecutor.readTargetScreen(expectedPkg, maxElements = 120, maxChars = 2_400)
            val shCount = countKeypadButtons(shSnap?.semanticSummary?.elements.orEmpty())
            if (shCount > bestCount && shSnap != null) return shSnap
        }
        return best
    }

    /**
     * Executes a native keypad button sequence (e.g. Calculator `572*36=`) using fresh semantic button
     * matching, pre-existing state verification, bounded post-Clear stabilization, and Shizuku XML fallback.
     * Never substitutes unverified `ACTION_SET_TEXT` on custom formula widgets.
     */
    private suspend fun executeKeypadSequence(
        expectedPkg: String?,
        expression: String,
        clearFirst: Boolean,
        pressEquals: Boolean,
    ): BridgeActionOutcome {
        val tokens = KeypadPlanner.planSequence(expression, clearFirst, pressEquals)
            ?: return BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "Invalid math expression '$expression'", "INVALID_EXPRESSION")
        val expectedResult = KeypadPlanner.evaluateArithmetic(expression)
        var screen = awaitCalculatorKeypadReady(expectedPkg, timeoutMs = 2_000L, allowShizukuFallback = true)
            ?: return BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "Could not inspect keypad screen", "READ_FAILED")

        // Reuse existing exact Calculator state instead of needlessly clearing and re-typing.
        if (expectedResult != null && KeypadPlanner.screenMatchesExpressionAndResult(screen.compressedText, expression, expectedResult)) {
            return BridgeActionOutcome(
                ok = true,
                backend = screen.backend,
                message = "Calculator already displays '$expression' = $expectedResult (reused verified state)",
                data = mapOf(
                    "pressed" to "0",
                    "reused_existing" to "true",
                    "expected_result" to expectedResult,
                    "observed_result" to expectedResult,
                    "result_verified" to "true",
                    "state_persisted" to "true",
                    "screen_preview" to bridge.securityManager.redactSensitiveScreenText(screen.compressedText),
                ),
            )
        }

        var elements = screen.semanticSummary?.elements.orEmpty()
        var lastBackend = screen.backend
        var pressed = 0
        var retriesUsed = 0

        for (tok in tokens) {
            if (bridge.securityManager.isEmergencyStopped) {
                return BridgeActionOutcome(false, lastBackend, "Emergency stop active", "EMERGENCY_STOPPED")
            }
            var btn = KeypadPlanner.findKeypadElement(elements, tok)
            var attempt = 0
            while (btn == null && attempt < 3) {
                attempt++
                retriesUsed++
                // Force fresh uncached capture; fall back to Shizuku XML on final retry if keypad looks partial.
                screen = if (attempt == 3) {
                    awaitCalculatorKeypadReady(expectedPkg, timeoutMs = 1_500L, allowShizukuFallback = true) ?: screen
                } else {
                    BridgeEventBus.awaitStabilized(MonotonicClock.nowMs() - 40L, quietWindowMs = 110L, maxWaitMs = 280L)
                    captureTargetScreen(
                        expectedPackage = expectedPkg, maxElements = 120, maxChars = 2_400,
                        allowShizukuFallback = false, allowCache = false,
                    ) ?: screen
                }
                elements = screen.semanticSummary?.elements.orEmpty()
                btn = KeypadPlanner.findKeypadElement(elements, tok)
            }
            if (btn == null) {
                // If CLEAR is optional and missing on an already empty calculator, continue safely.
                if (tok == KeypadToken.CLEAR) continue
                val keyCount = countKeypadButtons(elements)
                return BridgeActionOutcome(
                    ok = false,
                    backend = lastBackend,
                    message = "Keypad button '${tok.display}' not found after pressing $pressed/${tokens.size} keys (keypadButtons=$keyCount, retries=$retriesUsed)",
                    errorCode = "KEYPAD_BUTTON_NOT_FOUND",
                    data = mapOf(
                        "pressed" to pressed.toString(),
                        "keypad_buttons" to keyCount.toString(),
                        "retries" to retriesUsed.toString(),
                        "expected_result" to (expectedResult ?: ""),
                        "result_verified" to "false",
                    ),
                )
            }
            val clickRes = if (btn.node != null && bridge.accessibilityExecutor.isAvailable()) {
                val a = bridge.accessibilityExecutor.clickNodeWithParent(btn.node)
                if (a.ok) a else if (bridge.shizukuExecutor.isAvailable()) {
                    bridge.shizukuExecutor.tap(btn.bounds.centerX, btn.bounds.centerY)
                } else a
            } else if (bridge.shizukuExecutor.isAvailable()) {
                bridge.shizukuExecutor.tap(btn.bounds.centerX, btn.bounds.centerY)
            } else {
                bridge.accessibilityExecutor.tap(btn.bounds.centerX, btn.bounds.centerY)
            }
            if (!clickRes.ok) {
                return clickRes.copy(data = mapOf("pressed" to pressed.toString(), "result_verified" to "false"))
            }
            lastBackend = clickRes.backend
            pressed++
            if (tok == KeypadToken.CLEAR) {
                // CLEAR triggers formula/layout animations on OxygenOS 16; refresh full keypad uncached!
                BridgeEventBus.awaitStabilized(MonotonicClock.nowMs(), quietWindowMs = 150L, maxWaitMs = 550L)
                screen = awaitCalculatorKeypadReady(expectedPkg, timeoutMs = 1_500L, allowShizukuFallback = false) ?: screen
                elements = screen.semanticSummary?.elements.orEmpty()
            } else {
                delay(55L)
            }
        }

        // Wait via stabilization for live/equals result to render, then verify against expected arithmetic result.
        BridgeEventBus.awaitStabilized(MonotonicClock.nowMs(), quietWindowMs = 180L, maxWaitMs = 600L)
        val after = captureTargetScreen(
            expectedPackage = expectedPkg, maxElements = 100, maxChars = 2_000,
            allowShizukuFallback = true, allowCache = false,
        )
        val resultText = after?.compressedText.orEmpty()
        val verified = expectedResult != null && KeypadPlanner.screenContainsNumericResult(resultText, expectedResult)
        return BridgeActionOutcome(
            ok = true,
            backend = lastBackend,
            message = if (verified) {
                "Pressed $pressed keypad keys for '$expression'; verified result=$expectedResult"
            } else {
                "Pressed $pressed keypad keys for '$expression'; expected result=$expectedResult not confirmed in UI"
            },
            data = buildMap {
                put("pressed", pressed.toString())
                put("retries", retriesUsed.toString())
                put("expected_result", expectedResult ?: "")
                put("observed_result", if (verified) expectedResult.orEmpty() else "")
                put("result_verified", verified.toString())
                put("state_persisted", verified.toString())
                put("screen_preview", bridge.securityManager.redactSensitiveScreenText(resultText))
            },
        )
    }

    /** Executes 1..8 independently validated and security-gated sub-commands sequentially. */
    private suspend fun executeBatch(
        steps: JsonArray,
        parentCommand: BridgeCommand,
        session: TaskSession,
        expectedTargetPackage: String?,
        safeFieldCallback: ((String) -> Boolean)?,
        onChildResult: ((BridgeAction, BridgeCommand, BridgeResult, VerificationOutcome) -> Unit)?,
    ): BridgeActionOutcome {
        var currentTarget = expectedTargetPackage
        var verifiedSteps = 0
        var executedSteps = 0
        val summaries = ArrayList<String>()
        fun batchData() = mapOf(
            "executed_steps" to executedSteps.toString(),
            "verified_steps" to verifiedSteps.toString(),
            "total_steps" to steps.size.toString(),
            "target_package" to currentTarget.orEmpty(),
        )

        for ((idx, item) in steps.withIndex()) {
            if (bridge.securityManager.isEmergencyStopped || !session.isActive) {
                return BridgeActionOutcome(
                    ok = false,
                    backend = ExecutionBackend.ACCESSIBILITY,
                    message = "Batch halted at step $idx due to cancellation/emergency stop",
                    errorCode = "BATCH_INTERRUPTED",
                    data = batchData(),
                )
            }
            val obj = item as? JsonObject ?: return BridgeActionOutcome(false, ExecutionBackend.NONE, "Invalid step[$idx] object", "INVALID_STEP", data = batchData())
            val subCmd = BridgeJson.strict.decodeFromString(BridgeCommand.serializer(), obj.toString())
                .copy(
                    parentTaskId = parentCommand.parentTaskId ?: parentCommand.taskId,
                    requestId = parentCommand.requestId,
                    stepIndex = idx + 1,
                )
            val valid = BridgeSchemaValidator.validate(subCmd, obj)
            if (valid !is CommandValidationResult.Valid) {
                return BridgeActionOutcome(false, ExecutionBackend.NONE, "Batch step[$idx] rejected", "BATCH_VALIDATION_FAILED", data = batchData())
            }
            when (val adm = bridge.sessionManager.admitCommand(valid.command)) {
                is AdmissionResult.Rejected -> {
                    return BridgeActionOutcome(false, ExecutionBackend.NONE, "Batch step[$idx] denied: ${adm.reason}", adm.errorCode, data = batchData())
                }
                is AdmissionResult.Accepted -> Unit
            }
            val (subRes, subVer) = execute(
                command = valid.command,
                action = valid.action,
                session = bridge.sessionManager.current() ?: session,
                safeFieldCallback = safeFieldCallback,
                expectedTargetPackage = currentTarget,
            )
            onChildResult?.invoke(valid.action, valid.command, subRes, subVer)
            executedSteps++
            if (subRes.verified == true) verifiedSteps++
            if (subRes.verified == true && valid.action in setOf(BridgeAction.OPEN_APP, BridgeAction.OPEN_SETTINGS, BridgeAction.SEARCH_WEB)) {
                currentTarget = (subRes.data?.get("foreground_package") as? JsonPrimitive)?.contentOrNull
                    ?: (subRes.data?.get("captured_package") as? JsonPrimitive)?.contentOrNull
                    ?: currentTarget
            }
            val info = if (valid.action in setOf(
                    BridgeAction.GET_BATTERY_INFO, BridgeAction.GET_MEMORY_INFO, BridgeAction.GET_STORAGE_INFO,
                    BridgeAction.GET_DEVICE_INFO, BridgeAction.GET_NETWORK_INFO,
                ) && subRes.verified == true) " " + bridge.securityManager.redactSensitiveScreenText(subRes.result).take(120) else ""
            summaries.add("${idx + 1}:${valid.action.wireName}=${subRes.status}(${subVer.stage.name})$info")
            if (subRes.status != BridgeResult.STATUS_SUCCESS || subRes.verified != true) {
                return BridgeActionOutcome(
                    ok = false,
                    backend = ExecutionBackend.ACCESSIBILITY,
                    message = "Batch stopped at step ${idx + 1} (${valid.action.wireName}): ${subRes.result} | ${summaries.joinToString(", ")}",
                    errorCode = subRes.errorCode ?: "BATCH_STEP_FAILED",
                    data = batchData(),
                )
            }
        }
        return BridgeActionOutcome(
            ok = true,
            backend = ExecutionBackend.ACCESSIBILITY,
            message = "Batch completed ($executedSteps/${steps.size}, verified=$verifiedSteps): ${summaries.joinToString(", ")}",
            data = batchData(),
        )
    }

    private suspend fun findInShizukuElements(
        expectedPkg: String?,
        targetText: String?,
        contentDesc: String?,
        resourceId: String?,
    ): SemanticElement? {
        if (!bridge.shizukuExecutor.isAvailable()) return null
        val screen = bridge.shizukuExecutor.readTargetScreen(expectedPkg, maxElements = 120, maxChars = 4_000) ?: return null
        val els = screen.semanticSummary?.elements ?: return null
        if (!resourceId.isNullOrBlank()) {
            els.firstOrNull { it.resourceId == resourceId || it.resourceId?.endsWith(resourceId) == true }?.let { return it }
        }
        if (!contentDesc.isNullOrBlank()) {
            val needle = contentDesc.lowercase(Locale.ROOT)
            els.firstOrNull { it.contentDesc?.lowercase(Locale.ROOT)?.contains(needle) == true }?.let { return it }
        }
        if (!targetText.isNullOrBlank()) {
            val needle = targetText.lowercase(Locale.ROOT)
            els.firstOrNull { it.label.lowercase(Locale.ROOT) == needle }?.let { return it }
            els.firstOrNull { it.label.lowercase(Locale.ROOT).contains(needle) }?.let { return it }
        }
        return null
    }

    private fun launchViaContext(pkg: String): BridgeActionOutcome = try {
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return BridgeActionOutcome(false, ExecutionBackend.NONE, "No launch intent for '$pkg'", "LAUNCH_FAILED")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        BridgeActionOutcome(true, ExecutionBackend.NONE, "Launched $pkg via standard intent")
    } catch (t: Throwable) {
        BridgeActionOutcome(false, ExecutionBackend.NONE, t.message ?: "Launch failed", "LAUNCH_FAILED")
    }

    private fun launchBrowserSearch(query: String, browserPkg: String?): BridgeActionOutcome = try {
        val encoded = URLEncoder.encode(query, Charsets.UTF_8.name())
        val uri = Uri.parse("https://www.google.com/search?q=$encoded")
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!browserPkg.isNullOrBlank()) setPackage(browserPkg)
        }
        context.startActivity(intent)
        BridgeActionOutcome(true, ExecutionBackend.NONE, "Opened Google search for '$query'")
    } catch (t: Throwable) {
        BridgeActionOutcome(false, ExecutionBackend.NONE, t.message ?: "Browser search failed", "SEARCH_FAILED")
    }

    companion object {
        private val needsBeforeSnapshot = setOf(
            BridgeAction.SCROLL,
            BridgeAction.SCROLL_AND_CLICK,
            BridgeAction.CLICK_ELEMENT,
            BridgeAction.TAP,
            BridgeAction.TYPE_TEXT,
            BridgeAction.ENTER_TEXT,
            BridgeAction.ENTER_KEYPAD_SEQUENCE,
            BridgeAction.BACK,
            BridgeAction.GO_BACK,
            BridgeAction.HOME,
            BridgeAction.GO_HOME,
        )

        private val mutatingActions = setOf(
            BridgeAction.OPEN_APP,
            BridgeAction.SEARCH_WEB,
            BridgeAction.SCROLL,
            BridgeAction.SCROLL_AND_CLICK,
            BridgeAction.CLICK_ELEMENT,
            BridgeAction.TAP,
            BridgeAction.TYPE_TEXT,
            BridgeAction.ENTER_TEXT,
            BridgeAction.ENTER_KEYPAD_SEQUENCE,
            BridgeAction.BACK,
            BridgeAction.GO_BACK,
            BridgeAction.HOME,
            BridgeAction.GO_HOME,
        )

        /** Pure JVM-testable semantic UI node resolver (actionable-parent aware). */
        internal fun findSemanticNode(
            roots: List<UiNode>,
            targetText: String? = null,
            contentDesc: String? = null,
            resourceId: String? = null,
            index: Int? = null,
        ): UiNode? = SemanticScreenBuilder.findSemanticNode(roots, targetText, contentDesc, resourceId, index)
    }

    fun findChromePackage(): String? {
        val pm = context.packageManager
        val known = listOf("com.android.chrome", "com.brave.browser", "org.mozilla.firefox", "com.microsoft.emmx")
        known.firstOrNull { pm.getLaunchIntentForPackage(it) != null }?.let { return it }
        return when (val r = appResolver.resolve("chrome")) {
            is AppResolveResult.Exact -> r.app.packageName
            is AppResolveResult.Ambiguous -> r.candidates.firstOrNull()?.packageName
            is AppResolveResult.NotFound -> null
        }
    }

    /** Native-first structured device telemetry with optional Shizuku shell fallback (zero AI cycles). */
    suspend fun runDeviceInfo(capability: String): DeviceInfoResult {
        val nativeRes = when (capability) {
            "get_battery_info" -> nativeInfo.getBatteryInfo()
            "get_memory_info" -> nativeInfo.getMemoryInfo()
            "get_storage_info" -> nativeInfo.getStorageInfo()
            "get_device_info" -> nativeInfo.getDeviceInfo()
            "get_network_info" -> nativeInfo.getNetworkInfo()
            else -> DeviceInfoResult(capability, false, NativeDeviceInfoBackend.SOURCE, "Unknown info capability '$capability'", errorCode = "UNKNOWN_CAPABILITY")
        }
        if (nativeRes.ok || !structuredShell.isAvailable()) return nativeRes

        val shellCap = when (capability) {
            "get_battery_info" -> ShellCapability.DUMPSYS_BATTERY
            "get_memory_info" -> ShellCapability.PROC_MEMINFO
            "get_storage_info" -> ShellCapability.DF_H
            "get_device_info" -> ShellCapability.GETPROP_MODEL
            "get_network_info" -> ShellCapability.IP_ADDR
            else -> return nativeRes
        }
        val sr = structuredShell.execute(shellCap)
        return if (sr.ok) {
            DeviceInfoResult(
                capability = capability,
                ok = true,
                source = sr.source,
                summary = sr.summary,
                fields = sr.parsedFields,
                durationMs = sr.durationMs,
            )
        } else {
            nativeRes
        }
    }

    private fun toOutcome(info: DeviceInfoResult): BridgeActionOutcome = BridgeActionOutcome(
        ok = info.ok,
        backend = if (info.source.startsWith("shizuku")) ExecutionBackend.SHIZUKU else ExecutionBackend.NONE,
        message = info.summary,
        errorCode = info.errorCode,
        durationMs = info.durationMs,
        data = info.fields + ("source" to info.source) + ("capability" to info.capability),
    )

    /**
     * Opens a recognized Settings destination via standard Android Settings intents first
     * (supporting OEM delegation like `com.android.settings` -> `com.oplus.battery`), then
     * falls back to Accessibility scroll-and-click if no intent resolves or opens the target.
     */
    suspend fun openSettingsDestination(dest: SettingsDestination): BridgeActionOutcome {
        val start = MonotonicClock.nowMs()
        invalidateSnapshotCache()

        // 1. Standard Android Settings intent fast-path (no hardcoded coordinates, no OEM-only package names!).
        for (action in dest.intentActions) {
            val intent = Intent(action).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val resolved = intent.resolveActivity(context.packageManager)
            if (resolved == null) continue
            val launched = runCatching { context.startActivity(intent); true }.getOrDefault(false)
            if (!launched) continue
            val expectedPkg = resolved.packageName
            val after = bridge.accessibilityExecutor.awaitForegroundPackage(expectedPkg, timeoutMs = 2_800L)
            val obsPkg = after.packageName
            val accepted = obsPkg == expectedPkg ||
                obsPkg == BridgeConstants.SETTINGS_PACKAGE ||
                (obsPkg != null && TargetNavigationTracker.classifyTransition(
                    BridgeConstants.SETTINGS_PACKAGE, obsPkg, "open_app", dest.label, context.packageName,
                ).first == TransitionClassification.AUTHORIZED_DELEGATION)
            if (accepted && obsPkg != null) {
                BridgeEventBus.awaitStabilized(start, quietWindowMs = 150L, maxWaitMs = 500L)
                val snap = captureTargetScreen(
                    expectedPackage = obsPkg, maxElements = 50, maxChars = 1_200,
                    allowShizukuFallback = false, allowCache = false,
                )
                val sem = snap?.semanticSummary
                val previewLow = snap?.compressedText?.lowercase(Locale.ROOT).orEmpty()
                val destVerified = dest.key == "root" ||
                    obsPkg.contains(dest.key, ignoreCase = true) ||
                    dest.expectedKeywords.any { previewLow.contains(it) }
                return BridgeActionOutcome(
                    ok = destVerified,
                    backend = ExecutionBackend.ACCESSIBILITY,
                    message = if (destVerified) {
                        "Opened ${dest.label} settings ($obsPkg) via $action"
                    } else {
                        "Launched $action ($obsPkg) but ${dest.label} destination keywords not confirmed"
                    },
                    errorCode = if (destVerified) null else "DESTINATION_UNVERIFIED",
                    durationMs = (MonotonicClock.nowMs() - start).coerceAtLeast(0L),
                    data = buildMap {
                        put("foreground_package", obsPkg)
                        put("captured_package", sem?.capturedPackage ?: snap?.packageName ?: obsPkg)
                        put("intent_action", action)
                        put("destination_verified", destVerified.toString())
                        put("source", "android_settings_intent")
                        if (sem != null) {
                            put("raw_nodes", sem.totalCapturedNodes.toString())
                            put("visible_nodes", sem.visibleNodes.toString())
                            put("semantic_nodes", sem.semanticNodes.toString())
                            put("returned_nodes", sem.returnedNodes.toString())
                            put("scroll_more", sem.hasScrollMore.toString())
                        }
                        put("screen_preview", bridge.securityManager.redactSensitiveScreenText(snap?.compressedText.orEmpty()))
                    },
                )
            }
        }

        // 2. Fallback: open Settings root and use semantic scroll-and-click (which skips editable search boxes!).
        val rootOpen = if (bridge.accessibilityExecutor.isAvailable()) {
            bridge.accessibilityExecutor.openApp(BridgeConstants.SETTINGS_PACKAGE)
        } else {
            launchViaContext(BridgeConstants.SETTINGS_PACKAGE)
        }
        if (!rootOpen.ok) return rootOpen
        if (dest.key == "root") {
            return rootOpen.copy(
                durationMs = (MonotonicClock.nowMs() - start).coerceAtLeast(0L),
                data = rootOpen.data + ("destination_verified" to "true") + ("foreground_package" to BridgeConstants.SETTINGS_PACKAGE),
            )
        }
        bridge.accessibilityExecutor.awaitForegroundPackage(BridgeConstants.SETTINGS_PACKAGE, timeoutMs = 2_800L)
        val clickRes = executeScrollAndClick(
            expectedPkg = BridgeConstants.SETTINGS_PACKAGE,
            targetText = dest.label,
            contentDesc = dest.label,
            resourceId = null,
            direction = "down",
            maxScrolls = 5,
        )
        BridgeEventBus.awaitStabilized(MonotonicClock.nowMs() - 40L, quietWindowMs = 150L, maxWaitMs = 550L)
        val finalFg = bridge.accessibilityExecutor.foregroundPackage()
        val snap = finalFg?.let {
            captureTargetScreen(expectedPackage = it, maxElements = 50, maxChars = 1_200, allowShizukuFallback = false, allowCache = false)
        }
        val previewLow = snap?.compressedText?.lowercase(Locale.ROOT).orEmpty()
        val destVerified = clickRes.ok && (
            finalFg?.contains(dest.key, ignoreCase = true) == true ||
                dest.expectedKeywords.any { previewLow.contains(it) }
            )
        return clickRes.copy(
            ok = destVerified,
            errorCode = if (destVerified) null else (clickRes.errorCode ?: "DESTINATION_UNVERIFIED"),
            durationMs = (MonotonicClock.nowMs() - start).coerceAtLeast(0L),
            data = clickRes.data + buildMap {
                put("foreground_package", finalFg.orEmpty())
                put("fallback", "scroll_and_click")
                put("destination_verified", destVerified.toString())
                snap?.semanticSummary?.let { sem ->
                    put("captured_package", sem.capturedPackage ?: finalFg.orEmpty())
                    put("raw_nodes", sem.totalCapturedNodes.toString())
                    put("visible_nodes", sem.visibleNodes.toString())
                    put("semantic_nodes", sem.semanticNodes.toString())
                    put("returned_nodes", sem.returnedNodes.toString())
                    put("scroll_more", sem.hasScrollMore.toString())
                }
                snap?.compressedText?.takeIf { it.isNotBlank() }?.let {
                    put("screen_preview", bridge.securityManager.redactSensitiveScreenText(it))
                }
            },
        )
    }

    /** Event-driven bounded wait for search results to appear after typing into a search input. */
    suspend fun awaitSearchResultsReady(expectedPkg: String?, beforeHash: Int, timeoutMs: Long = 1_800L): BridgeScreenState? {
        val start = MonotonicClock.nowMs()
        while (MonotonicClock.nowMs() - start < timeoutMs) {
            BridgeEventBus.awaitStabilized(start, quietWindowMs = 160L, maxWaitMs = 260L)
            val snap = captureTargetScreen(
                expectedPackage = expectedPkg,
                maxElements = 60,
                maxChars = 1_500,
                allowShizukuFallback = false,
                allowCache = false,
            )
            if (snap != null && snap.structuralHash != beforeHash && (snap.semanticSummary?.semanticNodes ?: 0) >= 2) {
                return snap
            }
        }
        return null
    }
}
