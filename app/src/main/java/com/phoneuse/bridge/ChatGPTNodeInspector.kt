package com.phoneuse.bridge

import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.UiNode
import java.util.Locale

enum class ChatMessageRole {
    USER,
    ASSISTANT,
    UNKNOWN,
}

data class ChatMessageCandidate(
    val role: ChatMessageRole,
    val text: String,
    val node: UiNode,
    val confidence: Float,
    val reason: String,
)

data class ChatGPTInspection(
    val isChatGPTForeground: Boolean,
    val totalNodeCount: Int,
    val inputField: UiNode?,
    val sendButton: UiNode?,
    val stopButton: UiNode?,
    val voiceModeIndicators: List<String>,
    val isVoiceModeLikely: Boolean,
    val isStreamingLikely: Boolean,
    val messages: List<ChatMessageCandidate>,
    val lastAssistantMessage: ChatMessageCandidate?,
    val lastUserMessage: ChatMessageCandidate?,
    val notes: List<String>,
)

/**
 * Pure heuristic inspector for the official ChatGPT Android app (`com.openai.chatgpt`).
 * Works strictly on public AccessibilityNodeInfo snapshots converted to [UiNode] —
 * never assumes undocumented APIs, never inspects private app storage or traffic.
 *
 * Reports explicit confidence and notes whenever UI semantics may differ across app versions.
 */
object ChatGPTNodeInspector {

    private val inputHints = listOf(
        "message", "ask anything", "ask chatgpt", "type a message", "prompt", "chatgpt",
    )
    private val sendLabels = listOf(
        "send message", "send prompt", "send", "submit",
    )
    private val stopLabels = listOf(
        "stop generating", "stop streaming", "stop response", "stop",
    )
    private val assistantActionLabels = listOf(
        "copy", "read aloud", "good response", "bad response", "regenerate", "share", "thumbs up", "thumbs down",
    )
    private val voiceModeLabels = listOf(
        "end voice", "exit voice", "mute", "unmute", "turn on camera", "start voice",
        "voice mode", "listening", "speaking", "connecting", "advanced voice", "tap to interrupt",
    )
    private val chromeLabels = setOf(
        "new chat", "menu", "open sidebar", "sidebar", "attach", "add", "camera", "photos",
        "files", "voice", "dictate", "microphone", "send", "send message", "stop", "copy",
        "read aloud", "good response", "bad response", "regenerate", "share", "search",
        "temporary chat", "chatgpt", "settings", "more options",
    )

    fun inspect(snapshot: ScreenSnapshot?): ChatGPTInspection {
        if (snapshot == null) {
            return ChatGPTInspection(
                isChatGPTForeground = false,
                totalNodeCount = 0,
                inputField = null,
                sendButton = null,
                stopButton = null,
                voiceModeIndicators = emptyList(),
                isVoiceModeLikely = false,
                isStreamingLikely = false,
                messages = emptyList(),
                lastAssistantMessage = null,
                lastUserMessage = null,
                notes = listOf("No screen snapshot available"),
            )
        }

        val isForeground = snapshot.packageName == BridgeConstants.CHATGPT_PACKAGE
        val nodes = ArrayList<UiNode>(256)
        collectNodes(snapshot.appRoots, nodes)

        val notes = ArrayList<String>()
        if (snapshot.truncated) notes.add("Accessibility tree was truncated before completion")
        if (!isForeground) notes.add("Foreground package is '${snapshot.packageName ?: "unknown"}', expected '${BridgeConstants.CHATGPT_PACKAGE}'")

        val inputField = locateInputField(nodes, snapshot.displayHeight)
        val sendButton = locateSendButton(nodes, inputField, snapshot.displayHeight)
        val stopButton = locateStopButton(nodes, inputField, snapshot.displayHeight)
        val voiceIndicators = detectVoiceModeIndicators(nodes)
        val isVoiceModeLikely = isForeground && inputField == null && voiceIndicators.size >= 2

        val messages = if (isForeground) extractMessages(nodes, inputField, snapshot.displayWidth, snapshot.displayHeight) else emptyList()
        val lastAssistant = messages.lastOrNull { it.role == ChatMessageRole.ASSISTANT }
        val lastUser = messages.lastOrNull { it.role == ChatMessageRole.USER }

        if (isForeground && inputField == null && !isVoiceModeLikely) {
            notes.add("No editable composer node found (may be in sidebar, login, modal, or custom view)")
        }
        if (isForeground && messages.isEmpty() && !isVoiceModeLikely) {
            notes.add("No conversation message candidates found on screen")
        }
        if (stopButton != null) {
            notes.add("Active Stop control detected: response likely streaming")
        }
        if (isVoiceModeLikely) {
            notes.add("Voice Mode UI detected (${voiceIndicators.joinToString()}); text composer absent")
        }

        return ChatGPTInspection(
            isChatGPTForeground = isForeground,
            totalNodeCount = nodes.size,
            inputField = inputField,
            sendButton = sendButton,
            stopButton = stopButton,
            voiceModeIndicators = voiceIndicators,
            isVoiceModeLikely = isVoiceModeLikely,
            isStreamingLikely = stopButton != null,
            messages = messages,
            lastAssistantMessage = lastAssistant,
            lastUserMessage = lastUser,
            notes = notes,
        )
    }

