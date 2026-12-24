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

        // Probe echo containing LUIMAS_DIAG_PROBE must never trigger completion.
        val probeEcho = ChatGPTResponseObserver.evaluateStep(
            baselineAssistantText = "",
            currentState = BridgeResponseState.WAITING_FOR_RESPONSE,
            sawStreaming = false,
            sample = ChatGPTResponseObserver.PollSample(
                2_500,
                BridgeConstants.DIAG_PROBE_MESSAGE,
                stopButtonVisible = false,
                lastTextChangeAtMs = 0,
                nowMs = 2_500,
            ),
        )
        assertEquals(BridgeResponseState.WAITING_FOR_RESPONSE, probeEcho.first)
    }

    @Test
    fun diagnosticProbeIsAlwaysClassifiedAsUserNeverAssistant() {
        val root = node(
            path = emptyList(),
            bounds = Bounds(0, 0, 1080, 2400),
            children = listOf(
                node(
                    path = listOf(0),
                    text = BridgeConstants.DIAG_PROBE_MESSAGE,
                    bounds = Bounds(40, 400, 1020, 620),
                ),
                node(
                    path = listOf(1),
                    text = "Message ChatGPT",
                    className = "android.widget.EditText",
                    bounds = Bounds(40, 2060, 860, 2200),
                    editable = true,
                ),
            ),
        )
        val snap = ScreenSnapshot(BridgeConstants.CHATGPT_PACKAGE, 1080, 2400, listOf(root))
        val inspection = ChatGPTNodeInspector.inspect(snap)

        assertEquals(ChatMessageRole.USER, inspection.lastUserMessage?.role)
        assertNull(inspection.lastAssistantMessage)
        assertTrue(ChatGPTNodeInspector.isProbeVisibleInChat(inspection))
        assertTrue(ChatGPTNodeInspector.extractAssistantPayloads(inspection).isEmpty())
    }

    @Test
    fun compareComposerTextHandlesExactNormalizedPartialAndEmpty() {
        val expected = BridgeConstants.DIAG_PROBE_MESSAGE
        assertEquals(TextVerificationStatus.EXACT_MATCH, ChatGPTNodeInspector.compareComposerText(expected, "Ask anything", expected))
        assertEquals(
            TextVerificationStatus.NORMALIZED_MATCH,
            ChatGPTNodeInspector.compareComposerText("  $expected\u200B\n ", "Ask anything", expected),
        )
        assertEquals(
            TextVerificationStatus.PARTIAL_MATCH,
            ChatGPTNodeInspector.compareComposerText(expected.take(40), "Ask anything", expected),
        )
        assertEquals(TextVerificationStatus.EMPTY_FIELD, ChatGPTNodeInspector.compareComposerText("Ask anything", "Ask anything", expected))
        assertEquals(TextVerificationStatus.MISMATCH, ChatGPTNodeInspector.compareComposerText("unrelated text", "Ask anything", expected))
    }

    @Test
    fun detectsSendButtonInsideClickableWrapperAndComposerRowFallback() {
        val wrappedRoot = node(
            path = emptyList(),
            bounds = Bounds(0, 0, 1080, 2400),
            children = listOf(
                node(
                    path = listOf(0),
                    text = "hello",
                    hint = "Message",
                    className = "android.widget.EditText",
                    bounds = Bounds(40, 2060, 860, 2200),
                    editable = true,
                ),
                node(
                    path = listOf(1),
                    className = "android.widget.FrameLayout",
                    bounds = Bounds(920, 2070, 1040, 2190),
                    clickable = true,
                    children = listOf(
                        node(
                            path = listOf(1, 0),
                            desc = "Send prompt",
                            className = "android.widget.ImageView",
                            bounds = Bounds(940, 2090, 1020, 2170),
                            clickable = false,
                        ),
                    ),
                ),
            ),
        )
        val wrappedInsp = ChatGPTNodeInspector.inspect(ScreenSnapshot(BridgeConstants.CHATGPT_PACKAGE, 1080, 2400, listOf(wrappedRoot)))
        assertNotNull(wrappedInsp.sendButton)
        assertTrue(wrappedInsp.sendButton!!.clickable)

        val unlabeledRowRoot = node(
            path = emptyList(),
            bounds = Bounds(0, 0, 1080, 2400),
            children = listOf(
                node(
                    path = listOf(0),
                    text = "hello world",
                    hint = "Message",
                    className = "android.widget.EditText",
                    bounds = Bounds(40, 2060, 820, 2200),
                    editable = true,
                ),
                node(
                    path = listOf(1),
                    desc = "Voice",
                    className = "android.widget.ImageButton",
                    bounds = Bounds(840, 2070, 920, 2190),
                    clickable = true,
                ),
                node(
                    path = listOf(2),
                    desc = null,
                    className = "android.widget.ImageButton",
                    bounds = Bounds(940, 2070, 1040, 2190),
                    clickable = true,
                ),
            ),
        )
        val rowInsp = ChatGPTNodeInspector.inspect(ScreenSnapshot(BridgeConstants.CHATGPT_PACKAGE, 1080, 2400, listOf(unlabeledRowRoot)))
        assertNotNull(rowInsp.sendButton)
        assertEquals(940, rowInsp.sendButton!!.bounds.left)
    }

    @Test
    fun reassemblesMultiNodeComposeJsonReply() {
        val root = node(
            path = emptyList(),
            bounds = Bounds(0, 0, 1080, 2400),
            children = listOf(
                node(listOf(0), text = BridgeConstants.DIAG_PROBE_MESSAGE, bounds = Bounds(40, 300, 1020, 500)),
                node(listOf(1), text = """{"protocol":"LUIMAS_V1",""", bounds = Bounds(40, 600, 980, 660)),
                node(listOf(2), text = """"task_id":"diag_rt_01",""", bounds = Bounds(40, 665, 980, 725)),
                node(listOf(3), text = """"action":"noop","parameters":{"reason":"ok"}}""", bounds = Bounds(40, 730, 980, 790)),
                node(listOf(4), desc = "Copy", bounds = Bounds(40, 820, 120, 880), clickable = true),
            ),
        )
        val insp = ChatGPTNodeInspector.inspect(ScreenSnapshot(BridgeConstants.CHATGPT_PACKAGE, 1080, 2400, listOf(root)))
        val payloads = ChatGPTNodeInspector.extractAssistantPayloads(insp)
        val parsed = payloads.firstNotNullOfOrNull { CommandParser.parseFirst(it) as? CommandParseResult.Success }
        assertNotNull(parsed)
        assertEquals(BridgeAction.NOOP, parsed!!.action)
        assertEquals("diag_rt_01", parsed.command.taskId)
    }

    @Test
    fun locatesComposerWithKeyboardOpenEvenWhenImeMarksCovered() {
        val coveredComposer = node(
            path = listOf(0),
            hint = "Ask anything",
            className = "android.widget.EditText",
            bounds = Bounds(40, 1280, 900, 1420),
            editable = true,
        ).copy(focused = true, covered = true, visibleToUser = true)
        val root = node(
            path = emptyList(),
            bounds = Bounds(0, 0, 1080, 2400),
            children = listOf(coveredComposer),
        )
        val snap = ScreenSnapshot(
            packageName = BridgeConstants.CHATGPT_PACKAGE,
            displayWidth = 1080,
            displayHeight = 2400,
            roots = listOf(root),
            keyboardVisible = true,
        )
        val inspection = ChatGPTNodeInspector.inspect(snap)

        assertNotNull(inspection.inputField)
        assertTrue(inspection.keyboardVisible)
        assertTrue(inspection.inputFieldReason.startsWith("pass2:"))
    }

    @Test
    fun locatesComposerWithKeyboardClosedAndUnfocusedAskAnythingHint() {
        val unfocusedComposer = node(
            path = listOf(0),
            hint = "Ask anything",
            className = "android.widget.EditText",
            bounds = Bounds(40, 2060, 860, 2200),
            editable = true,
        ).copy(focused = false, covered = false, visibleToUser = true)
        val root = node(
            path = emptyList(),
            bounds = Bounds(0, 0, 1080, 2400),
            children = listOf(unfocusedComposer),
        )
        val snap = ScreenSnapshot(
            packageName = BridgeConstants.CHATGPT_PACKAGE,
            displayWidth = 1080,
            displayHeight = 2400,
            roots = listOf(root),
            keyboardVisible = false,
        )
        val inspection = ChatGPTNodeInspector.inspect(snap)

        assertNotNull(inspection.inputField)
        assertFalse(inspection.keyboardVisible)
        assertTrue(inspection.inputFieldReason.startsWith("pass1:"))
    }

    @Test
    fun locatesFocusedCustomComposeInputAndStillExcludesProtectedFields() {
        val customCompose = node(
            path = listOf(0),
            hint = "Message ChatGPT",
            className = "android.view.View",
            bounds = Bounds(40, 1300, 900, 1440),
            editable = false,
        ).copy(focused = true, visibleToUser = true)
        val otpNode = node(
            path = listOf(1),
            hint = "Enter OTP code",
            className = "android.widget.EditText",
            bounds = Bounds(40, 1100, 900, 1200),
            editable = true,
        ).copy(focused = false, visibleToUser = true)

        val snap = ScreenSnapshot(
            packageName = BridgeConstants.CHATGPT_PACKAGE,
            displayWidth = 1080,
            displayHeight = 2400,
            roots = listOf(node(emptyList(), bounds = Bounds(0, 0, 1080, 2400), children = listOf(customCompose, otpNode))),
            keyboardVisible = true,
        )
        val insp = ChatGPTNodeInspector.inspect(snap)
        assertNotNull(insp.inputField)
        assertEquals("Message ChatGPT", insp.inputField?.hint)
        assertTrue(insp.inputFieldReason.startsWith("pass3:"))

        // Password-only screen must never return a composer.
        val pwOnly = node(
            path = listOf(0),
            hint = "Password",
            className = "android.widget.EditText",
            bounds = Bounds(40, 1200, 900, 1300),
            editable = true,
        ).copy(password = true, focused = true, visibleToUser = true)
        val pwInsp = ChatGPTNodeInspector.inspect(
            ScreenSnapshot(BridgeConstants.CHATGPT_PACKAGE, 1080, 2400, listOf(node(emptyList(), bounds = Bounds(0, 0, 1080, 2400), children = listOf(pwOnly))), keyboardVisible = true),
        )
        assertNull(pwInsp.inputField)
    }

    @Test
    fun weakVoiceCuesWithoutActiveVoiceControlsDoNotTriggerFalseVoiceMode() {
        val root = node(
            path = emptyList(),
            bounds = Bounds(0, 0, 1080, 2400),
            children = listOf(
                node(listOf(0), desc = "Start voice", bounds = Bounds(900, 2060, 1020, 2180), clickable = true),
                node(listOf(1), desc = "Voice mode", bounds = Bounds(760, 2060, 880, 2180), clickable = true),
            ),
        )
        val insp = ChatGPTNodeInspector.inspect(ScreenSnapshot(BridgeConstants.CHATGPT_PACKAGE, 1080, 2400, listOf(root)))
        assertFalse(insp.isVoiceModeLikely)
    }
}
