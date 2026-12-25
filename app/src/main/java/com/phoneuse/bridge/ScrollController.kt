package com.phoneuse.bridge

import com.phoneuse.screen.Bounds
import com.phoneuse.screen.UiNode
import java.util.Locale

enum class ScrollVerificationStatus {
    VERIFIED_MOVEMENT,
    ACCEPTED_UNVERIFIED,
    INSUFFICIENT_MOVEMENT,
    NO_MOVEMENT,
    BOUNDARY_REACHED,
    GESTURE_CANCELLED,
    TARGET_LOST,
}

data class SwipeGestureSpec(
    val startX: Int,
    val startY: Int,
    val endX: Int,
    val endY: Int,
    val durationMs: Long,
    val direction: String,
    val containerBounds: Bounds,
)

data class ScrollEvidenceResult(
    val status: ScrollVerificationStatus,
    val reason: String,
    val scrollEventSeen: Boolean = false,
    val offsetDelta: Int = 0,
    val fingerprintChanged: Boolean = false,
    val firstLabelChanged: Boolean = false,
    val lastLabelChanged: Boolean = false,
)

data class ScrollSequenceResult(
    val requestedCount: Int,
    val attemptedCount: Int,
    val verifiedMovementCount: Int,
    val direction: String,
    val slow: Boolean,
    val boundaryReached: Boolean,
    val cancelled: Boolean,
    val targetLost: Boolean,
    val backendUsed: ExecutionBackend,
    val finalStatus: ScrollVerificationStatus,
    val perStepStatuses: List<ScrollVerificationStatus>,
    val detail: String,
    val totalDurationMs: Long,
) {
    val allVerified: Boolean get() = verifiedMovementCount == requestedCount && !cancelled && !targetLost
    val anyMoved: Boolean get() = verifiedMovementCount > 0
}

/**
 * Shared, provider-independent scroll selection, gesture geometry, and verification engine.
 * Fixes Phase 3.3 scroll failures across both ChatGPT Bridge and FreeAi:
 * - Correctly selects axis-matching visible scrollable containers (handling nested scrollables).
 * - Uses meaningful viewport-relative swipe distances (~65% usable viewport) and slow duration.
 * - Verifies movement from scroll events, offsets/indices, first/last visible elements, and
 *   clock-invariant semantic fingerprints — never treating clock ticks or target restore as scroll.
 * - Never falsely declares `BOUNDARY_REACHED` from a single unchanged snapshot unless the
 *   container reports no remaining content OR two consecutive attempts yielded zero movement.
 */
object ScrollController {
    const val DEFAULT_VIEWPORT_FRACTION = 0.65f
    const val NORMAL_GESTURE_MS = 340L
    const val SLOW_GESTURE_MS = 720L
    const val SLOW_SETTLE_GAP_MS = 280L

