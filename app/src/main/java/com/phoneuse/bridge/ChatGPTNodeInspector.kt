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
    val ownAppInFront: Boolean = false,
    val observedPackage: String? = null,
    val sendButtonReason: String = "",
    val inputFieldReason: String = "",
    val inputFieldCandidateCount: Int = 0,
    val keyboardVisible: Boolean = false,
)

/**
 * Pure heuristic inspector for the official ChatGPT Android app (`com.openai.chatgpt`).
 * Works strictly on public AccessibilityNodeInfo snapshots converted to [UiNode] —
 * never assumes undocumented APIs, never inspects private app storage or traffic.
 */
object ChatGPTNodeInspector {

    private val inputHints = listOf(
        "message", "ask anything", "ask chatgpt", "type a message", "prompt", "chatgpt",
        "ask about", "reply", "write a message", "chat",
    )
    private val sendLabels = listOf(
        "send message", "send prompt", "send now", "send", "submit",
    )
    private val stopLabels = listOf(
        "stop generating", "stop streaming", "stop response", "stop",
    )
    private val nonSendComposerLabels = listOf(
        "voice", "start voice", "dictate", "microphone", "mic", "attach", "add", "plus",
        "camera", "photo", "photos", "gallery", "file", "files", "upload", "search",
        "web", "reason", "think", "model", "menu", "sidebar", "close", "cancel", "back",
        "clear", "emoji", "more", "tool", "tools", "deep research", "create image",
    )
    private val assistantActionLabels = listOf(
        "copy", "read aloud", "good response", "bad response", "regenerate", "share",
        "thumbs up", "thumbs down", "like", "dislike", "switch model",
    )
    private val voiceModeLabels = listOf(
        "end voice", "exit voice", "mute", "unmute", "turn on camera", "start voice",
        "voice mode", "listening", "speaking", "connecting", "advanced voice", "tap to interrupt",
    )
    private val chromeLabels = setOf(
        "new chat", "menu", "open sidebar", "sidebar", "attach", "add", "camera", "photos",
        "files", "voice", "dictate", "microphone", "send", "send message", "stop", "copy",
        "read aloud", "good response", "bad response", "regenerate", "share", "search",
        "temporary chat", "chatgpt", "settings", "more options", "copy code", "json",
    )
    private val zeroWidthRegex = Regex("[\\u200B-\\u200F\\uFEFF]")
    private val whitespaceRegex = Regex("\\s+")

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
        val parents = HashMap<UiNodeIdentity, UiNode>(256)
        collectNodes(snapshot.appRoots, nodes, parents)

        val notes = ArrayList<String>()
        if (snapshot.truncated) notes.add("Accessibility tree was truncated before completion (nodes=${nodes.size})")
        if (snapshot.ownAppInFront) {
            notes.add("Luimas itself is currently in the foreground (Switch to ChatGPT first)")
        } else if (!isForeground) {
            notes.add("Foreground package is '${snapshot.packageName ?: "unknown"}', expected '${BridgeConstants.CHATGPT_PACKAGE}'")
        }

        val (inputField, inputReason, candidateCount) = locateInputField(nodes, snapshot.displayHeight, snapshot.keyboardVisible)
        val (sendButton, sendReason) = locateSendButton(nodes, parents, inputField, snapshot.displayWidth, snapshot.displayHeight)
        val stopButton = locateStopButton(nodes, inputField, snapshot.displayHeight)
        val voiceIndicators = detectVoiceModeIndicators(nodes)
        val strongVoiceCues = voiceIndicators.any {
            it == "end voice" || it == "exit voice" || it == "mute" || it == "unmute" ||
                it == "listening" || it == "speaking" || it == "tap to interrupt" || it == "advanced voice"
        }
        val isVoiceModeLikely = isForeground && inputField == null && voiceIndicators.size >= 2 && strongVoiceCues

        val messages = if (isForeground) extractMessages(nodes, inputField, snapshot.displayWidth, snapshot.displayHeight) else emptyList()
        val lastAssistant = messages.lastOrNull { it.role == ChatMessageRole.ASSISTANT && !isDiagProbeText(it.text) }
        val lastUser = messages.lastOrNull { it.role == ChatMessageRole.USER }

