package com.phoneuse.bridge

import com.phoneuse.screen.Bounds
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.UiNode
import java.util.Locale

enum class WindowMatchStatus {
    EXACT_TARGET,
    FALLBACK_APP,
    SYSTEM_DIALOG,
    MISMATCH,
    EMPTY,
}

data class SemanticElement(
    val index: Int,
    val role: String,
    val label: String,
    val contentDesc: String? = null,
    val resourceId: String? = null,
    val bounds: Bounds,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val enabled: Boolean = true,
    val focused: Boolean = false,
    val moreAfter: Boolean = false,
    val moreBefore: Boolean = false,
    val horizontal: Boolean = false,
    val password: Boolean = false,
    val node: UiNode? = null,
) {
    val shortViewId: String?
        get() = resourceId?.substringAfterLast('/')?.takeIf { it.isNotBlank() }

    fun formatLine(): String = buildString {
        append('[').append(index).append("] ").append(role)
        if (label.isNotBlank()) append(" \"").append(label).append('"')
        val id = shortViewId
        if (id != null && id != label) append(" #").append(id)
        if (editable) append(" editable")
        else if (clickable) append(" click")
        if (scrollable) {
            append(" scroll")
            if (moreAfter) append(if (horizontal) "+R" else "+D")
            if (moreBefore) append(if (horizontal) "+L" else "+U")
        }
        if (checkable) append(if (checked) " [x]" else " [ ]")
        if (!enabled) append(" disabled")
        if (focused) append(" focused")
        if (password) append(" password")
    }
}

data class SemanticScreenSummary(
    val expectedPackage: String?,
    val actualForegroundPackage: String?,
    val capturedPackage: String?,
    val backend: ExecutionBackend,
    val windowMatchStatus: WindowMatchStatus,
    val totalCapturedNodes: Int,
    val visibleNodes: Int,
    val semanticNodes: Int,
    val returnedNodes: Int,
    val truncated: Boolean,
    val hasScrollMore: Boolean,
    val keyboardVisible: Boolean,
    val elements: List<SemanticElement>,
    val formattedText: String,
) {
    val headerLine: String
        get() = "pkg=${capturedPackage ?: "null"} match=$windowMatchStatus nodes(raw=$totalCapturedNodes,vis=$visibleNodes,sem=$semanticNodes,shown=$returnedNodes) scrollMore=$hasScrollMore truncated=$truncated"
}

/**
 * Target-aware semantic screen builder for the experimental bridge.
 *
 * Fixes Phase 2.1 physical-device failures:
 * - Excludes status bar / navigation bar / System UI overlays when reading a target app.
 * - Preserves legitimate system dialogs (e.g. permission dialogs with action buttons).
 * - Never truncates mid-line and always reports honest node counts across the full viewport.
 * - Merges redundant parent-child labels cleanly so items like "Battery" lower in a list are preserved.
 * - Supports semantic element lookup resolving actionable parent containers.
 */
object SemanticScreenBuilder {
    private const val MAX_LABEL_CHARS = 72
    private val ignoredPackages = setOf(
        "com.android.systemui",
        BridgeConstants.CHATGPT_PACKAGE,
    )

    private val ownPackage: String
        get() = runCatching { com.phoneuse.BuildConfig.APPLICATION_ID }.getOrDefault("ai.luimas.assistant")

    data class TargetSelection(
        val roots: List<UiNode>,
        val capturedPackage: String?,
        val status: WindowMatchStatus,
    )