    /**
     * Selects the best visible, uncovered scrollable container inside [roots] matching [direction].
     * Prefers containers supporting the requested axis (`!horizontal` for up/down, `horizontal` for left/right)
     * and largest usable area; handles nested scrollables cleanly.
     */
    fun selectScrollableContainer(
        roots: List<UiNode>,
        direction: String,
        displayWidth: Int,
        displayHeight: Int,
    ): UiNode? {
        val wantHorizontal = direction.lowercase(Locale.ROOT) in setOf("left", "right")
        val statusBarMargin = (displayHeight * 0.04f).toInt()
        val navBarMargin = (displayHeight * 0.96f).toInt()

        var best: UiNode? = null
        var bestAxisMatch = false
        var bestCanMove = false
        var bestArea = -1L
        val stack = ArrayDeque<UiNode>()
        roots.forEach(stack::addLast)

        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            if (n.scrollable && n.visibleToUser && !n.covered) {
                val l = n.bounds.left.coerceAtLeast(0)
                val t = n.bounds.top.coerceAtLeast(statusBarMargin)
                val r = n.bounds.right.coerceAtMost(displayWidth)
                val b = n.bounds.bottom.coerceAtMost(navBarMargin)
                val w = (r - l).coerceAtLeast(0)
                val h = (b - t).coerceAtLeast(0)
                if (w >= 80 && h >= 80) {
                    val area = w.toLong() * h.toLong()
                    val axisMatch = n.horizontal == wantHorizontal
                    val canMove = when (direction.lowercase(Locale.ROOT)) {
                        "down", "right" -> n.moreAfter
                        "up", "left" -> n.moreBefore
                        else -> false
                    }
                    val better = best == null ||
                        (axisMatch && !bestAxisMatch) ||
                        (axisMatch == bestAxisMatch && canMove && !bestCanMove) ||
                        (axisMatch == bestAxisMatch && canMove == bestCanMove && area > bestArea)
                    if (better) {
                        best = n
                        bestAxisMatch = axisMatch
                        bestCanMove = canMove
                        bestArea = area
                    }
                }
            }
            n.children.forEach(stack::addLast)
        }
        return best
    }

    /**
     * Computes safe viewport-relative swipe coordinates inside [containerBounds] (clamped away
     * from system edges). Content direction `"down"` moves the finger **up** to reveal lower items.
     */
    fun computeSwipeGesture(
        containerBounds: Bounds,
        direction: String,
        displayWidth: Int,
        displayHeight: Int,
        viewportFraction: Float = DEFAULT_VIEWPORT_FRACTION,
        slow: Boolean = false,
    ): SwipeGestureSpec? {
        val dir = direction.lowercase(Locale.ROOT)
        val topSafe = maxOf(containerBounds.top, (displayHeight * 0.08f).toInt())
        val botSafe = minOf(containerBounds.bottom, (displayHeight * 0.92f).toInt())
        val leftSafe = maxOf(containerBounds.left, (displayWidth * 0.06f).toInt())
        val rightSafe = minOf(containerBounds.right, (displayWidth * 0.94f).toInt())
        val usableW = rightSafe - leftSafe
        val usableH = botSafe - topSafe
        if (usableW < 60 || usableH < 60) return null

        val frac = viewportFraction.coerceIn(0.25f, 0.80f)
        val cx = (leftSafe + rightSafe) / 2
        val cy = (topSafe + botSafe) / 2
        val dy = ((usableH * frac) / 2f).toInt().coerceAtLeast(30)
        val dx = ((usableW * frac) / 2f).toInt().coerceAtLeast(30)
        val dur = if (slow) SLOW_GESTURE_MS else NORMAL_GESTURE_MS

        val (sx, sy, ex, ey) = when (dir) {
            "down" -> listOf(cx, (cy + dy).coerceAtMost(botSafe - 4), cx, (cy - dy).coerceAtLeast(topSafe + 4))
            "up" -> listOf(cx, (cy - dy).coerceAtLeast(topSafe + 4), cx, (cy + dy).coerceAtMost(botSafe - 4))
            "right" -> listOf((cx + dx).coerceAtMost(rightSafe - 4), cy, (cx - dx).coerceAtLeast(leftSafe + 4), cy)
            "left" -> listOf((cx - dx).coerceAtLeast(leftSafe + 4), cy, (cx + dx).coerceAtMost(rightSafe - 4), cy)
            else -> return null
        }
        return SwipeGestureSpec(sx, sy, ex, ey, dur, dir, Bounds(leftSafe, topSafe, rightSafe, botSafe))
    }

    /**
     * Evaluates authoritative pre/post scroll evidence across events, offsets, visible labels,
     * and clock-invariant semantic fingerprints.
     */
    fun verifyScrollEvidence(
        direction: String,
        expectedPackage: String?,
        before: BridgeScreenState?,
        after: BridgeScreenState?,
        scrollEvent: ScrollEventInfo?,
        containerCanScrollMore: Boolean? = null,
        consecutiveNoMovement: Int = 0,
    ): ScrollEvidenceResult {
        if (after == null) {
            return ScrollEvidenceResult(ScrollVerificationStatus.TARGET_LOST, "No post-scroll screen snapshot available")
        }
        if (!expectedPackage.isNullOrBlank() && after.packageName != null && after.packageName != expectedPackage) {
            return ScrollEvidenceResult(
                ScrollVerificationStatus.TARGET_LOST,
                "Target window changed unexpectedly from '$expectedPackage' to '${after.packageName}'",
            )
        }
        if (before == null) {
            return if (scrollEvent != null) {
                ScrollEvidenceResult(ScrollVerificationStatus.VERIFIED_MOVEMENT, "Scroll event confirmed", scrollEventSeen = true)
            } else {
                ScrollEvidenceResult(ScrollVerificationStatus.ACCEPTED_UNVERIFIED, "No baseline snapshot to compare")
            }
        }

        val beforeFp = ProgressClassifier.semanticFingerprint(before.compressedText)
        val afterFp = ProgressClassifier.semanticFingerprint(after.compressedText)
        val fpChanged = beforeFp != 0 && afterFp != 0 && beforeFp != afterFp

        val beforeLabels = meaningfulLabels(before)
        val afterLabels = meaningfulLabels(after)
        val firstChanged = beforeLabels.firstOrNull() != afterLabels.firstOrNull() && afterLabels.isNotEmpty()
        val lastChanged = beforeLabels.lastOrNull() != afterLabels.lastOrNull() && afterLabels.isNotEmpty()
        val positionShift = measureVerticalShift(before, after)

        val offsetDelta = if (scrollEvent != null) {
            when {
                scrollEvent.scrollY >= 0 -> 1
                scrollEvent.fromIndex >= 0 && scrollEvent.toIndex >= scrollEvent.fromIndex -> (scrollEvent.toIndex - scrollEvent.fromIndex).coerceAtLeast(1)
                else -> 1
            }
        } else 0

        if (fpChanged || firstChanged || lastChanged || positionShift >= 24) {
            val parts = buildList {
                if (firstChanged) add("top item changed")
                if (lastChanged) add("bottom item changed")
                if (positionShift >= 24) add("shifted ${positionShift}px")
                if (scrollEvent != null) add("scrollEvent")
                if (isEmpty() && fpChanged) add("semantic viewport changed")
            }
            return ScrollEvidenceResult(
                status = ScrollVerificationStatus.VERIFIED_MOVEMENT,
                reason = parts.joinToString(", "),
                scrollEventSeen = scrollEvent != null,
                offsetDelta = offsetDelta.coerceAtLeast(positionShift),
                fingerprintChanged = fpChanged,
                firstLabelChanged = firstChanged,
                lastLabelChanged = lastChanged,
            )
        }

        if (scrollEvent != null && positionShift in 1..23) {
            return ScrollEvidenceResult(
                status = ScrollVerificationStatus.INSUFFICIENT_MOVEMENT,
                reason = "Minor shift (${positionShift}px) despite scroll event",
                scrollEventSeen = true,
                offsetDelta = positionShift,
            )
        }

        // Only declare BOUNDARY_REACHED when container explicitly reports no remaining scroll
        // OR two consecutive scroll attempts produced zero movement.
        val atEnd = (containerCanScrollMore == false) || (consecutiveNoMovement >= 1 && scrollEvent == null)
        return if (atEnd) {
            ScrollEvidenceResult(
                status = ScrollVerificationStatus.BOUNDARY_REACHED,
                reason = if (containerCanScrollMore == false) "Scrollable container reports end of list" else "Consecutive attempts produced no movement",
                scrollEventSeen = scrollEvent != null,
            )
        } else {
            ScrollEvidenceResult(
                status = ScrollVerificationStatus.NO_MOVEMENT,
                reason = if (scrollEvent != null) "Scroll event received without visible content change" else "Viewport content unchanged after scroll",
                scrollEventSeen = scrollEvent != null,
            )
        }
    }

    private val volatileClockRegex = Regex("""^\d{1,2}:\d{2}(?:\s?[ap]m)?$""", RegexOption.IGNORE_CASE)
    private val volatilePctRegex = Regex("""^\d{1,3}%$""")

    private fun meaningfulLabels(state: BridgeScreenState): List<String> =
        state.semanticSummary?.elements
            ?.map { it.label.trim() }
            ?.filter { it.isNotEmpty() && !volatileClockRegex.matches(it) && !volatilePctRegex.matches(it) }
            .orEmpty()

    private fun measureVerticalShift(before: BridgeScreenState, after: BridgeScreenState): Int {
        val bMap = before.semanticSummary?.elements
            ?.filter { it.label.isNotBlank() }
            ?.associateBy({ it.label.lowercase(Locale.ROOT) }, { it.bounds.top })
            .orEmpty()
        var maxShift = 0
        for (el in after.semanticSummary?.elements.orEmpty()) {
            val prevTop = bMap[el.label.lowercase(Locale.ROOT)] ?: continue
            val delta = kotlin.math.abs(el.bounds.top - prevTop)
            if (delta > maxShift) maxShift = delta
        }
        return maxShift
    }
}
