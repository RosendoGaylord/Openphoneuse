package com.phoneuse.bridge

import com.phoneuse.agent.GlobalAction
import com.phoneuse.agent.SettleKind
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.screen.UiNode
import com.phoneuse.service.PhoneUseAccessibilityService

/**
 * Primary deterministic execution backend wrapping Luimas's existing [PhoneUseAccessibilityService].
 * Reuses [com.phoneuse.service.AccessibilityTreeReader], [com.phoneuse.service.AndroidTextEntry],
 * and [TreeCompressor] without modifying existing Luimas workflows.
 */
class AccessibilityExecutor : BridgeExecutor {
    override val backend: ExecutionBackend = ExecutionBackend.ACCESSIBILITY

    override fun isAvailable(): Boolean = PhoneUseAccessibilityService.instance?.isConnectionLive() == true

    private fun service(): PhoneUseAccessibilityService? =
        PhoneUseAccessibilityService.instance?.takeIf { it.isConnectionLive() }

    /**
     * Reads the current Accessibility tree directly from [AccessibilityTreeReader] on `Dispatchers.IO`
     * (matching `AccessibilityDeviceController` / `AndroidTextEntry`), without reusing any cached
     * `settledSample`. Uses `MAX_NODES = 3000` so bottom composer nodes in long chats are never truncated.
     */
    suspend fun readFreshSnapshot(maxNodes: Int = com.phoneuse.service.AccessibilityTreeReader.MAX_NODES): BridgeScreenState? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            readFreshSnapshotSync(maxNodes)
        }

    private fun readFreshSnapshotSync(maxNodes: Int = com.phoneuse.service.AccessibilityTreeReader.MAX_NODES): BridgeScreenState? {
        val s = service() ?: return null
        return try {
            val metrics = s.resources.displayMetrics
            val bounds = runCatching {
                (s.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager)
                    .currentWindowMetrics.bounds
            }.getOrNull()
            val width = bounds?.width() ?: metrics.widthPixels
            val height = bounds?.height() ?: metrics.heightPixels
            val snap = com.phoneuse.service.AccessibilityTreeReader(s).snapshot(
                displayWidth = width,
                displayHeight = height,
                density = metrics.density,
                deadline = android.os.SystemClock.uptimeMillis() + 3_500L,
                maxNodes = maxNodes,
            )
            val compressed = TreeCompressor.compress(snap)
            val lines = compressed.text.lines().take(maxNodes).joinToString("\n")
            val rawNodeCount = countNodes(snap.roots)
            val semantic = SemanticScreenBuilder.build(
                snapshot = snap,
                expectedPackage = null,
                actualForegroundPackage = snap.packageName,
                backend = backend,
                maxElements = 90,
                maxChars = 2_400,
            )
            BridgeScreenState(
                packageName = snap.packageName,
                displayWidth = snap.displayWidth,
                displayHeight = snap.displayHeight,
                nodeCount = rawNodeCount,
                compressedText = semantic.formattedText,
                structuralHash = TreeCompressor.stabilityHash(snap),
                snapshot = snap,
                backend = backend,
                truncated = semantic.truncated,
                semanticSummary = semantic,
            )
        } catch (t: Throwable) {
            BridgeEventLog.warn("AccessibilityExecutor", "readFreshSnapshot failed: ${t.message}", backend = backend)
            null
        }
    }

    /**
     * Reads the **full** Accessibility tree (`MAX_NODES = 3000`) and selects strictly the target
     * window matching [expectedPackage], retrying transiently during app-switch animations.
     * Avoids capturing System UI, ChatGPT, or Luimas when inspecting a separate target app.
     */
    suspend fun readTargetSnapshot(
        expectedPackage: String?,
        maxElements: Int = 80,
        maxChars: Int = 2_000,
        timeoutMs: Long = 2_500L,
        redactor: (String) -> String = { it },
    ): BridgeScreenState? {
        val start = System.currentTimeMillis()
        ChatGPTResponseObserver.beginSession()
        try {
            var last: BridgeScreenState? = null
            while (true) {
                val raw = readFreshSnapshot(com.phoneuse.service.AccessibilityTreeReader.MAX_NODES)
                if (raw?.snapshot != null) {
                    val semantic = SemanticScreenBuilder.build(
                        snapshot = raw.snapshot,
                        expectedPackage = expectedPackage,
                        actualForegroundPackage = raw.packageName,
                        backend = backend,
                        maxElements = maxElements,
                        maxChars = maxChars,
                        redactor = redactor,
                    )
                    val enriched = raw.copy(
                        packageName = semantic.capturedPackage ?: raw.packageName,
                        compressedText = semantic.formattedText,
                        truncated = semantic.truncated,
                        semanticSummary = semantic,
                    )
                    last = enriched
                    val good = when {
                        expectedPackage.isNullOrBlank() -> semantic.returnedNodes > 0
                        semantic.windowMatchStatus == WindowMatchStatus.EXACT_TARGET && semantic.returnedNodes > 0 -> true
                        semantic.windowMatchStatus == WindowMatchStatus.SYSTEM_DIALOG -> true
                        else -> false
                    }
                    if (good) return enriched
                }
                if (System.currentTimeMillis() - start >= timeoutMs) return last
                val woke = ChatGPTResponseObserver.awaitEventOrTimeout(260L)
                if (woke) kotlinx.coroutines.delay(90L)
            }
        } finally {
            ChatGPTResponseObserver.endSession()
        }
    }

    /** Event-driven bounded wait for browser foreground and/or query text after a search intent. */
    suspend fun awaitBrowserSearchReady(
        query: String,
        expectedBrowserPkg: String? = null,
        beforePackage: String? = null,
        timeoutMs: Long = 4_500L,
    ): BridgeScreenState? {
        val start = System.currentTimeMillis()
        val queryTerms = query.split(Regex("""\s+""")).filter { it.length >= 3 }
        ChatGPTResponseObserver.beginSession()
        try {
            var last: BridgeScreenState? = null
            while (true) {
                val snap = readFreshSnapshot(com.phoneuse.service.AccessibilityTreeReader.MAX_NODES)
                if (snap != null) {
                    last = snap
                    val pkg = snap.packageName
                    val switched = pkg != null && pkg != beforePackage && pkg != "ai.luimas.assistant" && pkg != "com.android.systemui"
                    val pkgOk = expectedBrowserPkg == null || pkg == expectedBrowserPkg
                    val querySeen = query.isNotBlank() && (
                        snap.compressedText.contains(query, ignoreCase = true) ||
                            (queryTerms.isNotEmpty() && queryTerms.count { snap.compressedText.contains(it, ignoreCase = true) } >= (queryTerms.size + 1) / 2)
                        )
                    if (switched && pkgOk && (querySeen || (snap.semanticSummary?.returnedNodes ?: 0) >= 6)) {
                        if (querySeen || System.currentTimeMillis() - start >= 1_800L) return snap
                    }
                }
                if (System.currentTimeMillis() - start >= timeoutMs) return last
                val woke = ChatGPTResponseObserver.awaitEventOrTimeout(320L)
                if (woke) kotlinx.coroutines.delay(140L)
            }
        } finally {
            ChatGPTResponseObserver.endSession()
        }
    }

    /**
     * Independently determines the foreground package and active window state across:
     * 1. Fresh `AccessibilityTreeReader` window snapshot (preserving `ownAppInFront` -> `ai.luimas.assistant`).
     * 2. Direct `service.rootInActiveWindow?.packageName`.
     * 3. Direct `service.windows` app package list.
     */
    suspend fun inspectForegroundWindow(): ForegroundWindowReport =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            inspectForegroundWindowSync()
        }

    private fun inspectForegroundWindowSync(): ForegroundWindowReport {
        val s = service() ?: return ForegroundWindowReport(
            packageName = null,
            ownAppInFront = false,
            activeWindowPackage = null,
            windowPackages = emptyList(),
            activeIsSystem = false,
            keyboardVisible = false,
            nodeCount = 0,
            source = "none",
            detail = "Accessibility Service not connected",
        )
        val ownPkg = s.packageName
        val rootActivePkg = runCatching { s.rootInActiveWindow?.packageName?.toString() }.getOrNull()
        val windowPkgs = runCatching {
            s.windows.mapNotNull { w ->
                if (w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) {
                    runCatching { w.root?.packageName?.toString() }.getOrNull()
                } else null
            }.distinct()
        }.getOrDefault(emptyList())

        val fresh = readFreshSnapshotSync(maxNodes = 400)
        val snap = fresh?.snapshot
        val ownInFront = snap?.ownAppInFront == true ||
            (rootActivePkg == ownPkg && (snap?.packageName == null || snap.packageName == ownPkg)) ||
            (snap?.packageName == null && ownPkg in windowPkgs && windowPkgs.size == 1)

        val effectivePkg = when {
            snap?.packageName != null -> snap.packageName
            !rootActivePkg.isNullOrBlank() && rootActivePkg != "com.android.systemui" -> rootActivePkg
            ownInFront -> ownPkg
            windowPkgs.firstOrNull { it != ownPkg } != null -> windowPkgs.first { it != ownPkg }
            else -> rootActivePkg
        }
        val source = when {
            snap?.packageName != null -> "windows_snapshot"
            ownInFront && snap?.ownAppInFront == true -> "windows_snapshot(own_app)"
            !rootActivePkg.isNullOrBlank() -> "rootInActiveWindow"
            windowPkgs.isNotEmpty() -> "windows_list"
            else -> "none"
        }
        val detail = buildString {
            append("src=$source")
            if (ownInFront) append(" ownAppInFront=true")
            if (rootActivePkg != null) append(" rootActive=$rootActivePkg")
            if (windowPkgs.isNotEmpty()) append(" windows=${windowPkgs.joinToString(",")}")
        }
        return ForegroundWindowReport(
            packageName = effectivePkg,
            ownAppInFront = ownInFront,
            activeWindowPackage = rootActivePkg,
            windowPackages = windowPkgs,
            activeIsSystem = snap?.activeIsSystem ?: false,
            keyboardVisible = snap?.keyboardVisible ?: false,
            nodeCount = fresh?.nodeCount ?: 0,
            source = source,
            detail = detail,
        )
    }

    /** Event-driven bounded wait until [targetPackage] is in foreground (tolerating transient launcher animations). */
    suspend fun awaitForegroundPackage(targetPackage: String, timeoutMs: Long = 4_500L): ForegroundWindowReport {
        val start = System.currentTimeMillis()
        ChatGPTResponseObserver.beginSession()
        try {
            var last = inspectForegroundWindow()
            var stableOtherTicks = 0
            while (System.currentTimeMillis() - start < timeoutMs) {
                if (last.packageName == targetPackage) return last
                if (!TargetNavigationTracker.isLauncherPackage(last.packageName) &&
                    last.packageName != null &&
                    last.packageName != "com.android.systemui" &&
                    last.packageName != service()?.packageName
                ) {
                    stableOtherTicks++
                    // If a completely different non-launcher app stayed active past half the timeout, stop waiting early.
                    if (stableOtherTicks >= 6 && System.currentTimeMillis() - start >= timeoutMs / 2) return last
                } else {
                    stableOtherTicks = 0
                }
                ChatGPTResponseObserver.awaitEventOrTimeout(220L)
                last = inspectForegroundWindow()
            }
            return last
        } finally {
            ChatGPTResponseObserver.endSession()
        }
    }

    override suspend fun foregroundPackage(): String? = inspectForegroundWindow().packageName

    override suspend fun readScreen(maxNodes: Int): BridgeScreenState? = readFreshSnapshot(maxNodes)

    override suspend fun openApp(packageName: String): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        val s = service() ?: return BridgeActionOutcome(false, backend, "Accessibility Service not connected", "ACCESSIBILITY_OFF")
        return try {
            val ok = s.controller.launchApp(packageName, fresh = false)
            if (ok) awaitForegroundPackage(packageName, timeoutMs = 4_500L)
            BridgeActionOutcome(
                ok = ok,
                backend = backend,
                message = if (ok) "Launched $packageName" else "Package '$packageName' could not be launched",
                errorCode = if (ok) null else "LAUNCH_FAILED",
                durationMs = System.currentTimeMillis() - start,
            )
        } catch (t: Throwable) {
            BridgeActionOutcome(false, backend, t.message ?: "Launch exception", "LAUNCH_EXCEPTION", System.currentTimeMillis() - start)
        }
    }

    override suspend fun scroll(direction: String): BridgeActionOutcome {
        val res = scrollOnceWithStabilization(direction, slow = false, expectedPackage = null)
        return res.outcome
    }

    data class StabilizedScrollAttempt(
        val outcome: BridgeActionOutcome,
        val containerCanScrollMore: Boolean?,
        val scrollEvent: ScrollEventInfo?,
        val gestureMs: Long,
        val stabilizeMs: Long,
        val usedSwipeFallback: Boolean,
    )

    /**
     * Executes ONE scroll attempt using the Phase 3.3 hierarchy:
     * 1. Axis-matching visible scrollable container (`ScrollController.selectScrollableContainer`).
     * 2. Native Accessibility scroll action, falling back to safe viewport-relative swipe (~65%).
     * 3. Event-driven stabilization via `BridgeEventBus.awaitStabilized` (never large blind sleeps).
     */
    suspend fun scrollOnceWithStabilization(
        direction: String,
        slow: Boolean = false,
        expectedPackage: String? = null,
        isCancelled: () -> Boolean = { false },
    ): StabilizedScrollAttempt {
        val start = MonotonicClock.nowMs()
        val s = service() ?: return StabilizedScrollAttempt(
            BridgeActionOutcome(false, backend, "Accessibility Service not connected", "ACCESSIBILITY_OFF"),
            null, null, 0L, 0L, false,
        )
        return try {
            val snapState = readFreshSnapshot(com.phoneuse.service.AccessibilityTreeReader.MAX_NODES)
            val snap = snapState?.snapshot
            val roots = if (snap != null) {
                SemanticScreenBuilder.selectTargetRoots(snap, expectedPackage).roots.ifEmpty { snap.appRoots }
            } else emptyList()
            val container = if (snap != null) {
                ScrollController.selectScrollableContainer(roots, direction, snap.displayWidth, snap.displayHeight)
            } else null
            val canScrollMore = when (direction.lowercase(java.util.Locale.ROOT)) {
                "down", "right" -> container?.moreAfter
                "up", "left" -> container?.moreBefore
                else -> null
            }

            val dispatchAt = MonotonicClock.nowMs()
            var usedSwipe = false
            // Prefer deliberate swipe when slow=true so animations visibly travel a controlled distance.
            var ok = if (!slow && container != null) {
                s.controller.scroll(container, direction)
            } else false

            if (!ok && !isCancelled()) {
                val width = snap?.displayWidth ?: s.resources.displayMetrics.widthPixels
                val height = snap?.displayHeight ?: s.resources.displayMetrics.heightPixels
                val bounds = container?.bounds ?: com.phoneuse.screen.Bounds(0, 0, width, height)
                val spec = ScrollController.computeSwipeGesture(bounds, direction, width, height, slow = slow)
                if (spec != null) {
                    usedSwipe = true
                    ok = s.controller.swipe(spec.startX, spec.startY, spec.endX, spec.endY, spec.durationMs)
                }
            }
            val gestureMs = (MonotonicClock.nowMs() - dispatchAt).coerceAtLeast(0L)
            val stabilizeMs = if (ok && !isCancelled()) {
                val quiet = if (slow) ScrollController.SLOW_SETTLE_GAP_MS else 180L
                val maxW = if (slow) 1_100L else 750L
                BridgeEventBus.awaitStabilized(dispatchAt, quietWindowMs = quiet, maxWaitMs = maxW, isCancelled = isCancelled)
            } else 0L
            val ev = BridgeEventBus.scrollEventSince(dispatchAt, expectedPackage)
            val totalMs = (MonotonicClock.nowMs() - start).coerceAtLeast(0L)
            StabilizedScrollAttempt(
                outcome = BridgeActionOutcome(
                    ok = ok,
                    backend = backend,
                    message = if (ok) {
                        "Scrolled $direction (slow=$slow, swipe=$usedSwipe, gesture=${gestureMs}ms, settle=${stabilizeMs}ms)"
                    } else "Scroll $direction failed",
                    errorCode = if (ok) null else "SCROLL_FAILED",
                    durationMs = totalMs,
                ),
                containerCanScrollMore = canScrollMore,
                scrollEvent = ev,
                gestureMs = gestureMs,
                stabilizeMs = stabilizeMs,
                usedSwipeFallback = usedSwipe,
            )
        } catch (t: Throwable) {
            StabilizedScrollAttempt(
                BridgeActionOutcome(false, backend, t.message ?: "Scroll exception", "SCROLL_EXCEPTION", MonotonicClock.nowMs() - start),
                null, null, 0L, 0L, false,
            )
        }
    }

    override suspend fun tap(x: Int, y: Int): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        val s = service() ?: return BridgeActionOutcome(false, backend, "Accessibility Service not connected", "ACCESSIBILITY_OFF")
        return try {
            val ok = s.controller.tap(x, y)
            if (ok) s.controller.settleAfterAction(null, SettleKind.ACTION)
            BridgeActionOutcome(
                ok = ok,
                backend = backend,
                message = if (ok) "Tapped ($x,$y)" else "Tap ($x,$y) cancelled or rejected",
                errorCode = if (ok) null else "TAP_FAILED",
                durationMs = System.currentTimeMillis() - start,
            )
        } catch (t: Throwable) {
            BridgeActionOutcome(false, backend, t.message ?: "Tap exception", "TAP_EXCEPTION", System.currentTimeMillis() - start)
        }
    }

    suspend fun clickNode(node: UiNode): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        val s = service() ?: return BridgeActionOutcome(false, backend, "Accessibility Service not connected", "ACCESSIBILITY_OFF")
        return try {
            val ok = s.controller.click(node, long = false)
            if (ok) s.controller.settleAfterAction(null, SettleKind.ACTION)
            BridgeActionOutcome(
                ok = ok,
                backend = backend,
                message = if (ok) "Clicked node" else "Node click failed",
                errorCode = if (ok) null else "CLICK_FAILED",
                durationMs = System.currentTimeMillis() - start,
            )
        } catch (t: Throwable) {
            BridgeActionOutcome(false, backend, t.message ?: "Click exception", "CLICK_EXCEPTION", System.currentTimeMillis() - start)
        }
    }

    /**
     * Clicks the Send button node, optionally falling back to a single coordinate tap inside
     * the button's verified bounds if `ACTION_CLICK` returns false (diagnostic sessions only).
     */
    suspend fun clickSendWithFallback(sendNode: UiNode, allowCoordFallback: Boolean): BridgeActionOutcome {
        val clicked = clickNode(sendNode)
        if (clicked.ok || !allowCoordFallback) return clicked
        val cx = sendNode.bounds.centerX
        val cy = sendNode.bounds.centerY
        if (cx <= 0 || cy <= 0) return clicked
        BridgeEventLog.info("AccessibilityExecutor", "ACTION_CLICK returned false on Send; trying bounds tap ($cx,$cy)")
        val tapped = tap(cx, cy)
        return tapped.copy(
            message = if (tapped.ok) "Send activated via bounds tap ($cx,$cy)" else "Send click & bounds tap failed: ${tapped.message}",
        )
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        val s = service() ?: return BridgeActionOutcome(false, backend, "Accessibility Service not connected", "ACCESSIBILITY_OFF")
        return try {
            val ok = s.controller.swipe(x1, y1, x2, y2, durationMs)
            BridgeActionOutcome(
                ok = ok,
                backend = backend,
                message = if (ok) "Swiped ($x1,$y1)->($x2,$y2)" else "Swipe failed",
                errorCode = if (ok) null else "SWIPE_FAILED",
                durationMs = System.currentTimeMillis() - start,
            )
        } catch (t: Throwable) {
            BridgeActionOutcome(false, backend, t.message ?: "Swipe exception", "SWIPE_EXCEPTION", System.currentTimeMillis() - start)
        }
    }

    override suspend fun typeText(text: String, targetHint: String?, resourceId: String?, index: Int?): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        val s = service() ?: return BridgeActionOutcome(false, backend, "Accessibility Service not connected", "ACCESSIBILITY_OFF")
        return try {
            val snap = s.controller.snapshot()
            val target = findEditableTarget(snap.appRoots, targetHint, resourceId)
                ?: return BridgeActionOutcome(
                    false, backend, "No matching editable field found", "FIELD_NOT_FOUND", System.currentTimeMillis() - start,
                )
            if (target.password) {
                return BridgeActionOutcome(
                    false, backend, "Refused to type into password field", "PROTECTED_FIELD", System.currentTimeMillis() - start,
                )
            }
            val ok = s.controller.setText(target, text)
            BridgeActionOutcome(
                ok = ok,
                backend = backend,
                message = if (ok) "Entered ${text.length} chars into editable field" else "setText/paste/IME verification failed",
                errorCode = if (ok) null else "TYPE_FAILED",
                durationMs = System.currentTimeMillis() - start,
            )
        } catch (t: Throwable) {
            BridgeActionOutcome(false, backend, t.message ?: "typeText exception", "TYPE_EXCEPTION", System.currentTimeMillis() - start)
        }
    }

    /**
     * Bounded event-driven wait for a newly mounted editable field (e.g. after clicking a Settings
     * search box), then enters [text] using fresh-node verification. Fixes transient `FIELD_NOT_FOUND`.
     */
    suspend fun typeTextWithWait(
        text: String,
        targetHint: String? = null,
        resourceId: String? = null,
        index: Int? = null,
        waitMs: Long = 2_200L,
    ): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        val s = service() ?: return BridgeActionOutcome(false, backend, "Accessibility Service not connected", "ACCESSIBILITY_OFF")
        var target: UiNode? = null
        ChatGPTResponseObserver.beginSession()
        try {
            while (System.currentTimeMillis() - start < waitMs) {
                val snap = readFreshSnapshot(com.phoneuse.service.AccessibilityTreeReader.MAX_NODES)?.snapshot
                if (snap != null) {
                    target = findEditableTarget(snap.appRoots, targetHint, resourceId)
                        ?: findFocusedEditableInApp(snap.appRoots)
                    if (target != null) break
                }
                val woke = ChatGPTResponseObserver.awaitEventOrTimeout(280L)
                if (woke) kotlinx.coroutines.delay(90L)
            }
        } finally {
            ChatGPTResponseObserver.endSession()
        }
        val chosen = target ?: return BridgeActionOutcome(
            false, backend, "No matching editable field appeared within ${waitMs}ms", "FIELD_NOT_FOUND",
            durationMs = System.currentTimeMillis() - start,
        )
        if (chosen.password) {
            return BridgeActionOutcome(false, backend, "Refused to type into password field", "PROTECTED_FIELD")
        }
        val ok = runCatching { s.controller.setText(chosen, text) }.getOrDefault(false)
        if (ok) {
            return BridgeActionOutcome(
                ok = true,
                backend = backend,
                message = "Entered ${text.length} chars into editable field",
                durationMs = System.currentTimeMillis() - start,
            )
        }
        // Fresh-node readback check (AndroidTextEntry may return false on transient bounds shift).
        kotlinx.coroutines.delay(180L)
        val after = readFreshSnapshot(com.phoneuse.service.AccessibilityTreeReader.MAX_NODES)?.snapshot
        val matched = after != null && findEditableTarget(after.appRoots, targetHint, resourceId)?.text?.contains(text) == true
        return BridgeActionOutcome(
            ok = matched,
            backend = backend,
            message = if (matched) "Entered & verified ${text.length} chars via fresh node" else "setText/paste/IME verification failed",
            errorCode = if (matched) null else "TYPE_FAILED",
            durationMs = System.currentTimeMillis() - start,
        )
    }

    private fun findFocusedEditableInApp(roots: List<UiNode>): UiNode? {
        val stack = ArrayDeque<UiNode>()
        roots.forEach(stack::addLast)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            if (n.editable && n.focused && n.visibleToUser && !n.covered && n.enabled && !n.password) return n
            n.children.forEach(stack::addLast)
        }
        return null
    }

    /** Clicks [node], walking up to 4 parent levels if the resolved live node isn't directly clickable. */
    suspend fun clickNodeWithParent(node: UiNode): BridgeActionOutcome {
        val primary = clickNode(node)
        if (primary.ok) return primary
        val s = service() ?: return primary
        val start = System.currentTimeMillis()
        val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            var cur = runCatching { com.phoneuse.service.AccessibilityTreeReader(s).resolve(node) }.getOrNull()
            var hops = 0
            while (cur != null && hops < 4) {
                if (cur.isClickable && cur.isEnabled) {
                    if (runCatching { cur.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                        return@withContext true
                    }
                }
                cur = runCatching { cur.parent }.getOrNull()
                hops++
            }
            false
        }
        if (ok) {
            runCatching { s.controller.settleAfterAction(null, SettleKind.ACTION) }
            return BridgeActionOutcome(true, backend, "Clicked actionable parent node", durationMs = System.currentTimeMillis() - start)
        }
        return primary
    }

    /** Preserves the existing verified AndroidTextEntry insertion path unchanged. */
    suspend fun setTextOnNode(node: UiNode, text: String): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        val s = service() ?: return BridgeActionOutcome(false, backend, "Accessibility Service not connected", "ACCESSIBILITY_OFF")
        if (node.password) {
            return BridgeActionOutcome(false, backend, "Refused to type into password field", "PROTECTED_FIELD")
        }
        return try {
            val ok = s.controller.setText(node, text)
            BridgeActionOutcome(
                ok = ok,
                backend = backend,
                message = if (ok) "Inserted ${text.length} chars" else "AndroidTextEntry returned false (re-verifying with fresh node)",
                errorCode = if (ok) null else "SET_TEXT_UNVERIFIED",
                durationMs = System.currentTimeMillis() - start,
            )
        } catch (t: Throwable) {
            BridgeActionOutcome(false, backend, t.message ?: "setText exception", "TYPE_EXCEPTION", System.currentTimeMillis() - start)
        }
    }

    /**
     * Event-driven wait for ChatGPT's composer node to appear after foreground transition.
     * Fixes the regression where `awaitForegroundPackage` returned on the first splash/layout frame
     * before the Compose composer mounted.
     */
    suspend fun awaitChatGPTComposer(timeoutMs: Long = 4_500L): ChatGPTInspection {
        val start = System.currentTimeMillis()
        ChatGPTResponseObserver.beginSession()
        try {
            var last = ChatGPTNodeInspector.inspect(readFreshSnapshot()?.snapshot)
            while (System.currentTimeMillis() - start < timeoutMs) {
                if (last.isChatGPTForeground && last.inputField != null) return last
                if (last.isChatGPTForeground && last.isVoiceModeLikely) return last
                if (last.isChatGPTForeground && hasDirectFocusedChatGPTEditor()) return last
                val woke = ChatGPTResponseObserver.awaitEventOrTimeout(320L)
                if (woke) kotlinx.coroutines.delay(140L)
                last = ChatGPTNodeInspector.inspect(readFreshSnapshot()?.snapshot)
            }
            return last
        } finally {
            ChatGPTResponseObserver.endSession()
        }
    }

    private suspend fun hasDirectFocusedChatGPTEditor(): Boolean =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            findDirectFocusedEditorNode(service()) != null
        }

    private fun findDirectFocusedEditorNode(
        s: PhoneUseAccessibilityService?,
    ): android.view.accessibility.AccessibilityNodeInfo? {
        s ?: return null
        val root = runCatching { s.rootInActiveWindow }.getOrNull() ?: return null
        val focused = runCatching {
            root.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull() ?: return null
        if (focused.packageName?.toString() != BridgeConstants.CHATGPT_PACKAGE) return null
        if (!focused.isEnabled || focused.isPassword) return null
        val hintMeta = listOfNotNull(focused.hintText, focused.contentDescription, focused.viewIdResourceName).joinToString(" ")
        if (com.phoneuse.agent.TextEntryPolicy.isProtected(hintMeta)) return null
        val supportsSetText = focused.actionList.any {
            it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT
        }
        val editableLike = focused.isEditable ||
            focused.className?.toString()?.contains("EditText", ignoreCase = true) == true ||
            supportsSetText
        return if (editableLike) focused else null
    }

    /**
     * Direct `rootInActiveWindow.findFocus(FOCUS_INPUT)` insertion fallback used ONLY when the
     * window-tree snapshot missed a manually focused ChatGPT composer node.
     */
    suspend fun setTextOnDirectFocusedChatGPTNode(text: String): BridgeActionOutcome =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val start = System.currentTimeMillis()
            val s = service() ?: return@withContext BridgeActionOutcome(false, backend, "Accessibility Service not connected", "ACCESSIBILITY_OFF")
            val focused = findDirectFocusedEditorNode(s)
                ?: return@withContext BridgeActionOutcome(false, backend, "No focused editable ChatGPT node via FOCUS_INPUT", "FIELD_NOT_FOUND")
            val args = android.os.Bundle().apply {
                putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val ok = runCatching {
                focused.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }.getOrDefault(false)
            BridgeActionOutcome(
                ok = ok,
                backend = backend,
                message = if (ok) "ACTION_SET_TEXT dispatched on FOCUS_INPUT node" else "ACTION_SET_TEXT rejected on FOCUS_INPUT node",
                errorCode = if (ok) null else "SET_TEXT_UNVERIFIED",
                durationMs = System.currentTimeMillis() - start,
            )
        }

    /**
     * Recovery #1 for intermittent ChatGPT composer EMPTY_FIELD:
     * Reacquires a fresh composer node, dispatches ACTION_FOCUS (or click if unfocused), waits briefly
     * for IME/focus settle, then dispatches ACTION_SET_TEXT (replacing, never appending).
     */
    suspend fun performFocusAndSetTextOnChatGPT(text: String): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        val s = service() ?: return BridgeActionOutcome(false, backend, "Accessibility Service not connected", "ACCESSIBILITY_OFF")
        val inspection = awaitChatGPTComposer(timeoutMs = 2_500L)
        if (!inspection.isChatGPTForeground || inspection.isVoiceModeLikely) {
            return BridgeActionOutcome(false, backend, "ChatGPT composer unavailable during recovery", "COMPOSER_UNAVAILABLE")
        }
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val targetNode = inspection.inputField?.let { ui ->
                runCatching { com.phoneuse.service.AccessibilityTreeReader(s).resolve(ui) }.getOrNull()
            } ?: findDirectFocusedEditorNode(s)
                ?: return@withContext BridgeActionOutcome(false, backend, "Could not resolve live ChatGPT composer node", "FIELD_NOT_FOUND")
            if (targetNode.isPassword || com.phoneuse.service.AndroidTextEntry.protectedField(targetNode)) {
                return@withContext BridgeActionOutcome(false, backend, "Refused recovery on protected field", "PROTECTED_FIELD")
            }
            if (!targetNode.isFocused) {
                runCatching { targetNode.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS) }
                runCatching { targetNode.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) }
                kotlinx.coroutines.delay(180L)
            }
            val refreshed = findDirectFocusedEditorNode(s) ?: targetNode
            val args = android.os.Bundle().apply {
                putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val ok = runCatching {
                refreshed.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }.getOrDefault(false)
            BridgeActionOutcome(
                ok = ok,
                backend = backend,
                message = if (ok) "Recovery focus + ACTION_SET_TEXT dispatched (${text.length} chars)" else "Recovery ACTION_SET_TEXT rejected",
                errorCode = if (ok) null else "RECOVERY_SET_TEXT_REJECTED",
                durationMs = System.currentTimeMillis() - start,
            )
        }
    }

    /**
     * Recovery #2 for persistent EMPTY_FIELD on non-sensitive prompts:
     * Saves the previous plain-text clipboard if readable, copies [text] temporarily, selects/clears
     * existing content if needed, dispatches ACTION_PASTE on the freshly focused ChatGPT composer,
     * and restores the previous clipboard while still owned.
     */
    suspend fun pasteTextOnChatGPTComposer(context: android.content.Context, text: String): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        val s = service() ?: return BridgeActionOutcome(false, backend, "Accessibility Service not connected", "ACCESSIBILITY_OFF")
        val inspection = awaitChatGPTComposer(timeoutMs = 2_000L)
        if (!inspection.isChatGPTForeground || inspection.isVoiceModeLikely) {
            return BridgeActionOutcome(false, backend, "ChatGPT composer unavailable for paste recovery", "COMPOSER_UNAVAILABLE")
        }
        val cm = context.getSystemService(android.content.ClipboardManager::class.java)
            ?: return BridgeActionOutcome(false, backend, "ClipboardManager unavailable", "CLIPBOARD_UNAVAILABLE")
        val savedClip = runCatching {
            if (cm.hasPrimaryClip()) cm.primaryClip else null
        }.getOrNull()
        val tempLabel = "luimas_recovery_${System.currentTimeMillis()}"
        return try {
            cm.setPrimaryClip(android.content.ClipData.newPlainText(tempLabel, text))
            kotlinx.coroutines.delay(90L)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val targetNode = inspection.inputField?.let { ui ->
                    runCatching { com.phoneuse.service.AccessibilityTreeReader(s).resolve(ui) }.getOrNull()
                } ?: findDirectFocusedEditorNode(s)
                    ?: return@withContext BridgeActionOutcome(false, backend, "Composer node missing for paste", "FIELD_NOT_FOUND")
                if (targetNode.isPassword || com.phoneuse.service.AndroidTextEntry.protectedField(targetNode)) {
                    return@withContext BridgeActionOutcome(false, backend, "Refused paste on protected field", "PROTECTED_FIELD")
                }
                if (!targetNode.isFocused) {
                    runCatching { targetNode.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) }
                    runCatching { targetNode.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS) }
                    kotlinx.coroutines.delay(160L)
                }
                val live = findDirectFocusedEditorNode(s) ?: targetNode
                // Select all existing non-hint text before paste so retries never append duplicate text!
                val curLen = if (live.isShowingHintText) 0 else (live.text?.length ?: 0)
                if (curLen > 0) {
                    val selArgs = android.os.Bundle().apply {
                        putInt(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, curLen)
                    }
                    runCatching { live.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs) }
                    kotlinx.coroutines.delay(60L)
                }
                val pasted = runCatching {
                    live.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE)
                }.getOrDefault(false)
                BridgeActionOutcome(
                    ok = pasted,
                    backend = backend,
                    message = if (pasted) "Recovery guarded paste dispatched (${text.length} chars)" else "ACTION_PASTE rejected on composer",
                    errorCode = if (pasted) null else "RECOVERY_PASTE_REJECTED",
                    durationMs = System.currentTimeMillis() - start,
                )
            }
        } finally {
            runCatching {
                val stillOurs = cm.primaryClipDescription?.label?.toString() == tempLabel
                if (stillOurs && savedClip != null) {
                    cm.setPrimaryClip(savedClip)
                } else if (stillOurs && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    cm.clearPrimaryClip()
                }
            }
        }
    }

    /**
     * Captures a redacted live diagnostic summary of ChatGPT windows, `FOCUS_INPUT`, and every
     * editable / `EditText` / `ACTION_SET_TEXT` / focused / composer-like node for troubleshooting.
     * Never logs password values or full message text (only lengths and metadata).
     */
    suspend fun captureLiveChatGPTNodeReport(): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val s = service() ?: return@withContext "Accessibility Service not connected"
            val sb = StringBuilder()
            val ws = runCatching { s.windows }.getOrDefault(emptyList())
            sb.appendLine("Windows (${ws.size}):")
            val r = android.graphics.Rect()
            for (w in ws.take(12)) {
                w.getBoundsInScreen(r)
                val pkg = runCatching { w.root?.packageName?.toString() }.getOrNull() ?: "null"
                sb.appendLine("  id=${w.id} type=${w.type} layer=${w.layer} active=${w.isActive} focused=${w.isFocused} pkg=$pkg bounds=(${r.left},${r.top},${r.right},${r.bottom})")
            }

            val rootActive = runCatching { s.rootInActiveWindow }.getOrNull()
            sb.appendLine("rootInActiveWindow: pkg=${rootActive?.packageName ?: "null"} id=${rootActive?.windowId ?: -1} children=${rootActive?.childCount ?: 0}")

            val focused = runCatching {
                rootActive?.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
            }.getOrNull()
            if (focused != null) {
                sb.appendLine("FOCUS_INPUT: ${describeNode(focused)}")
            } else {
                sb.appendLine("FOCUS_INPUT: null")
            }

            val interesting = ArrayList<String>()
            val roots = buildList {
                ws.forEach { w ->
                    if (w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) {
                        runCatching { w.root }.getOrNull()?.let { root ->
                            if (root.packageName?.toString() == BridgeConstants.CHATGPT_PACKAGE) add(root)
                        }
                    }
                }
                if (isEmpty() && rootActive?.packageName?.toString() == BridgeConstants.CHATGPT_PACKAGE) {
                    add(rootActive)
                }
            }
            val visited = HashSet<Int>()
            var total = 0
            val stack = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
            roots.forEach(stack::addLast)
            while (stack.isNotEmpty() && total < 2500) {
                val n = stack.removeLast()
                total++
                if (!visited.add(n.hashCode())) continue
                val cls = n.className?.toString().orEmpty()
                val hint = n.hintText?.toString().orEmpty()
                val desc = n.contentDescription?.toString().orEmpty()
                val viewId = n.viewIdResourceName.orEmpty()
                val hasSetText = n.actionList.any { it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT }
                val hasPaste = n.actionList.any { it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE }
                val hintHit = listOf(hint, desc, viewId).any { txt ->
                    val low = txt.lowercase(java.util.Locale.ROOT)
                    low.contains("message") || low.contains("ask") || low.contains("input") || low.contains("composer") || low.contains("send")
                }
                if (n.isEditable || cls.contains("EditText", true) || n.isFocused || hasSetText || hasPaste || hintHit) {
                    if (interesting.size < 20) interesting.add("  " + describeNode(n))
                }
                for (i in 0 until n.childCount) {
                    runCatching { n.getChild(i) }.getOrNull()?.let(stack::addLast)
                }
            }
            sb.appendLine("ChatGPT scanned nodes=$total, candidate nodes=${interesting.size}:")
            interesting.forEach { sb.appendLine(it) }
            sb.toString().trim()
        }

    private fun describeNode(n: android.view.accessibility.AccessibilityNodeInfo): String {
        val r = android.graphics.Rect()
        n.getBoundsInScreen(r)
        val actions = n.actionList.mapNotNull { a ->
            when (a.id) {
                android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT -> "SET_TEXT"
                android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE -> "PASTE"
                android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK -> "CLICK"
                android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS -> "FOCUS"
                android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_SELECTION -> "SELECT"
                else -> null
            }
        }.joinToString(",")
        val textLen = if (n.isPassword) -1 else (n.text?.length ?: 0)
        val hint = if (n.isPassword) "[masked]" else n.hintText?.toString()?.take(40).orEmpty()
        val desc = n.contentDescription?.toString()?.take(40).orEmpty()
        return "cls=${n.className ?: "?"} id=${n.viewIdResourceName ?: "none"} editable=${n.isEditable} focused=${n.isFocused} visible=${n.isVisibleToUser} enabled=${n.isEnabled} pw=${n.isPassword} textLen=$textLen hint='$hint' desc='$desc' bounds=(${r.left},${r.top},${r.right},${r.bottom}) actions=[$actions]"
    }

    /**
     * Reacquires fresh ChatGPT composer nodes using bounded event-driven waiting.
     * Uses `MAX_NODES = 3000` on `Dispatchers.IO` and falls back to `rootInActiveWindow.findFocus(FOCUS_INPUT)`
     * so insertion and verification share identical node discovery.
     */
    suspend fun verifyTextInFreshComposer(
        expectedText: String,
        timeoutMs: Long = 2_800L,
    ): TextVerificationResult {
        val start = System.currentTimeMillis()
        var attempts = 0
        var lastStatus = TextVerificationStatus.STALE_OR_MISSING_TREE
        var lastPreview = ""
        var lastLen = 0
        var lastDetail = ""

        ChatGPTResponseObserver.beginSession()
        try {
            while (true) {
                attempts++
                val fresh = readFreshSnapshot()
                if (fresh?.snapshot == null) {
                    lastStatus = TextVerificationStatus.STALE_OR_MISSING_TREE
                    lastDetail = "Fresh snapshot returned null"
                } else {
                    val inspection = ChatGPTNodeInspector.inspect(fresh.snapshot)
                    if (!inspection.isChatGPTForeground) {
                        lastStatus = TextVerificationStatus.WRONG_FOREGROUND
                        lastDetail = if (inspection.ownAppInFront) {
                            "Luimas is in foreground"
                        } else {
                            "Foreground is '${inspection.observedPackage ?: "unknown"}'"
                        }
                    } else {
                        val composer = inspection.inputField
                        var observed: String? = composer?.text
                        var hint: String? = composer?.hint
                        var nodeMeta = composer?.let { "id=${it.viewId ?: "none"} cls=${it.className ?: "?"} src=tree" }

                        if (composer == null) {
                            val direct = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                findDirectFocusedEditorNode(service())?.let { n ->
                                    Triple(
                                        if (n.isShowingHintText) "" else n.text?.toString(),
                                        n.hintText?.toString(),
                                        "id=${n.viewIdResourceName ?: "none"} cls=${n.className ?: "?"} src=FOCUS_INPUT",
                                    )
                                }
                            }
                            if (direct != null) {
                                observed = direct.first
                                hint = direct.second
                                nodeMeta = direct.third
                            }
                        }

                        if (nodeMeta == null) {
                            lastStatus = TextVerificationStatus.FIELD_NOT_FOUND
                            lastDetail = "Composer not found (nodes=${inspection.totalNodeCount}, kb=${inspection.keyboardVisible}, candidates=${inspection.inputFieldCandidateCount})"
                        } else {
                            val safeObs = observed.orEmpty()
                            lastPreview = safeObs.take(140)
                            lastLen = safeObs.length
                            lastStatus = ChatGPTNodeInspector.compareComposerText(observed, hint, expectedText)
                            lastDetail = "attempt=$attempts len=$lastLen/${expectedText.length} $nodeMeta"
                            if (lastStatus == TextVerificationStatus.EXACT_MATCH ||
                                lastStatus == TextVerificationStatus.NORMALIZED_MATCH
                            ) {
                                return TextVerificationResult(
                                    status = lastStatus,
                                    verified = true,
                                    observedPreview = lastPreview,
                                    observedLength = lastLen,
                                    expectedLength = expectedText.length,
                                    attempts = attempts,
                                    elapsedMs = System.currentTimeMillis() - start,
                                    detail = lastDetail,
                                )
                            }
                        }
                    }
                }

                val elapsed = System.currentTimeMillis() - start
                if (elapsed >= timeoutMs) {
                    return TextVerificationResult(
                        status = lastStatus,
                        verified = false,
                        observedPreview = lastPreview,
                        observedLength = lastLen,
                        expectedLength = expectedText.length,
                        attempts = attempts,
                        elapsedMs = elapsed,
                        detail = lastDetail.ifBlank { "Timed out after ${timeoutMs}ms" },
                    )
                }
                val woke = ChatGPTResponseObserver.awaitEventOrTimeout(320L)
                if (woke) kotlinx.coroutines.delay(90L)
            }
        } finally {
            ChatGPTResponseObserver.endSession()
        }
    }

    /**
     * Verifies that a probe message actually left the composer and was submitted to ChatGPT
     * (composer cleared, probe appeared in visible chat history, or Stop/streaming button appeared).
     */
    suspend fun waitForMessageSent(
        probeText: String,
        timeoutMs: Long = 5_500L,
        isCancelled: () -> Boolean = { false },
    ): SendVerificationResult {
        val start = System.currentTimeMillis()
        var composerCleared = false
        var probeInChat = false
        var streaming = false

        ChatGPTResponseObserver.beginSession()
        try {
            while (System.currentTimeMillis() - start < timeoutMs) {
                if (isCancelled()) {
                    return SendVerificationResult(false, composerCleared, probeInChat, streaming, System.currentTimeMillis() - start, "Cancelled")
                }
                val fresh = readFreshSnapshot()
                val inspection = ChatGPTNodeInspector.inspect(fresh?.snapshot)
                if (inspection.isChatGPTForeground) {
                    val composer = inspection.inputField
                    if (composer != null) {
                        val cmp = ChatGPTNodeInspector.compareComposerText(composer.text, composer.hint, probeText)
                        composerCleared = cmp == TextVerificationStatus.EMPTY_FIELD || cmp == TextVerificationStatus.MISMATCH
                    }
                    probeInChat = ChatGPTNodeInspector.isProbeVisibleInChat(inspection, probeText)
                    streaming = inspection.isStreamingLikely
                    if (composerCleared || probeInChat || streaming) {
                        val reasons = buildList {
                            if (composerCleared) add("composer cleared")
                            if (probeInChat) add("probe visible in chat")
                            if (streaming) add("Stop/streaming button active")
                        }.joinToString(", ")
                        return SendVerificationResult(
                            verified = true,
                            composerCleared = composerCleared,
                            probeVisibleInChat = probeInChat,
                            streamingStarted = streaming,
                            elapsedMs = System.currentTimeMillis() - start,
                            detail = "Send verified: $reasons",
                        )
                    }
                }
                val woke = ChatGPTResponseObserver.awaitEventOrTimeout(350L)
                if (woke) kotlinx.coroutines.delay(90L)
            }
            return SendVerificationResult(
                verified = false,
                composerCleared = composerCleared,
                probeVisibleInChat = probeInChat,
                streamingStarted = streaming,
                elapsedMs = System.currentTimeMillis() - start,
                detail = "Probe text remained in composer; send could not be verified within ${timeoutMs}ms",
            )
        } finally {
            ChatGPTResponseObserver.endSession()
        }
    }

    override suspend fun back(): BridgeActionOutcome = global(GlobalAction.BACK, "back")
    override suspend fun home(): BridgeActionOutcome = global(GlobalAction.HOME, "home")

    private suspend fun global(action: GlobalAction, name: String): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        val s = service() ?: return BridgeActionOutcome(false, backend, "Accessibility Service not connected", "ACCESSIBILITY_OFF")
        val ok = runCatching { s.controller.globalAction(action) }.getOrDefault(false)
        return BridgeActionOutcome(
            ok = ok,
            backend = backend,
            message = if (ok) "Dispatched $name" else "Failed to dispatch $name",
            errorCode = if (ok) null else "GLOBAL_ACTION_FAILED",
            durationMs = System.currentTimeMillis() - start,
        )
    }

    override suspend fun captureScreenshot(): ByteArray? {
        val s = service() ?: return null
        return runCatching { s.controller.screenshot() }.getOrNull()
    }

    override fun cancelActive() {
        // Accessibility gestures complete within bounded timeouts inside AccessibilityDeviceController.
    }

    private fun countNodes(roots: List<UiNode>): Int {
        var count = 0
        val stack = ArrayDeque<UiNode>()
        roots.forEach(stack::addLast)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            count++
            n.children.forEach(stack::addLast)
        }
        return count
    }

    private fun findLargestScrollable(roots: List<UiNode>): UiNode? {
        var best: UiNode? = null
        var bestArea = 0L
        val stack = ArrayDeque<UiNode>()
        roots.forEach(stack::addLast)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            if (n.scrollable && n.visibleToUser && !n.covered) {
                val area = (n.bounds.right - n.bounds.left).toLong() * (n.bounds.bottom - n.bounds.top).toLong()
                if (area > bestArea) {
                    bestArea = area
                    best = n
                }
            }
            n.children.forEach(stack::addLast)
        }
        return best
    }

    private fun findEditableTarget(roots: List<UiNode>, hint: String?, resourceId: String?): UiNode? {
        val all = ArrayList<UiNode>()
        val stack = ArrayDeque<UiNode>()
        roots.forEach(stack::addLast)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            if (n.editable && n.visibleToUser && !n.covered && n.enabled) all.add(n)
            n.children.forEach(stack::addLast)
        }
        if (resourceId != null) {
            all.firstOrNull { it.viewId == resourceId || it.viewId?.endsWith(resourceId) == true }?.let { return it }
        }
        if (!hint.isNullOrBlank()) {
            val needle = hint.lowercase(java.util.Locale.ROOT)
            all.firstOrNull {
                listOfNotNull(it.hint, it.contentDescription, it.text).any { s -> s.lowercase(java.util.Locale.ROOT).contains(needle) }
            }?.let { return it }
        }
        return all.firstOrNull { it.focused } ?: all.firstOrNull()
    }

    /**
     * Narrowly-scoped Accessibility text entry & fresh-node readback verification for Luimas's own
     * "Safe test field" (since `AccessibilityTreeReader` intentionally skips OWN_PACKAGE during
     * general automation). Never inspects chat messages or sensitive controls.
     */
    suspend fun typeAndVerifyOwnSafeField(
        text: String,
        targetLabel: String = "Safe test field",
    ): BridgeActionOutcome = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val start = System.currentTimeMillis()
        val s = service() ?: return@withContext BridgeActionOutcome(
            false, backend, "Accessibility Service not connected", "ACCESSIBILITY_OFF",
        )
        val ownPkg = s.packageName
        val needle = targetLabel.lowercase(java.util.Locale.ROOT)
        val target = findOwnSafeFieldNode(s, ownPkg, needle)
            ?: return@withContext BridgeActionOutcome(
                false, backend, "Safe test field node not visible in Luimas window", "SAFE_FIELD_NODE_NOT_FOUND",
                durationMs = System.currentTimeMillis() - start,
            )

        val args = android.os.Bundle().apply {
            putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val dispatched = runCatching {
            target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }.getOrDefault(false)
        if (!dispatched) {
            return@withContext BridgeActionOutcome(
                false, backend, "ACTION_SET_TEXT rejected on Safe test field", "SET_TEXT_REJECTED",
                durationMs = System.currentTimeMillis() - start,
            )
        }

        // Fresh-node readback verification (never trusts dispatch return value or stale node).
        val deadline = System.currentTimeMillis() + 1_200L
        var observed = ""
        while (System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(120L)
            val fresh = findOwnSafeFieldNode(s, ownPkg, needle) ?: continue
            observed = fresh.text?.toString().orEmpty()
            if (observed == text) {
                return@withContext BridgeActionOutcome(
                    ok = true,
                    backend = backend,
                    message = "Safe test field updated & verified via Accessibility readback (${observed.length}/${text.length} chars)",
                    durationMs = System.currentTimeMillis() - start,
                    data = mapOf(
                        "verification_mode" to "accessibility_readback",
                        "verified_length" to observed.length.toString(),
                        "expected_length" to text.length.toString(),
                    ),
                )
            }
        }
        BridgeActionOutcome(
            ok = false,
            backend = backend,
            message = "Safe test field readback mismatch (expected ${text.length} chars, saw ${observed.length} chars)",
            errorCode = "SAFE_FIELD_VERIFY_FAILED",
            durationMs = System.currentTimeMillis() - start,
        )
    }

    private fun findOwnSafeFieldNode(
        s: PhoneUseAccessibilityService,
        ownPkg: String,
        needle: String,
    ): android.view.accessibility.AccessibilityNodeInfo? {
        val roots = ArrayList<android.view.accessibility.AccessibilityNodeInfo>()
        runCatching {
            s.windows.forEach { w ->
                val r = w.root
                if (r != null && r.packageName?.toString() == ownPkg) roots.add(r)
            }
        }
        if (roots.isEmpty()) {
            runCatching {
                s.rootInActiveWindow?.takeIf { it.packageName?.toString() == ownPkg }?.let(roots::add)
            }
        }
        val stack = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        roots.forEach(stack::addLast)
        var visited = 0
        while (stack.isNotEmpty() && visited < 400) {
            val n = stack.removeLast()
            visited++
            val editable = n.isEditable && n.isVisibleToUser && n.isEnabled && !n.isPassword
            if (editable) {
                val desc = n.contentDescription?.toString()?.lowercase(java.util.Locale.ROOT).orEmpty()
                val hint = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    n.hintText?.toString()?.lowercase(java.util.Locale.ROOT).orEmpty()
                } else ""
                val parentDesc = runCatching { n.parent?.contentDescription?.toString()?.lowercase(java.util.Locale.ROOT).orEmpty() }.getOrDefault("")
                if (desc.contains(needle) || hint.contains(needle) || parentDesc.contains(needle)) {
                    return n
                }
            }
            for (i in n.childCount - 1 downTo 0) {
                runCatching { n.getChild(i) }.getOrNull()?.let(stack::addLast)
            }
        }
        return null
    }
}