        if (inputField != null && inputReason.isNotEmpty()) {
            notes.add("Input field: $inputReason")
        }
        if (isForeground && inputField == null && !isVoiceModeLikely) {
            notes.add("No editable composer node found (nodes=${nodes.size}, kb=${snapshot.keyboardVisible}, candidates=$candidateCount)")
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
        if (sendButton != null && sendReason.isNotEmpty()) {
            notes.add("Send button: $sendReason")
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
            ownAppInFront = snapshot.ownAppInFront,
            observedPackage = snapshot.packageName,
            sendButtonReason = sendReason,
            inputFieldReason = inputReason,
            inputFieldCandidateCount = candidateCount,
            keyboardVisible = snapshot.keyboardVisible,
        )
    }

    /** Returns true if [text] is our own diagnostic probe message (must never be mistaken for an assistant reply). */
    fun isDiagProbeText(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        return text.contains(BridgeConstants.DIAG_PROBE_MARKER, ignoreCase = false)
    }

    /**
     * Normalizes text for resilient comparison when Jetpack Compose trims, wraps,
     * or inserts zero-width characters in editable inputs.
     */
    fun normalizeForCompare(text: String): String =
        text.replace(zeroWidthRegex, "")
            .replace('\u00A0', ' ')
            .replace(whitespaceRegex, " ")
            .trim()

    /**
     * Compares observed composer text against expected text without masking genuine mismatches.
     */
    fun compareComposerText(observed: String?, hint: String?, expected: String): TextVerificationStatus {
        val rawObs = observed.orEmpty()
        val effectiveObs = if (!hint.isNullOrEmpty() && rawObs == hint && expected != hint) "" else rawObs
        if (effectiveObs.isBlank()) return TextVerificationStatus.EMPTY_FIELD
        if (effectiveObs == expected) return TextVerificationStatus.EXACT_MATCH

        val normObs = normalizeForCompare(effectiveObs)
        val normExp = normalizeForCompare(expected)
        if (normObs == normExp) return TextVerificationStatus.NORMALIZED_MATCH

        // Partial match: useful diagnostic evidence, NOT treated as full verification PASS.
        val keyPrefix = normExp.take(minOf(24, normExp.length))
        val keySuffix = normExp.takeLast(minOf(24, normExp.length))
        if ((keyPrefix.length >= 8 && normObs.contains(keyPrefix)) ||
            (keySuffix.length >= 8 && normObs.contains(keySuffix)) ||
            normExp.contains(normObs)
        ) {
            return TextVerificationStatus.PARTIAL_MATCH
        }
        return TextVerificationStatus.MISMATCH
    }

    /**
     * Builds ordered assistant text payloads suitable for [CommandParser.parseFirst].
     * Handles both single-node replies and multi-node Compose Markdown/code blocks split across lines.
     * Explicitly excludes [BridgeConstants.DIAG_PROBE_MARKER] user echoes.
     */
    fun extractAssistantPayloads(inspection: ChatGPTInspection): List<String> {
        val out = ArrayList<String>()
        val nonProbe = inspection.messages.filter { !isDiagProbeText(it.text) }

        // 1. Explicit/high-confidence assistant messages (newest first).
        for (m in nonProbe.asReversed()) {
            if (m.role == ChatMessageRole.ASSISTANT) {
                out.add(m.text)
            }
        }

        // 2. Reassemble contiguous non-user nodes below the latest user message (Compose split code blocks).
        val lastUserIdx = nonProbe.indexOfLast { it.role == ChatMessageRole.USER }
        val tail = if (lastUserIdx >= 0) nonProbe.subList(lastUserIdx + 1, nonProbe.size) else nonProbe
        if (tail.isNotEmpty()) {
            val joined = tail.joinToString("\n") { it.text }.trim()
            if (joined.isNotEmpty() && !isDiagProbeText(joined) && joined !in out) {
                out.add(joined)
            }
            val compactJoined = tail.joinToString("") { it.text }.trim()
            if (compactJoined.isNotEmpty() && !isDiagProbeText(compactJoined) && compactJoined !in out) {
                out.add(compactJoined)
            }
            for (m in tail.asReversed()) {
                if (m.text !in out && m.text.contains("LUIMAS_V1")) {
                    out.add(m.text)
                }
            }
        }

        return out
    }

    /** Finds the newest non-probe assistant text (single or reassembled code block). */
    fun bestAssistantResponseText(inspection: ChatGPTInspection): String? {
        val payloads = extractAssistantPayloads(inspection)
        // Prefer any payload carrying LUIMAS_V1 JSON; otherwise fall back to last assistant bubble.
        payloads.firstOrNull { it.contains(BridgeConstants.PROTOCOL_VERSION) && it.contains("{") }?.let { return it }
        return inspection.lastAssistantMessage?.text?.takeUnless { isDiagProbeText(it) }
    }

