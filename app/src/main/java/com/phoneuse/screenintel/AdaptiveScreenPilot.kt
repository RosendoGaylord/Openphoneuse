package com.phoneuse.screenintel

import com.phoneuse.app.AppGraph
import com.phoneuse.app.Source
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.vision.OnDeviceVisionTools
import kotlinx.coroutines.delay

enum class ExecutionTier(val wire: String) {
    TREE("tier1_accessibility_tree"),
    OCR("tier2_mlkit_ocr"),
    VISION_AGENT("tier3_vision_agent_loop"),
}

sealed interface SelectionOutcome {
    data class Selected(val match: CrossScriptMatcher.MatchScore) : SelectionOutcome
    data class Ambiguous(val top: CrossScriptMatcher.MatchScore, val runnerUp: CrossScriptMatcher.MatchScore) : SelectionOutcome
    data object NotFound : SelectionOutcome
}

data class SmartTapResult(
    val ok: Boolean,
    val verified: Boolean,
    val tier: ExecutionTier,
    val targetLabel: String = "",
    val detail: String = "",
    val escalatedToAgent: Boolean = false,
)

data class SmartInspectResult(
    val ok: Boolean,
    val packageName: String,
    val treeText: String,
    val ocrFallbackUsed: Boolean,
    val ocrText: String = "",
    val labeledControls: Int = 0,
)

/**
 * 3-Tier Adaptive Hybrid Execution Engine combining:
 * - **Tier 1 (DeepX speed):** Deterministic Accessibility UI-tree + [CrossScriptMatcher] + strict tie check (~50-200ms, 0 screenshots)
 * - **Tier 2 (DeepX vision):** On-device ML Kit OCR line bounding boxes scaled to display pixels (~350-700ms, 0 cloud LLM)
 * - **Tier 3 (Luimas intelligence):** Full Accessibility Screenshot + [AgentLoop] visual reasoning handoff
 *
 * Every tap verifies post-action state (did the UI tree actually change?), eliminating silent blind misses.
 */
object AdaptiveScreenPilot {
    const val DEFAULT_MIN_SCORE = 0.78f
    const val DEFAULT_MIN_MARGIN = 0.08f
    const val SPARSE_TREE_THRESHOLD = 8

    /** Pure-JVM strict candidate selector rejecting ambiguous ties instead of blind-clicking. */
    fun selectConfidentCandidate(
        query: String,
        candidates: List<Pair<String, String>>,
        minScore: Float = DEFAULT_MIN_SCORE,
        minMargin: Float = DEFAULT_MIN_MARGIN,
    ): SelectionOutcome {
        val ranked = CrossScriptMatcher.rankCandidates(query, candidates, minScore = minScore)
        val top = ranked.firstOrNull() ?: return SelectionOutcome.NotFound
        val second = ranked.getOrNull(1)
        if (second != null && (top.score - second.score) < minMargin) {
            return SelectionOutcome.Ambiguous(top, second)
        }
        return SelectionOutcome.Selected(top)
    }

    fun shouldRunOcrFallback(labeledControlCount: Int): Boolean = labeledControlCount < SPARSE_TREE_THRESHOLD

    suspend fun smartInspectScreen(forceOcr: Boolean = false): SmartInspectResult {
        val svc = PhoneUseAccessibilityService.instance
            ?: return SmartInspectResult(false, "", "Accessibility service is off.", false, labeledControls = 0)
        val snap = svc.controller.snapshot()
        val compressed = TreeCompressor.compress(snap, maxElements = 140)
        val labeledCount = compressed.fullLabels.values.count { it.isNotBlank() }
        val useOcr = forceOcr || shouldRunOcrFallback(labeledCount)
        val ocrText = if (useOcr) {
            OnDeviceVisionTools.extractScreenText("auto").getOrDefault("").take(2_500)
        } else {
            ""
        }
        val pkg = compressed.packageName.orEmpty()
        com.phoneuse.vision.LiveScreenMemoryEngine.record(
            packageName = pkg,
            textSnippet = if (ocrText.isNotBlank()) compressed.text.take(600) + "\n" + ocrText.take(600) else compressed.text,
            ocrUsed = useOcr && ocrText.isNotBlank(),
        )
        return SmartInspectResult(
            ok = true,
            packageName = pkg,
            treeText = compressed.text.take(3_500),
            ocrFallbackUsed = useOcr && ocrText.isNotBlank(),
            ocrText = ocrText,
            labeledControls = labeledCount,
        )
    }

