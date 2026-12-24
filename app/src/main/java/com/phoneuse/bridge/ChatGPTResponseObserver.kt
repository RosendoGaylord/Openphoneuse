package com.phoneuse.bridge

import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class StreamObservation(
    val state: BridgeResponseState,
    val assistantText: String? = null,
    val candidatePayloads: List<String> = emptyList(),
    val eventsSeen: Int = 0,
    val streamingDetected: Boolean = false,
    val leftChatGPTForeground: Boolean = false,
    val elapsedMs: Long = 0L,
    val reason: String = "",
)

/**
 * Monitors Accessibility events for `com.openai.chatgpt` and provides:
 * 1. Bounded event-driven waiting ([awaitEventOrTimeout]) for text/window updates.
 * 2. Streaming/completion detection while excluding [BridgeConstants.DIAG_PROBE_MARKER] user echoes.
 * 3. Foreground-loss tracking so diagnostics never misreport a backgrounded app as an empty tree.
 */
object ChatGPTResponseObserver {
    @Volatile
    private var active = false

    private val eventCounter = AtomicInteger(0)
    private val lastChatGptEventMs = AtomicLong(0L)
    private val lastTextEventMs = AtomicLong(0L)
    private val lastWindowEventMs = AtomicLong(0L)
    private val eventPulses = MutableSharedFlow<Long>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val _state = MutableStateFlow(BridgeResponseState.IDLE)
    val state: StateFlow<BridgeResponseState> = _state.asStateFlow()

    val eventsSeen: Int get() = eventCounter.get()
    val lastEventAtMs: Long get() = lastChatGptEventMs.get()
    val lastTextEventAtMs: Long get() = lastTextEventMs.get()
    val lastWindowEventAtMs: Long get() = lastWindowEventMs.get()

    fun beginSession() {
        eventCounter.set(0)
        lastChatGptEventMs.set(0L)
        lastTextEventMs.set(0L)
        lastWindowEventMs.set(0L)
        active = true
        _state.value = BridgeResponseState.WAITING_FOR_RESPONSE
    }

    fun endSession(finalState: BridgeResponseState = BridgeResponseState.IDLE) {
        active = false
        _state.value = finalState
    }

    /** Called from PhoneUseAccessibilityService.onAccessibilityEvent. */
    fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val type = event.eventType
        val isWindowOrText = type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        if (!isWindowOrText) return