    /**
     * Selects the meaningful UI roots belonging to [expectedPackage], excluding status bar,
     * notification shade, ChatGPT, and Luimas when inspecting a separate target app.
     */
    fun selectTargetRoots(
        snapshot: ScreenSnapshot?,
        expectedPackage: String? = null,
        allowSystemDialog: Boolean = true,
        allowOwnOrChatGPT: Boolean = false,
    ): TargetSelection {
        if (snapshot == null || snapshot.roots.isEmpty()) {
            return TargetSelection(emptyList(), null, WindowMatchStatus.EMPTY)
        }
        val appRoots = snapshot.appRoots
        val systemRoots = snapshot.roots.filter { it.windowId in snapshot.systemWindowIds }

        // If looking for a specific target app, verify package match strictly via window root metadata when available.
        if (!expectedPackage.isNullOrBlank()) {
            if (snapshot.packageName == expectedPackage && appRoots.isNotEmpty()) {
                return TargetSelection(appRoots, expectedPackage, WindowMatchStatus.EXACT_TARGET)
            }
            if (allowSystemDialog && systemRoots.any(::looksLikeInteractiveDialog)) {
                val dialogRoots = systemRoots.filter(::looksLikeInteractiveDialog)
                return TargetSelection(dialogRoots, snapshot.packageName ?: "android", WindowMatchStatus.SYSTEM_DIALOG)
            }
            if (snapshot.packageName != null && snapshot.packageName != expectedPackage) {
                return TargetSelection(emptyList(), snapshot.packageName, WindowMatchStatus.MISMATCH)
            }
            if (appRoots.isEmpty()) {
                return TargetSelection(emptyList(), snapshot.packageName, WindowMatchStatus.EMPTY)
            }
            return TargetSelection(appRoots, snapshot.packageName, WindowMatchStatus.FALLBACK_APP)
        }

        // General capture: prefer non-system app roots, excluding ChatGPT/Luimas only if requested.
        if (appRoots.isNotEmpty()) {
            val pkg = snapshot.packageName
            if (!allowOwnOrChatGPT && (pkg == ownPackage || pkg in ignoredPackages)) {
                if (allowSystemDialog && systemRoots.any(::looksLikeInteractiveDialog)) {
                    return TargetSelection(systemRoots.filter(::looksLikeInteractiveDialog), pkg, WindowMatchStatus.SYSTEM_DIALOG)
                }
                return TargetSelection(appRoots, pkg, WindowMatchStatus.FALLBACK_APP)
            }
            val status = if (pkg != null && pkg != "com.android.systemui") {
                WindowMatchStatus.EXACT_TARGET
            } else {
                WindowMatchStatus.FALLBACK_APP
            }
            return TargetSelection(appRoots, pkg, status)
        }

        if (allowSystemDialog && systemRoots.any(::looksLikeInteractiveDialog)) {
            return TargetSelection(systemRoots.filter(::looksLikeInteractiveDialog), snapshot.packageName ?: "android", WindowMatchStatus.SYSTEM_DIALOG)
        }
        return TargetSelection(emptyList(), snapshot.packageName, WindowMatchStatus.EMPTY)
    }

    private fun looksLikeInteractiveDialog(root: UiNode): Boolean {
        var hasText = false
        var hasButton = false
        val stack = ArrayDeque<UiNode>()
        stack.addLast(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 120) {
            val n = stack.removeLast()
            visited++
            val cls = n.className.orEmpty()
            if (n.clickable && (cls.contains("Button", true) || n.text?.isNotBlank() == true)) hasButton = true
            if (!n.text.isNullOrBlank() && n.text.length >= 4) hasText = true
            if (hasText && hasButton) return true
            n.children.forEach(stack::addLast)
        }
        return false
    }

