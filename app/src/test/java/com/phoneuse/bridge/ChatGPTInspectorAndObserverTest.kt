package com.phoneuse.bridge

import com.phoneuse.screen.Bounds
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatGPTInspectorAndObserverTest {

    private fun node(
        path: List<Int>,
        text: String? = null,
        desc: String? = null,
        hint: String? = null,
        viewId: String? = null,
        className: String = "android.widget.TextView",
        bounds: Bounds = Bounds(0, 0, 1080, 100),
        clickable: Boolean = false,
        editable: Boolean = false,
        children: List<UiNode> = emptyList(),
    ) = UiNode(
        windowId = 1,
        path = path,
        className = className,
        text = text,
        contentDescription = desc,
        hint = hint,
        viewId = viewId,
        bounds = bounds,
        clickable = clickable,
        editable = editable,
        children = children,
    )

    @Test
    fun detectsChatGPTComposerSendMessagesAndStreamingStopButton() {
        val root = node(
            path = emptyList(),
            className = "android.widget.FrameLayout",
            bounds = Bounds(0, 0, 1080, 2400),
            children = listOf(
                node(
                    path = listOf(0),
                    text = "Open Android Settings",
                    bounds = Bounds(320, 400, 1030, 500),
                ),
                node(
                    path = listOf(1),
                    text = """{"protocol":"LUIMAS_V1","task_id":"t_1","action":"open_app","parameters":{"package":"com.android.settings"}}""",
                    bounds = Bounds(40, 560, 1020, 760),
                ),
                node(
                    path = listOf(2),
                    desc = "Copy",
                    className = "android.widget.ImageButton",
                    bounds = Bounds(40, 780, 120, 860),
                    clickable = true,
                ),
                node(
                    path = listOf(3),
                    hint = "Message ChatGPT",
                    className = "android.widget.EditText",
                    bounds = Bounds(40, 2060, 860, 2200),
                    editable = true,
                ),
                node(
                    path = listOf(4),
                    desc = "Voice",
                    className = "android.widget.ImageButton",
                    bounds = Bounds(880, 2070, 960, 2190),
                    clickable = true,
                ),
                node(
                    path = listOf(5),
                    desc = "Send message",
                    className = "android.widget.ImageButton",
                    bounds = Bounds(965, 2070, 1050, 2190),
                    clickable = true,
                ),
            ),
        )
        val snap = ScreenSnapshot(BridgeConstants.CHATGPT_PACKAGE, 1080, 2400, listOf(root))
        val inspection = ChatGPTNodeInspector.inspect(snap)

        assertTrue(inspection.isChatGPTForeground)
        assertNotNull(inspection.inputField)
        assertNotNull(inspection.sendButton)
        assertEquals("Send message", inspection.sendButton?.contentDescription)
        assertEquals(ChatMessageRole.USER, inspection.lastUserMessage?.role)
        assertEquals(ChatMessageRole.ASSISTANT, inspection.lastAssistantMessage?.role)
        assertFalse(inspection.isVoiceModeLikely)
        assertFalse(inspection.isStreamingLikely)
    }

    @Test
    fun detectsVoiceModeWhenComposerAbsentAndIndicatorsPresent() {
        val root = node(
            path = emptyList(),
            bounds = Bounds(0, 0, 1080, 2400),
            children = listOf(
                node(listOf(0), text = "Listening", bounds = Bounds(300, 1200, 780, 1300)),
                node(listOf(1), desc = "Mute", bounds = Bounds(200, 2000, 350, 2150), clickable = true),
                node(listOf(2), desc = "End voice", bounds = Bounds(700, 2000, 850, 2150), clickable = true),
            ),
        )
        val snap = ScreenSnapshot(BridgeConstants.CHATGPT_PACKAGE, 1080, 2400, listOf(root))
        val inspection = ChatGPTNodeInspector.inspect(snap)

        assertTrue(inspection.isVoiceModeLikely)
        assertNull(inspection.inputField)
        assertTrue(inspection.voiceModeIndicators.size >= 2)
    }

    @Test
    fun responseObserverTransitionsWaitingStreamingCompletedAndTimeout() {
        val s1 = ChatGPTResponseObserver.evaluateStep(
            baselineAssistantText = "old",
            currentState = BridgeResponseState.WAITING_FOR_RESPONSE,
            sawStreaming = false,
            sample = ChatGPTResponseObserver.PollSample(500, "old", stopButtonVisible = false, lastTextChangeAtMs = 0, nowMs = 500),
        )
        assertEquals(BridgeResponseState.WAITING_FOR_RESPONSE, s1.first)

        val s2 = ChatGPTResponseObserver.evaluateStep(
            baselineAssistantText = "old",
            currentState = BridgeResponseState.WAITING_FOR_RESPONSE,
            sawStreaming = false,
            sample = ChatGPTResponseObserver.PollSample(1000, "new partial", stopButtonVisible = true, lastTextChangeAtMs = 1000, nowMs = 1000),
        )
        assertEquals(BridgeResponseState.STREAMING, s2.first)
        assertTrue(s2.second)

        val s3 = ChatGPTResponseObserver.evaluateStep(
            baselineAssistantText = "old",
            currentState = BridgeResponseState.STREAMING,
            sawStreaming = true,
            sample = ChatGPTResponseObserver.PollSample(3500, "new final", stopButtonVisible = false, lastTextChangeAtMs = 1200, nowMs = 3500),
            quietWindowMs = 1800,
        )
        assertEquals(BridgeResponseState.COMPLETED, s3.first)

        val s4 = ChatGPTResponseObserver.evaluateStep(
            baselineAssistantText = "old",
            currentState = BridgeResponseState.WAITING_FOR_RESPONSE,
            sawStreaming = false,
            sample = ChatGPTResponseObserver.PollSample(50_000, "old", stopButtonVisible = false, lastTextChangeAtMs = 0, nowMs = 50_000),
            timeoutMs = 45_000,
        )
        assertEquals(BridgeResponseState.TIMEOUT, s4.first)
    }
}
