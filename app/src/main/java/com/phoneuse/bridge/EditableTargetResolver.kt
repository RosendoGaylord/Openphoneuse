package com.phoneuse.bridge

import com.phoneuse.screen.UiNode
import com.phoneuse.agent.TextEntryPolicy

/** Field identity, not mere occurrence of matching text somewhere in a screen. */
internal object EditableTargetResolver {
    fun select(
        roots: List<UiNode>,
        hint: String? = null,
        resourceId: String? = null,
        anchor: UiNode? = null,
    ): UiNode? {
        val candidates = editableNodes(roots).filter { node ->
            (anchor == null || sameField(anchor, node)) &&
                (resourceId.isNullOrBlank() || idMatches(node.viewId, resourceId)) &&
                (hint.isNullOrBlank() || matchesHint(node, hint))
        }
        // Never fall through to the focused title, recipient, or another editor when a
        // selector was supplied but missing. Multiple editors require disambiguation.
        return candidates.singleOrNull()
    }

    fun readback(roots: List<UiNode>, chosen: UiNode, expected: String): Boolean =
        editableNodes(roots).singleOrNull { sameField(chosen, it) }?.text == expected

    private fun idMatches(actual: String?, requested: String): Boolean =
        actual == requested || (':' !in requested && actual?.substringAfterLast('/') == requested)

    private fun matchesHint(node: UiNode, hint: String): Boolean =
        listOfNotNull(node.hint, node.contentDescription).any { it.trim().equals(hint.trim(), ignoreCase = true) } ||
            // Some OEM editors expose their placeholder as text instead of a hint.
            (node.hint.isNullOrBlank() && node.text?.trim()?.equals(hint.trim(), ignoreCase = true) == true)

    private fun sameField(a: UiNode, b: UiNode): Boolean =
        a.windowId == b.windowId && a.path == b.path && a.viewId == b.viewId &&
            a.className == b.className && (a.hint.isNullOrBlank() || b.hint.isNullOrBlank() || a.hint == b.hint)

    private fun editableNodes(roots: List<UiNode>): List<UiNode> = buildList {
        val stack = ArrayDeque<UiNode>()
        roots.forEach(stack::addLast)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            if (node.editable && node.visibleToUser && !node.covered && node.enabled && !node.password &&
                !TextEntryPolicy.isProtected(listOfNotNull(node.hint, node.contentDescription, node.viewId).joinToString(" "))) add(node)
            node.children.forEach(stack::addLast)
        }
    }
}