    fun build(
        snapshot: ScreenSnapshot?,
        expectedPackage: String? = null,
        actualForegroundPackage: String? = snapshot?.packageName,
        backend: ExecutionBackend = ExecutionBackend.ACCESSIBILITY,
        maxElements: Int = 80,
        maxChars: Int = 1_800,
        redactor: (String) -> String = { it },
    ): SemanticScreenSummary {
        val selection = selectTargetRoots(snapshot, expectedPackage)
        if (snapshot == null || selection.roots.isEmpty()) {
            val msg = "No meaningful target UI captured (expected=${expectedPackage ?: "any"}, fg=${actualForegroundPackage ?: "null"}, captured=${selection.capturedPackage ?: "null"}, match=${selection.status})"
            return SemanticScreenSummary(
                expectedPackage = expectedPackage,
                actualForegroundPackage = actualForegroundPackage,
                capturedPackage = selection.capturedPackage,
                backend = backend,
                windowMatchStatus = selection.status,
                totalCapturedNodes = countAllNodes(snapshot?.roots.orEmpty()),
                visibleNodes = 0,
                semanticNodes = 0,
                returnedNodes = 0,
                truncated = snapshot?.truncated ?: false,
                hasScrollMore = false,
                keyboardVisible = snapshot?.keyboardVisible ?: false,
                elements = emptyList(),
                formattedText = msg,
            )
        }

        val totalRaw = countAllNodes(selection.roots)
        var visibleCount = 0
        var hasScrollMore = false
        val collected = ArrayList<SemanticElement>(64)
        val absorbed = HashSet<UiNode>()
        val seenTextAtRow = HashSet<String>()

        fun isVisible(n: UiNode): Boolean {
            if (!n.visibleToUser || n.covered) return false
            val b = n.bounds
            if (b.isEmpty) return false
            return b.left < snapshot.displayWidth && b.right > 0 && b.top < snapshot.displayHeight && b.bottom > 0
        }

        fun ownLabel(n: UiNode): String? {
            val t = n.text?.trim()?.takeIf { it.isNotEmpty() }
            val d = n.contentDescription?.trim()?.takeIf { it.isNotEmpty() }
            val h = n.hint?.trim()?.takeIf { it.isNotEmpty() }
            return t ?: d ?: h
        }

        fun gatherChildText(n: UiNode, out: MutableList<String>) {
            if (n.isActionable && !n.editable) return
            if (isVisible(n)) {
                ownLabel(n)?.let {
                    if (it !in out) out.add(it)
                    absorbed.add(n)
                }
            }
            for (c in n.children) gatherChildText(c, out)
        }

        fun walk(n: UiNode) {
            val vis = isVisible(n)
            if (vis) visibleCount++
            if (n.scrollable && n.moreAfter && !n.horizontal && vis) hasScrollMore = true

            if (vis && n !in absorbed) {
                val own = ownLabel(n)
                val role = shortRole(n)
                val meaningfulAction = n.editable || n.clickable || n.checkable || n.scrollable
                if (meaningfulAction) {
                    val label = if (!own.isNullOrBlank()) {
                        own
                    } else if (n.scrollable && !n.clickable && !n.editable) {
                        ""
                    } else {
                        val parts = ArrayList<String>(4)
                        for (c in n.children) gatherChildText(c, parts)
                        parts.joinToString(" | ")
                    }
                    // Skip unlabelled non-editable layout wrappers / scroll containers unless they have an informative viewId.
                    val cleanLabel = sanitizeLabel(redactor(label))
                    val viewId = n.viewId?.substringAfterLast('/').orEmpty()
                    val shouldEmit = cleanLabel.isNotBlank() || n.editable || (n.clickable && viewId.isNotBlank()) || n.checkable
                    if (shouldEmit) {
                        val rowKey = "${n.bounds.top / 24}|${cleanLabel.lowercase(Locale.ROOT)}"
                        if (n.editable || cleanLabel.isBlank() || seenTextAtRow.add(rowKey)) {
                            collected.add(
                                SemanticElement(
                                    index = collected.size + 1,
                                    role = role,
                                    label = cleanLabel,
                                    contentDesc = n.contentDescription?.takeIf { it.isNotBlank() }?.let(redactor),
                                    resourceId = n.viewId,
                                    bounds = n.bounds,
                                    clickable = n.clickable,
                                    editable = n.editable,
                                    scrollable = n.scrollable,
                                    checkable = n.checkable,
                                    checked = n.checked,
                                    enabled = n.enabled,
                                    focused = n.focused,
                                    moreAfter = n.moreAfter,
                                    moreBefore = n.moreBefore,
                                    horizontal = n.horizontal,
                                    password = n.password,
                                    node = n,
                                ),
                            )
                        }
                    }
                } else if (!own.isNullOrBlank()) {
                    val cleanLabel = sanitizeLabel(redactor(own))
                    val rowKey = "${n.bounds.top / 24}|${cleanLabel.lowercase(Locale.ROOT)}"
                    if (cleanLabel.isNotBlank() && seenTextAtRow.add(rowKey)) {
                        collected.add(
                            SemanticElement(
                                index = collected.size + 1,
                                role = role,
                                label = cleanLabel,
                                contentDesc = n.contentDescription?.takeIf { it.isNotBlank() }?.let(redactor),
                                resourceId = n.viewId,
                                bounds = n.bounds,
                                enabled = n.enabled,
                                password = n.password,
                                node = n,
                            ),
                        )
                    }
                }
            }
            for (c in n.children) walk(c)
        }

        for (r in selection.roots) walk(r)

        // Sort top-to-bottom, left-to-right so viewport reading order matches what the user sees.
        val ordered = collected.sortedWith(compareBy({ it.bounds.top / 16 }, { it.bounds.left }))
            .mapIndexed { idx, el -> el.copy(index = idx + 1) }

        val sb = StringBuilder()
        val header = buildString {
            append("app=").append(selection.capturedPackage ?: "null")
            append(" (").append(snapshot.displayWidth).append('x').append(snapshot.displayHeight)
            if (snapshot.keyboardVisible) append(",kb=open")
            if (hasScrollMore) append(",more-below")
            append(") | nodes raw=").append(totalRaw)
            append(" vis=").append(visibleCount)
            append(" sem=").append(ordered.size)
        }
        sb.append(header)

        val emitted = ArrayList<SemanticElement>(ordered.size.coerceAtMost(maxElements))
        var charTruncated = false
        for (el in ordered) {
            if (emitted.size >= maxElements) break
            val line = el.formatLine()
            val projected = sb.length + 1 + line.length
            // Reserve space for omission footer so we NEVER truncate a line in the middle.
            if (projected > maxChars - 64 && emitted.isNotEmpty()) {
                charTruncated = true
                break
            }
            sb.append('\n').append(line)
            emitted.add(el)
        }
        val omitted = ordered.size - emitted.size
        val truncated = snapshot.truncated || omitted > 0 || charTruncated
        if (omitted > 0) {
            sb.append("\n... (").append(omitted).append(" more semantic elements omitted")
            if (hasScrollMore) sb.append("; scrollable")
            sb.append(')')
        } else if (snapshot.truncated) {
            sb.append("\n... (raw tree hit read limit; scroll or inspect target)")
        }

        return SemanticScreenSummary(
            expectedPackage = expectedPackage,
            actualForegroundPackage = actualForegroundPackage,
            capturedPackage = selection.capturedPackage,
            backend = backend,
            windowMatchStatus = selection.status,
            totalCapturedNodes = totalRaw,
            visibleNodes = visibleCount,
            semanticNodes = ordered.size,
            returnedNodes = emitted.size,
            truncated = truncated,
            hasScrollMore = hasScrollMore,
            keyboardVisible = snapshot.keyboardVisible,
            elements = emitted,
            formattedText = sb.toString(),
        )
    }

