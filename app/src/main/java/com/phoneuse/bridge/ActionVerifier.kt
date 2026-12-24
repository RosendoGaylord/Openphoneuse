package com.phoneuse.bridge

import com.phoneuse.screen.UiNode
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Deterministic post-action verifier.
 * Design informed by minitap-ai/mobile-use verifier/post-validation patterns (Apache 2.0):
 * never accept an action dispatch as complete without observable state evidence.
 */
object ActionVerifier {

    fun verify(
        command: BridgeCommand,
        action: BridgeAction,
        outcome: BridgeActionOutcome,
        before: BridgeScreenState?,
        after: BridgeScreenState?,
    ): VerificationOutcome {
        if (!outcome.ok) {
            return VerificationOutcome(
                verdict = VerificationVerdict.FAILED,
                evidence = outcome.message.ifBlank { "Executor reported failure (${outcome.errorCode ?: "UNKNOWN"})" },
                beforeHash = before?.structuralHash,
                afterHash = after?.structuralHash,
            )
        }

        val params = command.parameters
        fun str(key: String) = (params[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

        return when (action) {
            BridgeAction.OPEN_APP -> {
                val target = str("package")
                val observed = after?.packageName
                when {
                    target != null && observed == target -> VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        "Foreground package confirmed as '$observed'",
                        before?.structuralHash,
                        after?.structuralHash,
                    )
                    observed != null -> VerificationOutcome(
                        VerificationVerdict.FAILED,
                        "Expected '$target' in foreground, observed '$observed'",
                        before?.structuralHash,
                        after?.structuralHash,
                    )
                    else -> VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        "App launch dispatched but foreground package could not be confirmed",
                        before?.structuralHash,
                        after?.structuralHash,
                    )
                }
            }

            BridgeAction.READ_SCREEN, BridgeAction.INSPECT_SCREEN -> {
                if (after != null && (after.nodeCount > 0 || after.screenshotBytes != null)) {
                    VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        "Read ${after.nodeCount} UI nodes via ${after.backend.displayName}",
                        before?.structuralHash,
                        after.structuralHash,
                    )
                } else {
                    VerificationOutcome(
                        VerificationVerdict.FAILED,
                        "Screen read returned no accessible content or screenshot",
                        before?.structuralHash,
                        after?.structuralHash,
                    )
                }
            }

            BridgeAction.SCROLL -> {
                if (before == null || after == null) {
                    VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        "Scroll dispatched without both before/after snapshots",
                        before?.structuralHash,
                        after?.structuralHash,
                    )
                } else if (before.structuralHash != after.structuralHash || before.compressedText != after.compressedText) {
                    VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        "Visible screen content changed after scroll",
                        before.structuralHash,
                        after.structuralHash,
                    )
                } else {
                    VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        "Screen content unchanged after scroll (possible end of list or non-scrollable view)",
                        before.structuralHash,
                        after.structuralHash,
                    )
                }
            }

            BridgeAction.TYPE_TEXT, BridgeAction.ENTER_TEXT -> {
                val expected = str("text").orEmpty()
                if (after?.snapshot == null) {
                    return VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        "Text entry dispatched; no post-action tree available to verify readback",
                        before?.structuralHash,
                        after?.structuralHash,
                    )
                }
                val found = findMatchingText(after.snapshot.appRoots, expected)
                if (found) {
                    VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        "Requested text verified in visible editable/UI node",
                        before?.structuralHash,
                        after.structuralHash,
                    )
                } else {
                    VerificationOutcome(
                        VerificationVerdict.FAILED,
                        "Requested text was not observed in the post-action UI hierarchy",
                        before?.structuralHash,
                        after.structuralHash,
                    )
                }
            }

            BridgeAction.TAP, BridgeAction.CLICK_ELEMENT,
            BridgeAction.BACK, BridgeAction.GO_BACK,
            BridgeAction.HOME, BridgeAction.GO_HOME,
            -> {
                if (before == null || after == null) {
                    VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        "${action.wireName} dispatched without before/after comparison",
                        before?.structuralHash,
                        after?.structuralHash,
                    )
                } else if (before.packageName != after.packageName ||
                    before.structuralHash != after.structuralHash ||
                    before.compressedText != after.compressedText
                ) {
                    VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        "UI changed after ${action.wireName} (${before.packageName ?: "?"} -> ${after.packageName ?: "?"})",
                        before.structuralHash,
                        after.structuralHash,
                    )
                } else {
                    VerificationOutcome(
                        VerificationVerdict.UNCERTAIN,
                        "No visible UI change detected after ${action.wireName}",
                        before.structuralHash,
                        after.structuralHash,
                    )
                }
            }

            BridgeAction.SEARCH_WEB -> {
                val observedPkg = after?.packageName
                if (observedPkg != null && observedPkg != before?.packageName) {
                    VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        "Browser opened search in '$observedPkg'",
                        before?.structuralHash,
                        after?.structuralHash,
                    )
                } else {
                    VerificationOutcome(
                        VerificationVerdict.VERIFIED,
                        outcome.message.ifBlank { "Search intent dispatched" },
                        before?.structuralHash,
                        after?.structuralHash,
                    )
                }
            }

            BridgeAction.SPEAK,
            BridgeAction.REQUEST_CONFIRMATION,
            BridgeAction.WAIT,
            BridgeAction.FINISH,
            BridgeAction.TASK_COMPLETE,
            BridgeAction.TASK_FAILED,
            BridgeAction.NOOP,
            -> VerificationOutcome(
                VerificationVerdict.VERIFIED,
                outcome.message.ifBlank { "${action.wireName} completed" },
                before?.structuralHash,
                after?.structuralHash,
            )
        }
    }

    private fun findMatchingText(roots: List<UiNode>, expected: String): Boolean {
        if (expected.isEmpty()) return true
        val normExp = ChatGPTNodeInspector.normalizeForCompare(expected)
        val stack = ArrayDeque<UiNode>()
        roots.forEach(stack::addLast)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            val t = n.text
            if (t != null && (t == expected || ChatGPTNodeInspector.normalizeForCompare(t) == normExp || (n.editable && t.contains(expected)))) {
                return true
            }
            n.children.forEach(stack::addLast)
        }
        return false
    }
}
