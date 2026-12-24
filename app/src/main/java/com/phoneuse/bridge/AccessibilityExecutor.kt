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
     * Reads the current Accessibility tree directly from [AccessibilityTreeReader] without reusing
     * any cached `settledSample` from `AccessibilityDeviceController`.
     */
    fun readFreshSnapshot(maxNodes: Int = 1200): BridgeScreenState? {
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
            val nodeCount = countNodes(snap.roots)
            BridgeScreenState(
                packageName = snap.packageName,
                displayWidth = snap.displayWidth,
                displayHeight = snap.displayHeight,
                nodeCount = nodeCount,
                compressedText = lines.take(BridgeConstants.MAX_RESULT_CHARS),
                structuralHash = TreeCompressor.stabilityHash(snap),
                snapshot = snap,
                backend = backend,
                truncated = snap.truncated || nodeCount > maxNodes,
            )
        } catch (t: Throwable) {
            BridgeEventLog.warn("AccessibilityExecutor", "readFreshSnapshot failed: ${t.message}", backend = backend)
            null
        }
    }

    /**
     * Independently determines the foreground package and active window state across:
     * 1. Fresh `AccessibilityTreeReader` window snapshot (preserving `ownAppInFront` -> `ai.luimas.assistant`).
     * 2. Direct `service.rootInActiveWindow?.packageName`.
     * 3. Direct `service.windows` app package list.
     */
    fun inspectForegroundWindow(): ForegroundWindowReport {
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

        val fresh = readFreshSnapshot(maxNodes = 400)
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

    /** Event-driven bounded wait until [targetPackage] is in foreground. */
    suspend fun awaitForegroundPackage(targetPackage: String, timeoutMs: Long = 4_500L): ForegroundWindowReport {
        val start = System.currentTimeMillis()
        ChatGPTResponseObserver.beginSession()
        try {
            var last = inspectForegroundWindow()
            while (System.currentTimeMillis() - start < timeoutMs) {
                if (last.packageName == targetPackage) return last
                ChatGPTResponseObserver.awaitEventOrTimeout(280L)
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
        val start = System.currentTimeMillis()
        val s = service() ?: return BridgeActionOutcome(false, backend, "Accessibility Service not connected", "ACCESSIBILITY_OFF")
        return try {
            val snap = s.controller.snapshot()
            val scrollable = findLargestScrollable(snap.appRoots)
            val ok = s.controller.scroll(scrollable, direction)
            if (ok) s.controller.settleAfterAction(null, SettleKind.ACTION)
            BridgeActionOutcome(
                ok = ok,
                backend = backend,
                message = if (ok) "Scrolled $direction" else "Scroll $direction failed",
                errorCode = if (ok) null else "SCROLL_FAILED",
                durationMs = System.currentTimeMillis() - start,
            )
        } catch (t: Throwable) {
            BridgeActionOutcome(false, backend, t.message ?: "Scroll exception", "SCROLL_EXCEPTION", System.currentTimeMillis() - start)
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
     * Reacquires fresh ChatGPT composer nodes using bounded event-driven waiting.
     * Fixes false-negative verification when Jetpack Compose replaces/resizes the node
     * or moves bounds after multi-line text insertion / keyboard appearance.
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
                val fresh = readFreshSnapshot(maxNodes = 1200)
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
                        if (composer == null) {
                            lastStatus = TextVerificationStatus.FIELD_NOT_FOUND
                            lastDetail = "Composer node not found in fresh tree (${inspection.totalNodeCount} nodes)"
                        } else {
                            val observed = composer.text.orEmpty()
                            lastPreview = observed.take(140)
                            lastLen = observed.length
                            lastStatus = ChatGPTNodeInspector.compareComposerText(composer.text, composer.hint, expectedText)
                            lastDetail = "attempt=$attempts len=$lastLen/${expectedText.length} id=${composer.viewId ?: "none"} cls=${composer.className ?: "?"}"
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
                val fresh = readFreshSnapshot(maxNodes = 1200)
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
}
