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

    override suspend fun foregroundPackage(): String? {
        val s = service() ?: return null
        return runCatching { s.controller.snapshot().packageName }.getOrNull()
    }

    override suspend fun readScreen(maxNodes: Int): BridgeScreenState? {
        val s = service() ?: return null
        return try {
            val snap = s.controller.snapshot()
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
            BridgeEventLog.warn("AccessibilityExecutor", "readScreen failed: ${t.message}", backend = backend)
            null
        }
    }

    override suspend fun openApp(packageName: String): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        val s = service() ?: return BridgeActionOutcome(false, backend, "Accessibility Service not connected", "ACCESSIBILITY_OFF")
        return try {
            val ok = s.controller.launchApp(packageName, fresh = false)
            if (ok) s.controller.settleAfterAction(null, SettleKind.APP)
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
                message = if (ok) "Inserted ${text.length} chars" else "Text entry verification failed",
                errorCode = if (ok) null else "TYPE_FAILED",
                durationMs = System.currentTimeMillis() - start,
            )
        } catch (t: Throwable) {
            BridgeActionOutcome(false, backend, t.message ?: "setText exception", "TYPE_EXCEPTION", System.currentTimeMillis() - start)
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