    /** Checks whether [probeText] (or its unique marker) appears in the visible message list above the composer. */
    fun isProbeVisibleInChat(inspection: ChatGPTInspection, probeText: String = BridgeConstants.DIAG_PROBE_MESSAGE): Boolean {
        val marker = BridgeConstants.DIAG_PROBE_MARKER
        val normProbe = normalizeForCompare(probeText)
        return inspection.messages.any { msg ->
            msg.text.contains(marker) || normalizeForCompare(msg.text).contains(normProbe.take(28))
        }
    }

    private data class UiNodeIdentity(val windowId: Int, val path: List<Int>)

    private fun collectNodes(
        roots: List<UiNode>,
        out: MutableList<UiNode>,
        parents: MutableMap<UiNodeIdentity, UiNode>,
    ) {
        val stack = ArrayDeque<UiNode>()
        for (r in roots.asReversed()) stack.addLast(r)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            out.add(n)
            for (c in n.children.asReversed()) {
                parents[UiNodeIdentity(c.windowId, c.path)] = n
                stack.addLast(c)
            }
        }
    }

    private fun clickableSelfOrAncestor(node: UiNode, parents: Map<UiNodeIdentity, UiNode>, maxDepth: Int = 2): UiNode? {
        var cur: UiNode? = node
        repeat(maxDepth + 1) {
            val c = cur ?: return null
            if (c.clickable && c.enabled && c.visibleToUser && !c.covered && !c.editable) return c
            cur = parents[UiNodeIdentity(c.windowId, c.path)]
        }
        return null
    }

    private fun combinedLabel(n: UiNode): String =
        listOfNotNull(n.text, n.contentDescription, n.hint).joinToString(" ").trim()

    private fun lowerLabel(n: UiNode): String = combinedLabel(n).lowercase(Locale.ROOT)

    private fun locateInputField(
        nodes: List<UiNode>,
        displayHeight: Int,
        keyboardVisible: Boolean,
    ): Triple<UiNode?, String, Int> {
        val allEditableLike = nodes.filter { n ->
            n.enabled && !n.password &&
                (n.editable || n.className?.contains("EditText", ignoreCase = true) == true)
        }
        val protectedCheck = { n: UiNode ->
            com.phoneuse.agent.TextEntryPolicy.isProtected(
                listOfNotNull(n.hint, n.contentDescription, n.viewId).joinToString(" "),
            )
        }

        fun score(n: UiNode): Int {
            var s = 0
            val label = lowerLabel(n)
            if (inputHints.any { label.contains(it) }) s += 50
            if (n.focused) s += 35
            if (n.visibleToUser) s += 15
            if (!n.covered) s += 15
            if (n.bounds.centerY >= displayHeight * 0.30) s += 25
            if (n.bounds.right - n.bounds.left >= 200) s += 10
            if (n.viewId?.contains("message", ignoreCase = true) == true ||
                n.viewId?.contains("input", ignoreCase = true) == true ||
                n.viewId?.contains("composer", ignoreCase = true) == true
            ) s += 25
            return s
        }

        // Pass 1: Strict visible, uncovered editable / EditText node.
        val strict = allEditableLike.filter { it.visibleToUser && !it.covered && !protectedCheck(it) }
        strict.maxByOrNull(::score)?.let {
            return Triple(it, "pass1:visible_uncovered (cls=${it.className ?: "?"}, focused=${it.focused}, kb=$keyboardVisible)", allEditableLike.size)
        }

        // Pass 2: Recover editable / EditText marked `covered=true` (e.g. IME window region overlap on Android 16 / OxygenOS 16)
        // or transiently reporting visibleToUser=false during layout/keyboard animation.
        val recovered = allEditableLike.filter { n ->
            !protectedCheck(n) && (
                n.focused ||
                    keyboardVisible ||
                    inputHints.any { lowerLabel(n).contains(it) } ||
                    n.viewId?.contains("input", ignoreCase = true) == true ||
                    n.viewId?.contains("composer", ignoreCase = true) == true ||
                    n.viewId?.contains("message", ignoreCase = true) == true
                )
        }
        recovered.maxByOrNull(::score)?.let {
            return Triple(it, "pass2:ime_or_hint_recovery (covered=${it.covered}, visible=${it.visibleToUser}, focused=${it.focused}, kb=$keyboardVisible)", allEditableLike.size)
        }

        // Pass 3: Non-EditText Compose input that has explicit input focus and composer semantics (never password/OTP).
        val focusedCompose = nodes.filter { n ->
            n.enabled && !n.password && n.focused && n.visibleToUser && !protectedCheck(n) && (
                inputHints.any { lowerLabel(n).contains(it) } ||
                    n.viewId?.contains("input", ignoreCase = true) == true ||
                    n.viewId?.contains("composer", ignoreCase = true) == true ||
                    n.viewId?.contains("message", ignoreCase = true) == true
                )
        }
        focusedCompose.maxByOrNull(::score)?.let {
            return Triple(it, "pass3:focused_compose (cls=${it.className ?: "?"}, id=${it.viewId ?: "none"})", allEditableLike.size)
        }

        return Triple(null, "not found (editableLike=${allEditableLike.size}, kb=$keyboardVisible)", allEditableLike.size)
    }

    private fun locateSendButton(
        nodes: List<UiNode>,
        parents: Map<UiNodeIdentity, UiNode>,
        input: UiNode?,
        displayWidth: Int,
        displayHeight: Int,
    ): Pair<UiNode?, String> {
        val minY = if (input != null) input.bounds.top - 260 else (displayHeight * 0.45).toInt()
        val maxY = if (input != null) input.bounds.bottom + 260 else displayHeight

        // Pass 1: Explicit label / contentDescription / viewId on the button or a direct child inside a clickable wrapper.
        for (n in nodes) {
            if (!n.visibleToUser || n.covered || !n.enabled || n.editable) continue
            if (n.bounds.centerY < minY || n.bounds.centerY > maxY) continue
            val desc = lowerLabel(n)
            val viewId = n.viewId?.lowercase(Locale.ROOT).orEmpty()
            val isStop = stopLabels.any { desc == it || (it.length > 4 && desc.contains(it)) }
            val isVoiceOnly = desc == "voice" || desc == "start voice" || desc == "dictate" || desc == "microphone"
            if (isStop || isVoiceOnly) continue

            val explicitMatch = sendLabels.any { desc == it || desc.contains(it) } ||
                desc == "↑" ||
                viewId.contains("send_button") ||
                viewId.contains("composer_send") ||
                viewId.endsWith("/send")
            if (explicitMatch) {
                val clickable = clickableSelfOrAncestor(n, parents)
                if (clickable != null) {
                    val via = if (clickable === n) "direct" else "wrapper"
                    return clickable to "matched explicit '$desc' ($via)"
                }
            }
        }

        // Pass 2: Composer is non-empty -> right-most clickable action button in composer row excluding known non-send buttons.
        val composerHasText = input != null && !input.text.isNullOrBlank() && input.text != input.hint
        if (composerHasText && input != null) {
            val rowCandidates = nodes.filter { n ->
                n.visibleToUser && !n.covered && n.enabled && n.clickable && !n.editable &&
                    n.bounds.centerY in (input.bounds.top - 100)..(input.bounds.bottom + 220) &&
                    n.bounds.centerX > (displayWidth * 0.65).toInt() &&
                    (n.bounds.right - n.bounds.left) in 24..(displayWidth * 0.30).toInt() &&
                    (n.bounds.bottom - n.bounds.top) in 24..300
            }.filterNot { n ->
                val d = lowerLabel(n)
                stopLabels.any { d == it || (it.length > 4 && d.contains(it)) } ||
                    nonSendComposerLabels.any { d == it || d.startsWith("$it ") }
            }
            val rightMost = rowCandidates.maxByOrNull { it.bounds.right }
            if (rightMost != null) {
                val d = lowerLabel(rightMost).ifEmpty { "unlabeled" }
                return rightMost to "composer-row right-most candidate ('$d')"
            }
        }

        return null to "not found"
    }

    private fun locateStopButton(nodes: List<UiNode>, input: UiNode?, displayHeight: Int): UiNode? {
        val minY = if (input != null) input.bounds.top - 260 else (displayHeight * 0.45).toInt()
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
        // Explicit guard: our own diagnostic probe MUST always be classified as USER.
        if (isDiagProbeText(text)) {
            return Triple(ChatMessageRole.USER, 0.99f, "Diagnostic probe marker (user prompt)")
        }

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
            ay >= n.bounds.bottom - 20 && ay <= n.bounds.bottom + 260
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