    /**
     * Resolves a semantic target node across [roots], checking `resource_id`, `content_desc`,
     * `text`, and `index` — and returning the closest clickable ancestor if the matched label
     * sits inside a non-clickable child view (common in Settings rows and Compose cards).
     */
    fun findSemanticNode(
        roots: List<UiNode>,
        targetText: String? = null,
        contentDesc: String? = null,
        resourceId: String? = null,
        index: Int? = null,
    ): UiNode? {
        data class IndexedNode(val node: UiNode, val clickableParent: UiNode?)
        val all = ArrayList<IndexedNode>(128)
        fun collect(n: UiNode, parentClickable: UiNode?) {
            val nextParent = if (n.clickable && n.enabled) n else parentClickable
            if (n.visibleToUser && n.enabled && !n.covered) {
                all.add(IndexedNode(n, if (n.clickable) n else parentClickable))
            }
            for (c in n.children) collect(c, nextParent)
        }
        for (r in roots) collect(r, null)

        fun pick(match: IndexedNode?): UiNode? = match?.let { it.clickableParent ?: it.node }

        if (!resourceId.isNullOrBlank()) {
            val needle = resourceId.trim()
            pick(all.firstOrNull { it.node.viewId == needle || it.node.viewId?.endsWith("/$needle") == true || it.node.viewId?.endsWith(needle) == true })
                ?.let { return it }
        }
        if (!contentDesc.isNullOrBlank()) {
            val needle = contentDesc.trim().lowercase(Locale.ROOT)
            pick(all.firstOrNull { it.node.contentDescription?.trim()?.lowercase(Locale.ROOT) == needle })?.let { return it }
            pick(all.firstOrNull { it.node.contentDescription?.lowercase(Locale.ROOT)?.contains(needle) == true })?.let { return it }
        }
        if (!targetText.isNullOrBlank()) {
            val needle = targetText.trim().lowercase(Locale.ROOT)
            val nonEditable = all.filter { !it.node.editable }
            // Prefer non-editable exact/clickable result rows so typing "Battery" in a search bar
            // never causes a follow-up click("Battery") to hit the search input itself!
            pick(nonEditable.firstOrNull { it.clickableParent != null && it.node.text?.trim()?.lowercase(Locale.ROOT) == needle })?.let { return it }
            pick(nonEditable.firstOrNull { it.node.text?.trim()?.lowercase(Locale.ROOT) == needle })?.let { return it }
            pick(nonEditable.firstOrNull { it.node.contentDescription?.trim()?.lowercase(Locale.ROOT) == needle })?.let { return it }
            pick(nonEditable.firstOrNull { it.clickableParent != null && it.node.text?.lowercase(Locale.ROOT)?.contains(needle) == true })?.let { return it }
            pick(nonEditable.firstOrNull { it.node.text?.lowercase(Locale.ROOT)?.contains(needle) == true })?.let { return it }
            pick(nonEditable.firstOrNull { it.node.contentDescription?.lowercase(Locale.ROOT)?.contains(needle) == true })?.let { return it }
            // Only fall back to editable nodes if nothing else matched.
            pick(all.firstOrNull { it.node.text?.trim()?.lowercase(Locale.ROOT) == needle })?.let { return it }
            pick(all.firstOrNull { it.node.text?.lowercase(Locale.ROOT)?.contains(needle) == true })?.let { return it }
        }
        if (index != null) {
            val actionable = all.mapNotNull { it.node.takeIf { n -> n.isActionable } }
            if (index in actionable.indices) return actionable[index]
        }
        return null
    }