    /**
     * Executes Tier 1 (Tree) -> Tier 2 (ML Kit OCR) -> optional Tier 3 (Vision AgentLoop escalation).
     * Verifies UI change after tapping.
     */
    suspend fun smartTap(
        label: String,
        escalateGoalIfFailed: String? = null,
    ): SmartTapResult {
        val wanted = label.trim()
        if (wanted.isEmpty()) {
            return SmartTapResult(false, false, ExecutionTier.TREE, detail = "Missing target label.")
        }
        val svc = PhoneUseAccessibilityService.instance
            ?: return SmartTapResult(false, false, ExecutionTier.TREE, detail = "Accessibility service is off.")

        // ---- TIER 1: Fast Accessibility UI Tree ----
        val beforeSnap = svc.controller.snapshot()
        val beforeCompressed = TreeCompressor.compress(beforeSnap, maxElements = 220)
        val beforeHash = TreeCompressor.stabilityHash(beforeSnap)
        val pkg = beforeCompressed.packageName.orEmpty()
        val effective = MistakeRuleEngine.redirectQuery(pkg, wanted) ?: wanted
        val treeCandidates = beforeCompressed.fullLabels.entries.map { (idx, lbl) -> idx.toString() to lbl }

        var tier1Note = "not found in UI tree"
        when (val outcome = selectConfidentCandidate(effective, treeCandidates)) {
            is SelectionOutcome.Selected -> {
                val idx = outcome.match.id.toIntOrNull()
                val node = idx?.let { beforeCompressed.elements[it] }
                if (idx != null && node != null) {
                    val (x, y) = beforeCompressed.tapPoint(idx)
                    val clicked = svc.controller.click(node) || svc.controller.tap(x, y)
                    if (clicked) {
                        delay(320L)
                        val afterHash = TreeCompressor.stabilityHash(svc.controller.snapshot())
                        val changed = afterHash != beforeHash
                        if (changed) {
                            return SmartTapResult(
                                ok = true,
                                verified = true,
                                tier = ExecutionTier.TREE,
                                targetLabel = outcome.match.label,
                                detail = "Tapped '${outcome.match.label}' via Tier 1 UI tree (verified screen changed).",
                            )
                        }
                        tier1Note = "clicked '${outcome.match.label}' but screen did not change"
                    } else {
                        tier1Note = "Accessibility click rejected on '${outcome.match.label}'"
                    }
                }
            }
            is SelectionOutcome.Ambiguous -> {
                tier1Note = "ambiguous tie between '${outcome.top.label}' and '${outcome.runnerUp.label}'"
            }
            SelectionOutcome.NotFound -> Unit
        }

        // ---- TIER 2: On-Device ML Kit OCR Bounding Boxes ----
        var tier2Note = "OCR unavailable"
        val ocrTargets = OnDeviceVisionTools.findScreenOcrTargets("auto").getOrNull()
        if (!ocrTargets.isNullOrEmpty()) {
            val ocrCandidates = ocrTargets.mapIndexed { i, t -> i.toString() to t.text }
            when (val ocrOutcome = selectConfidentCandidate(effective, ocrCandidates, minScore = 0.72f)) {
                is SelectionOutcome.Selected -> {
                    val target = ocrOutcome.match.id.toIntOrNull()?.let { ocrTargets.getOrNull(it) }
                    if (target != null) {
                        val tapped = svc.controller.tap(target.centerX, target.centerY)
                        if (tapped) {
                            delay(350L)
                            val afterHash = TreeCompressor.stabilityHash(svc.controller.snapshot())
                            val changed = afterHash != beforeHash
                            if (changed) {
                                return SmartTapResult(
                                    ok = true,
                                    verified = true,
                                    tier = ExecutionTier.OCR,
                                    targetLabel = target.text,
                                    detail = "Tapped '${target.text}' via Tier 2 ML Kit OCR (verified screen changed).",
                                )
                            }
                            tier2Note = "OCR tapped '${target.text}' but screen did not change"
                        } else {
                            tier2Note = "OCR coordinate tap failed on '${target.text}'"
                        }
                    }
                }
                is SelectionOutcome.Ambiguous -> {
                    tier2Note = "OCR ambiguous tie between '${ocrOutcome.top.label}' and '${ocrOutcome.runnerUp.label}'"
                }
                SelectionOutcome.NotFound -> {
                    tier2Note = "not found in OCR text (${ocrTargets.size} lines scanned)"
                }
            }
        }

        // ---- TIER 3: Full Screenshot Vision AgentLoop Handoff ----
        val goal = escalateGoalIfFailed?.trim().orEmpty()
        if (goal.isNotEmpty()) {
            val contextPrompt = "$goal (Note: fast Tier 1 failed: $tier1Note; Tier 2 OCR failed: $tier2Note. Use screenshot vision to complete carefully.)"
            val started = runCatching {
                AppGraph.runner.send(conversationId = null, text = contextPrompt, source = Source.ASSIST)
            }.getOrDefault(false)
            return SmartTapResult(
                ok = started,
                verified = false,
                tier = ExecutionTier.VISION_AGENT,
                detail = if (started) {
                    "Escalated to Tier 3 Vision AgentLoop (Tier 1: $tier1Note; Tier 2: $tier2Note)."
                } else {
                    "Could not escalate to AgentLoop (busy). Tier 1: $tier1Note; Tier 2: $tier2Note."
                },
                escalatedToAgent = started,
            )
        }

        return SmartTapResult(
            ok = false,
            verified = false,
            tier = ExecutionTier.OCR,
            detail = "Not completed safely (Tier 1: $tier1Note; Tier 2: $tier2Note). Escalate with run_agent_task to use full screenshot vision.",
        )
    }
}
