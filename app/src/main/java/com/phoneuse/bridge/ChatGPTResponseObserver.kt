package com.phoneuse.bridge

import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class StreamObservation(
    val state: BridgeResponseState,
    val assistantText: String? = null,
    val eventsSeen: Int = 0,
    val streamingDetected: Boolean = false,
    val elapsedMs: Long = 0L,
    val reason: String = "",
)

/**
 * Monitors Accessibility events for `com.openai.chatgpt` and detects response streaming
 * and completion using a quiet-window + Stop-button heuristic.
 *
 * Lightweight zero-allocation no-op when [active] is false, so normal phone usage is unaffected.
 */
object ChatGPTResponseObserver {
    @Volatile
    private var active = false

    private val eventCounter = AtomicInteger(0)
    private val lastChatGptEventMs = AtomicLong(0L)
    private val _state = MutableStateFlow(BridgeResponseState.IDLE)
    val state: StateFlow<BridgeResponseState> = _state.asStateFlow()

    val eventsSeen: Int get() = eventCounter.get()
    val lastEventAtMs: Long get() = lastChatGptEventMs.get()

    fun beginSession() {
        eventCounter.set(0)
        lastChatGptEventMs.set(0L)
        active = true
        _state.value = BridgeResponseState.WAITING_FOR_RESPONSE
    }

    fun endSession(finalState: BridgeResponseState = BridgeResponseState.IDLE) {
        active = false
        _state.value = finalState
    }

    /** Called from PhoneUseAccessibilityService.onAccessibilityEvent. */
    fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!active || event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg != BridgeConstants.CHATGPT_PACKAGE) return
        val type = event.eventType
        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        ) {
            eventCounter.incrementAndGet()
            lastChatGptEventMs.set(System.currentTimeMillis())
        }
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
        val text = sample.latestAssistantText?.trim().orEmpty()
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
        var lastObservedText = baselineAssistantText?.trim().orEmpty()
        var lastChangeMs = startMs
        var sawStreaming = false

        try {
            while (true) {
                if (isCancelled()) {
                    _state.value = BridgeResponseState.CANCELLED
                    return StreamObservation(
                        state = BridgeResponseState.CANCELLED,
                        assistantText = lastObservedText.takeIf { it != baselineAssistantText?.trim().orEmpty() },
                        eventsSeen = eventCounter.get(),
                        streamingDetected = sawStreaming,
                        elapsedMs = System.currentTimeMillis() - startMs,
                        reason = "Cancelled by user or emergency stop",
                    )
                }

                val now = System.currentTimeMillis()
                val inspection = inspectNow()
                val candidateText = inspection.lastAssistantMessage?.text?.trim().orEmpty()
                if (candidateText.isNotEmpty() && candidateText != lastObservedText) {
                    lastObservedText = candidateText
                    lastChangeMs = now
                }

                val (nextState, updatedStreaming) = evaluateStep(
                    baselineAssistantText = baselineAssistantText,
                    currentState = _state.value,
                    sawStreaming = sawStreaming,
                    sample = PollSample(
                        elapsedMs = now - startMs,
                        latestAssistantText = lastObservedText.ifEmpty { null },
                        stopButtonVisible = inspection.isStreamingLikely,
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
                        eventsSeen = eventCounter.get(),
                        streamingDetected = sawStreaming,
                        elapsedMs = now - startMs,
                        reason = "Assistant response stabilized for ${quietWindowMs}ms without Stop button",
                    )
                }
                if (nextState == BridgeResponseState.TIMEOUT) {
                    return StreamObservation(
                        state = BridgeResponseState.TIMEOUT,
                        assistantText = lastObservedText.takeIf { it != baselineAssistantText?.trim().orEmpty() },
                        eventsSeen = eventCounter.get(),
                        streamingDetected = sawStreaming,
                        elapsedMs = now - startMs,
                        reason = "Timed out after ${timeoutMs}ms waiting for completed response",
                    )
                }

                delay(pollIntervalMs)
            }
        } finally {
            active = false
        }
    }
}