    /**
     * Parses a Shizuku UIAutomator XML dump into a structured [SemanticScreenSummary]
     * preserving bounds, resource-id, clickable/editable/scrollable flags, text, and content-desc.
     */
    fun parseUiAutomatorXml(
        xml: String,
        expectedPackage: String? = null,
        displayWidth: Int = 1080,
        displayHeight: Int = 2400,
        maxElements: Int = 80,
        maxChars: Int = 1_800,
        redactor: (String) -> String = { it },
    ): SemanticScreenSummary {
        val nodeTagRegex = Regex("""<node\s+([^>]+?)/?>""")
        val attrRegex = Regex("""([a-zA-Z0-9_-]+)="([^"]*)"""")
        val boundsRegex = Regex("""\[(\d+),(\d+)]\[(\d+),(\d+)]""")

        var total = 0
        var visible = 0
        var hasScrollMore = false
        var detectedPkg: String? = null
        val elements = ArrayList<SemanticElement>(64)
        val seenRow = HashSet<String>()

        for (match in nodeTagRegex.findAll(xml)) {
            total++
            val attrs = HashMap<String, String>()
            for (am in attrRegex.findAll(match.groupValues[1])) {
                attrs[am.groupValues[1]] = ShizukuExecutor.unescapeXml(am.groupValues[2])
            }
            val pkg = attrs["package"]
            if (pkg == "com.android.systemui" && !expectedPackage.equals("com.android.systemui")) continue
            if (detectedPkg == null && !pkg.isNullOrBlank()) detectedPkg = pkg
            if (!expectedPackage.isNullOrBlank() && pkg != null && pkg != expectedPackage) continue

            val bMatch = attrs["bounds"]?.let { boundsRegex.find(it) } ?: continue
            val b = Bounds(
                bMatch.groupValues[1].toInt(),
                bMatch.groupValues[2].toInt(),
                bMatch.groupValues[3].toInt(),
                bMatch.groupValues[4].toInt(),
            )
            if (b.isEmpty || b.right <= 0 || b.bottom <= 0 || b.left >= displayWidth || b.top >= displayHeight) continue
            visible++

            val text = attrs["text"]?.trim().orEmpty()
            val desc = attrs["content-desc"]?.trim().orEmpty()
            val resId = attrs["resource-id"]?.takeIf { it.isNotBlank() }
            val clickable = attrs["clickable"] == "true"
            val editable = attrs["class"]?.contains("EditText", true) == true
            val scrollable = attrs["scrollable"] == "true"
            val checkable = attrs["checkable"] == "true"
            val checked = attrs["checked"] == "true"
            val enabled = attrs["enabled"] != "false"
            val focused = attrs["focused"] == "true"
            val password = attrs["password"] == "true"
            if (scrollable) hasScrollMore = true

            val rawLabel = text.ifBlank { desc }
            if (rawLabel.isBlank() && !editable && !(clickable && resId != null)) continue
            val cleanLabel = sanitizeLabel(redactor(rawLabel))
            val key = "${b.top / 24}|${cleanLabel.lowercase(Locale.ROOT)}"
            if (!editable && cleanLabel.isNotBlank() && !seenRow.add(key)) continue

            val cls = attrs["class"]?.substringAfterLast('.') ?: "View"
            val shortRole = when {
                editable -> "Input"
                cls.contains("Button", true) -> "Button"
                cls.contains("CheckBox", true) || cls.contains("Switch", true) -> "Toggle"
                else -> "Text"
            }
            elements.add(
                SemanticElement(
                    index = elements.size + 1,
                    role = shortRole,
                    label = cleanLabel,
                    contentDesc = desc.takeIf { it.isNotBlank() }?.let(redactor),
                    resourceId = resId,
                    bounds = b,
                    clickable = clickable,
                    editable = editable,
                    scrollable = scrollable,
                    checkable = checkable,
                    checked = checked,
                    enabled = enabled,
                    focused = focused,
                    moreAfter = scrollable,
                    password = password,
                    node = null,
                ),
            )
        }

        val ordered = elements.sortedWith(compareBy({ it.bounds.top / 16 }, { it.bounds.left }))
            .mapIndexed { i, e -> e.copy(index = i + 1) }

        val sb = StringBuilder()
        sb.append("app=").append(detectedPkg ?: "null")
            .append(" (src=shizuku, ").append(displayWidth).append('x').append(displayHeight)
            .append(") | nodes raw=").append(total).append(" vis=").append(visible).append(" sem=").append(ordered.size)

        val emitted = ArrayList<SemanticElement>()
        var charTruncated = false
        for (el in ordered) {
            if (emitted.size >= maxElements) break
            val line = el.formatLine()
            if (sb.length + 1 + line.length > maxChars - 64 && emitted.isNotEmpty()) {
                charTruncated = true
                break
            }
            sb.append('\n').append(line)
            emitted.add(el)
        }
        val omitted = ordered.size - emitted.size
        if (omitted > 0) sb.append("\n... (").append(omitted).append(" more semantic elements omitted)")

        val status = when {
            expectedPackage != null && detectedPkg == expectedPackage -> WindowMatchStatus.EXACT_TARGET
            expectedPackage != null && detectedPkg != null -> WindowMatchStatus.MISMATCH
            ordered.isNotEmpty() -> WindowMatchStatus.FALLBACK_APP
            else -> WindowMatchStatus.EMPTY
        }
        return SemanticScreenSummary(
            expectedPackage = expectedPackage,
            actualForegroundPackage = detectedPkg,
            capturedPackage = detectedPkg,
            backend = ExecutionBackend.SHIZUKU,
            windowMatchStatus = status,
            totalCapturedNodes = total,
            visibleNodes = visible,
            semanticNodes = ordered.size,
            returnedNodes = emitted.size,
            truncated = omitted > 0 || charTruncated,
            hasScrollMore = hasScrollMore,
            keyboardVisible = false,
            elements = emitted,
            formattedText = sb.toString(),
        )
    }

    private fun shortRole(n: UiNode): String {
        val cls = n.className?.substringAfterLast('.').orEmpty()
        return when {
            n.password -> "Password"
            n.editable -> "Input"
            n.checkable -> "Toggle"
            cls.contains("Button", true) -> "Button"
            n.clickable && cls.contains("Image", true) -> "IconBtn"
            n.clickable -> "Button"
            n.scrollable -> "List"
            else -> "Text"
        }
    }

    private fun sanitizeLabel(raw: String): String {
        val norm = raw.replace(Regex("""\s+"""), " ").trim()
        return if (norm.length <= MAX_LABEL_CHARS) norm else norm.take(MAX_LABEL_CHARS - 1) + "…"
    }

    private fun countAllNodes(roots: List<UiNode>): Int {
        var count = 0
        val stack = ArrayDeque<UiNode>()
        roots.forEach(stack::addLast)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            count++
            n.children.forEach(stack::addLast)
        }
        return count
    }
}
