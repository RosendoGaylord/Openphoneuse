package com.phoneuse.bridge

import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Monotonic millisecond clock safe for elapsed durations (immune to wall-clock jumps). */
object MonotonicClock {
    fun nowMs(): Long = System.nanoTime() / 1_000_000L
}

data class ScrollEventInfo(
    val packageName: String?,
    val windowId: Int,
    val scrollX: Int,
    val scrollY: Int,
    val maxScrollX: Int,
    val maxScrollY: Int,
    val fromIndex: Int,
    val toIndex: Int,
    val itemCount: Int,
    val timestampMs: Long,
    val scrollDeltaX: Int? = null,
    val scrollDeltaY: Int? = null,
)

/**
 * Non-intrusive event bus capturing target-window Accessibility events for action completion
 * and UI stabilization (separate from [ChatGPTResponseObserver] and Original Luimas).
 *
 * Tracks:
 * - `TYPE_VIEW_SCROLLED` (offsets, indices, item counts)
 * - `TYPE_WINDOW_STATE_CHANGED`
 * - `TYPE_WINDOWS_CHANGED`
 * - `TYPE_WINDOW_CONTENT_CHANGED`
 */
object BridgeEventBus {
    private val lastAnyEventMs = AtomicLong(0L)
    private val lastWindowEventMs = AtomicLong(0L)
    private val lastContentEventMs = AtomicLong(0L)
    private val lastScrollEventMs = AtomicLong(0L)
    private val scrollCounter = AtomicInteger(0)

    @Volatile
    private var lastScrollInfo: ScrollEventInfo? = null

    @Volatile
    private var lastTargetPackage: String? = null

    private val pulse = MutableSharedFlow<Long>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val type = event.eventType
        val pkg = event.packageName?.toString()
        // Ignore noisy SystemUI status-bar/clock churn when tracking stabilization.
        if (pkg == "com.android.systemui" && type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return

        val now = MonotonicClock.nowMs()
        when (type) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                lastScrollEventMs.set(now)
                lastAnyEventMs.set(now)
                scrollCounter.incrementAndGet()
                val info = ScrollEventInfo(
                    packageName = pkg,
                    windowId = event.windowId,
                    scrollX = runCatching { event.scrollX }.getOrDefault(-1),
                    scrollY = runCatching { event.scrollY }.getOrDefault(-1),
                    maxScrollX = runCatching { event.maxScrollX }.getOrDefault(-1),
                    maxScrollY = runCatching { event.maxScrollY }.getOrDefault(-1),
                    fromIndex = runCatching { event.fromIndex }.getOrDefault(-1),
                    toIndex = runCatching { event.toIndex }.getOrDefault(-1),
                    itemCount = runCatching { event.itemCount }.getOrDefault(-1),
                    timestampMs = now,
                    scrollDeltaX = if (android.os.Build.VERSION.SDK_INT >= 28) event.scrollDeltaX else null,
                    scrollDeltaY = if (android.os.Build.VERSION.SDK_INT >= 28) event.scrollDeltaY else null,
                )
                lastScrollInfo = info
                lastTargetPackage = pkg
                pulse.tryEmit(now)
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            -> {
                lastWindowEventMs.set(now)
                lastAnyEventMs.set(now)
                if (!pkg.isNullOrBlank() && pkg != "com.android.systemui") lastTargetPackage = pkg
                pulse.tryEmit(now)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                lastContentEventMs.set(now)
                lastAnyEventMs.set(now)
                pulse.tryEmit(now)
            }
        }
    }

    fun scrollEventCount(): Int = scrollCounter.get()

    fun scrollEventSince(sinceMs: Long, expectedPackage: String? = null): ScrollEventInfo? {
        val info = lastScrollInfo ?: return null
        if (info.timestampMs < sinceMs) return null
        if (!expectedPackage.isNullOrBlank() && info.packageName != null && info.packageName != expectedPackage) return null
        return info
    }

    fun lastWindowEventSince(sinceMs: Long): Boolean = lastWindowEventMs.get() >= sinceMs

    /**
     * Event-driven UI stabilization: waits until either a short quiet window elapses after the
     * last relevant event or [maxWaitMs] expires. Stops early if [isCancelled] turns true.
     * Returns elapsed stabilization duration in milliseconds.
     */
    suspend fun awaitStabilized(
        sinceMs: Long,
        quietWindowMs: Long = 180L,
        maxWaitMs: Long = 900L,
        isCancelled: () -> Boolean = { false },
    ): Long {
        val start = MonotonicClock.nowMs()
        while (MonotonicClock.nowMs() - start < maxWaitMs) {
            if (isCancelled()) break
            val now = MonotonicClock.nowMs()
            val lastEv = maxOf(lastAnyEventMs.get(), lastScrollEventMs.get(), lastWindowEventMs.get())
            if (lastEv >= sinceMs) {
                val quietFor = now - lastEv
                if (quietFor >= quietWindowMs) break
                val remainQuiet = (quietWindowMs - quietFor).coerceIn(25L, 250L)
                withTimeoutOrNull(remainQuiet) { pulse.first() }
            } else {
                val remain = (maxWaitMs - (now - start)).coerceIn(25L, 200L)
                val got = withTimeoutOrNull(remain) { pulse.first() }
                if (got == null && MonotonicClock.nowMs() - start >= quietWindowMs) break
            }
        }
        return (MonotonicClock.nowMs() - start).coerceAtLeast(0L)
    }

    fun resetForTest() {
        lastAnyEventMs.set(0L)
        lastWindowEventMs.set(0L)
        lastContentEventMs.set(0L)
        lastScrollEventMs.set(0L)
        scrollCounter.set(0)
        lastScrollInfo = null
        lastTargetPackage = null
    }
}