    private fun collectNodes(roots: List<UiNode>, out: MutableList<UiNode>) {
        val stack = ArrayDeque<UiNode>()
        for (r in roots.asReversed()) stack.addLast(r)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            out.add(n)
            for (c in n.children.asReversed()) stack.addLast(c)
        }
    }

    private fun combinedLabel(n: UiNode): String =
        listOfNotNull(n.text, n.contentDescription, n.hint).joinToString(" ").trim()

    private fun lowerLabel(n: UiNode): String = combinedLabel(n).lowercase(Locale.ROOT)

    private fun locateInputField(nodes: List<UiNode>, displayHeight: Int): UiNode? {
        val editables = nodes.filter { n ->
            n.visibleToUser && !n.covered && n.enabled && !n.password &&
                (n.editable || n.className?.contains("EditText", ignoreCase = true) == true)
        }
        if (editables.isEmpty()) return null
        return editables.maxByOrNull { n ->
            var score = 0
            val label = lowerLabel(n)
            if (inputHints.any { label.contains(it) }) score += 50
            if (n.focused) score += 20
            if (n.bounds.centerY >= displayHeight * 0.55) score += 30
            if (n.bounds.right - n.bounds.left >= 200) score += 10
            if (n.viewId?.contains("message", ignoreCase = true) == true ||
                n.viewId?.contains("input", ignoreCase = true) == true ||
                n.viewId?.contains("composer", ignoreCase = true) == true
            ) score += 25
            score
        }
    }

    private fun locateSendButton(nodes: List<UiNode>, input: UiNode?, displayHeight: Int): UiNode? {
        val minY = if (input != null) input.bounds.top - 220 else (displayHeight * 0.55).toInt()
        val candidates = nodes.filter { n ->
            n.visibleToUser && !n.covered && n.enabled && n.clickable && !n.editable &&
                n.bounds.centerY >= minY
        }
        return candidates.firstOrNull { n ->
            val desc = lowerLabel(n)
            val viewId = n.viewId?.lowercase(Locale.ROOT).orEmpty()
            val isStop = stopLabels.any { desc == it || desc.contains(it) }
            val isVoiceOnly = (desc == "voice" || desc == "start voice" || desc == "dictate" || desc == "microphone")
            if (isStop || isVoiceOnly) return@firstOrNull false
            sendLabels.any { desc == it || desc.contains(it) } ||
                desc == "↑" ||
                viewId.contains("send_button") ||
                viewId.endsWith("/send")
        }
    }

    private fun locateStopButton(nodes: List<UiNode>, input: UiNode?, displayHeight: Int): UiNode? {
        val minY = if (input != null) input.bounds.top - 220 else (displayHeight * 0.5).toInt()
        return nodes.firstOrNull { n ->
            n.visibleToUser && !n.covered && n.bounds.centerY >= minY &&
                stopLabels.any { label ->
                    val d = lowerLabel(n)
                    d == label || (label.length > 4 && d.contains(label))
                }
        }
    }

    private fun detectVoiceModeIndicators(nodes: List<UiNode>): List<String> {
        val found = LinkedHashSet<String>()
        for (n in nodes) {
            if (!n.visibleToUser || n.covered) continue
            val d = lowerLabel(n)
            if (d.isEmpty() || d.length > 80) continue
            for (indicator in voiceModeLabels) {
                if (d == indicator || d.contains(indicator)) {
                    found.add(indicator)
                }
            }
        }
        return found.toList()
    }

    private fun extractMessages(
        nodes: List<UiNode>,
        inputField: UiNode?,
        displayWidth: Int,
        displayHeight: Int,
    ): List<ChatMessageCandidate> {
        val topCutoff = (displayHeight * 0.08).toInt()
        val bottomCutoff = inputField?.bounds?.top ?: (displayHeight * 0.88).toInt()
        val assistantActionYs = nodes
            .filter { n ->
                n.visibleToUser && n.clickable && assistantActionLabels.any { lbl ->
                    lowerLabel(n).let { it == lbl || it.contains(lbl) }
                }
            }
            .map { it.bounds.centerY }

        val raw = ArrayList<ChatMessageCandidate>()
        for (n in nodes) {
            if (!n.visibleToUser || n.covered || n.editable) continue
            if (n.bounds.bottom <= topCutoff || n.bounds.top >= bottomCutoff) continue
            val text = n.text?.trim().orEmpty()
            if (text.length < 2) continue
            if (text.lowercase(Locale.ROOT) in chromeLabels) continue
            if (n.clickable && text.length <= 24 && assistantActionLabels.any { text.lowercase(Locale.ROOT).contains(it) }) continue
            // Avoid duplicating identical parent/child text nodes.
            if (raw.any { it.text == text && kotlin.math.abs(it.node.bounds.top - n.bounds.top) < 20 }) continue

            val (role, confidence, reason) = classifyMessage(n, text, displayWidth, assistantActionYs)
            raw.add(ChatMessageCandidate(role, text, n, confidence, reason))
        }
        return raw.sortedBy { it.node.bounds.top }
    }

    private fun classifyMessage(
        n: UiNode,
        text: String,
        displayWidth: Int,
        assistantActionYs: List<Int>,
    ): Triple<ChatMessageRole, Float, String> {
        val desc = n.contentDescription?.lowercase(Locale.ROOT).orEmpty()
        val viewId = n.viewId?.lowercase(Locale.ROOT).orEmpty()
        if (desc.contains("you said") || desc.contains("user message") || viewId.contains("user_message")) {
            return Triple(ChatMessageRole.USER, 0.95f, "Explicit user role label/id")
        }
        if (desc.contains("chatgpt said") || desc.contains("assistant message") || viewId.contains("assistant_message")) {
            return Triple(ChatMessageRole.ASSISTANT, 0.95f, "Explicit assistant role label/id")
        }

        val width = displayWidth.coerceAtLeast(1)
        val leftRatio = n.bounds.left.toFloat() / width
        val rightRatio = n.bounds.right.toFloat() / width
        val boxWidthRatio = (n.bounds.right - n.bounds.left).toFloat() / width
        val hasNearbyActionBar = assistantActionYs.any { ay ->
            ay >= n.bounds.bottom - 20 && ay <= n.bounds.bottom + 240
        }

        if (text.contains("\"protocol\"") && text.contains(BridgeConstants.PROTOCOL_VERSION)) {
            return Triple(ChatMessageRole.ASSISTANT, 0.85f, "Contains LUIMAS_V1 structured payload")
        }
        if (leftRatio > 0.22f && rightRatio > 0.82f && boxWidthRatio < 0.76f) {
            return Triple(ChatMessageRole.USER, 0.72f, "Right-aligned message bubble geometry")
        }
        if (hasNearbyActionBar) {
            return Triple(ChatMessageRole.ASSISTANT, 0.78f, "Followed by assistant action toolbar")
        }
        if (leftRatio < 0.14f && boxWidthRatio > 0.65f) {
            return Triple(ChatMessageRole.ASSISTANT, 0.62f, "Full-width left-aligned response block")
        }
        return Triple(ChatMessageRole.UNKNOWN, 0.30f, "Ambiguous alignment/semantics")
    }
}