        val now = System.currentTimeMillis()
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            lastWindowEventMs.set(now)
        }
        val pkg = event.packageName?.toString()
        if (active) {
            if (pkg == BridgeConstants.CHATGPT_PACKAGE) {
                eventCounter.incrementAndGet()
                lastChatGptEventMs.set(now)
                if (type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
                    lastTextEventMs.set(now)
                }
            }
            eventPulses.tryEmit(now)
        } else if (pkg == BridgeConstants.CHATGPT_PACKAGE && type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            lastTextEventMs.set(now)
        }
    }

    /**
     * Waits until an Accessibility event arrives or [maxWaitMs] elapses.
     * Returns true if woken by an event, false on timeout.
     */
    suspend fun awaitEventOrTimeout(maxWaitMs: Long): Boolean {
        val hit = withTimeoutOrNull(maxWaitMs.coerceAtLeast(25L)) {
            eventPulses.first()
        }
        return hit != null
    }

    /**
     * Pure state machine step used both at runtime and in JVM unit tests.
     */
    data class PollSample(
        val elapsedMs: Long,
        val latestAssistantText: String?,
        val stopButtonVisible: Boolean,
        val lastTextChangeAtMs: Long,
        val nowMs: Long,
    )

    fun evaluateStep(
        baselineAssistantText: String?,
        currentState: BridgeResponseState,
        sawStreaming: Boolean,
        sample: PollSample,
        quietWindowMs: Long = BridgeConstants.DEFAULT_STREAM_QUIET_MS,
        timeoutMs: Long = BridgeConstants.DEFAULT_RESPONSE_TIMEOUT_MS,
    ): Pair<BridgeResponseState, Boolean> {
        if (sample.elapsedMs >= timeoutMs) {
            return BridgeResponseState.TIMEOUT to sawStreaming
        }
        val rawText = sample.latestAssistantText?.trim().orEmpty()
        val text = if (ChatGPTNodeInspector.isDiagProbeText(rawText)) "" else rawText
        val hasNewText = text.isNotEmpty() && text != baselineAssistantText?.trim().orEmpty()
        val streamingNow = sample.stopButtonVisible || (hasNewText && currentState == BridgeResponseState.WAITING_FOR_RESPONSE)
        val updatedSawStreaming = sawStreaming || sample.stopButtonVisible || hasNewText

        if (sample.stopButtonVisible) {
            return BridgeResponseState.STREAMING to true
        }
        if (hasNewText) {
            val quietFor = sample.nowMs - sample.lastTextChangeAtMs
            return if (quietFor >= quietWindowMs) {
                BridgeResponseState.COMPLETED to updatedSawStreaming
            } else {
                BridgeResponseState.STREAMING to true
            }
        }
        return (if (streamingNow) BridgeResponseState.STREAMING else BridgeResponseState.WAITING_FOR_RESPONSE) to updatedSawStreaming
    }

    suspend fun awaitNextResponse(
        baselineAssistantText: String?,
        inspectNow: suspend () -> ChatGPTInspection,
        isCancelled: () -> Boolean,
        timeoutMs: Long = BridgeConstants.DEFAULT_RESPONSE_TIMEOUT_MS,
        quietWindowMs: Long = BridgeConstants.DEFAULT_STREAM_QUIET_MS,
        pollIntervalMs: Long = 450L,
    ): StreamObservation {
        beginSession()
        val startMs = System.currentTimeMillis()
        val cleanBaseline = baselineAssistantText?.trim()?.takeUnless { ChatGPTNodeInspector.isDiagProbeText(it) }.orEmpty()
        var lastObservedText = cleanBaseline
        var lastPayloads: List<String> = emptyList()
        var lastChangeMs = startMs
        var sawStreaming = false
        var leftForeground = false
        var nonForegroundTicks = 0

        try {
            while (true) {
                if (isCancelled()) {
                    _state.value = BridgeResponseState.CANCELLED
                    return StreamObservation(
                        state = BridgeResponseState.CANCELLED,
                        assistantText = lastObservedText.takeIf { it != cleanBaseline && it.isNotEmpty() },
                        candidatePayloads = lastPayloads,
                        eventsSeen = eventCounter.get(),
                        streamingDetected = sawStreaming,
                        leftChatGPTForeground = leftForeground,
                        elapsedMs = System.currentTimeMillis() - startMs,
                        reason = "Cancelled by user or emergency stop",
                    )
                }

                val now = System.currentTimeMillis()
                val inspection = inspectNow()
                if (!inspection.isChatGPTForeground && !inspection.ownAppInFront) {
                    nonForegroundTicks++
                    if (nonForegroundTicks >= 4) leftForeground = true
                } else if (inspection.ownAppInFront) {
                    nonForegroundTicks++
                    if (nonForegroundTicks >= 4) leftForeground = true
                } else {
                    nonForegroundTicks = 0
                }

                if (inspection.isChatGPTForeground) {
                    val candidatePayloads = ChatGPTNodeInspector.extractAssistantPayloads(inspection)
                    val candidateText = ChatGPTNodeInspector.bestAssistantResponseText(inspection)?.trim().orEmpty()
                    if (candidateText.isNotEmpty() && !ChatGPTNodeInspector.isDiagProbeText(candidateText) && candidateText != lastObservedText) {
                        lastObservedText = candidateText
                        lastPayloads = candidatePayloads
                        lastChangeMs = now
                    } else if (candidatePayloads.isNotEmpty() && candidateText == lastObservedText && candidateText != cleanBaseline) {
                        lastPayloads = candidatePayloads
                    }
                }

                val (nextState, updatedStreaming) = evaluateStep(
                    baselineAssistantText = cleanBaseline,
                    currentState = _state.value,
                    sawStreaming = sawStreaming,
                    sample = PollSample(
                        elapsedMs = now - startMs,
                        latestAssistantText = lastObservedText.ifEmpty { null },
                        stopButtonVisible = inspection.isChatGPTForeground && inspection.isStreamingLikely,
                        lastTextChangeAtMs = lastChangeMs,
                        nowMs = now,
                    ),
                    quietWindowMs = quietWindowMs,
                    timeoutMs = timeoutMs,
                )
                sawStreaming = updatedStreaming
                _state.value = nextState

                if (nextState == BridgeResponseState.COMPLETED) {
                    return StreamObservation(
                        state = BridgeResponseState.COMPLETED,
                        assistantText = lastObservedText,
                        candidatePayloads = lastPayloads,
                        eventsSeen = eventCounter.get(),
                        streamingDetected = sawStreaming,
                        leftChatGPTForeground = leftForeground,
                        elapsedMs = now - startMs,
                        reason = "Assistant response stabilized for ${quietWindowMs}ms without Stop button",
                    )
                }
                if (nextState == BridgeResponseState.TIMEOUT) {
                    return StreamObservation(
                        state = BridgeResponseState.TIMEOUT,
                        assistantText = lastObservedText.takeIf { it != cleanBaseline && it.isNotEmpty() },
                        candidatePayloads = lastPayloads,
                        eventsSeen = eventCounter.get(),
                        streamingDetected = sawStreaming,
                        leftChatGPTForeground = leftForeground,
                        elapsedMs = now - startMs,
                        reason = if (leftForeground) {
                            "Timed out after ${timeoutMs}ms (ChatGPT left foreground during observation)"
                        } else {
                            "Timed out after ${timeoutMs}ms waiting for completed non-probe response"
                        },
                    )
                }

                val wokeByEvent = awaitEventOrTimeout(pollIntervalMs)
                if (wokeByEvent) delay(120L)
            }
        } finally {
            active = false
        }
    }
}
