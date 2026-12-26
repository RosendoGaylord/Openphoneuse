package com.phoneuse.bridge

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.Locale

enum class SubgoalStatus {
    PENDING,
    IN_PROGRESS,
    VERIFIED,
    FAILED,
    UNRESOLVED,
    CANCELLED,
}

data class LedgerSubgoal(
    val id: String,
    val kind: String,
    val description: String,
    val status: SubgoalStatus = SubgoalStatus.PENDING,
    val evidence: String = "",
    val source: String = "",
    val scrollDirection: String? = null,
    val scrollRequested: Int = 0,
    val scrollVerified: Int = 0,
    val scrollSlow: Boolean = false,
)

/**
 * Provider-independent goal verification ledger (Phase 3.3).
 *
 * Ensures an AI `task_complete` response is treated as a completion *request*, never proof.
 * Tracks every required subgoal independently so:
 * - "Open Battery settings and tell me my battery percentage" requires Battery page reached,
 *   battery percentage retrieved, and speech delivered — returning `PARTIALLY_COMPLETED` if
 *   only retrieval + speech succeed.
 * - Pre-existing verified Calculator state can satisfy a goal without needless clearing.
 * - Completed local subgoals are never needlessly repeated when AI finishes remaining work.
 */
class GoalLedger(initialSubgoals: List<LedgerSubgoal> = emptyList()) {
    private val items = ArrayList<LedgerSubgoal>(initialSubgoals)

    fun snapshot(): List<LedgerSubgoal> = items.toList()

    fun isEmpty(): Boolean = items.isEmpty()

    fun markStatus(id: String, status: SubgoalStatus, evidence: String = "", source: String = "") {
        val idx = items.indexOfFirst { it.id == id }
        if (idx >= 0) {
            val cur = items[idx]
            items[idx] = cur.copy(
                status = status,
                evidence = evidence.ifBlank { cur.evidence },
                source = source.ifBlank { cur.source },
            )
        }
    }

    fun markKindVerified(kind: String, evidence: String, source: String) {
        val idx = items.indexOfFirst { it.kind == kind && it.status != SubgoalStatus.VERIFIED }
        if (idx >= 0) {
            items[idx] = items[idx].copy(status = SubgoalStatus.VERIFIED, evidence = evidence, source = source)
        }
    }

    fun markKindFailed(kind: String, evidence: String, source: String = "") {
        val idx = items.indexOfFirst { it.kind == kind && it.status != SubgoalStatus.VERIFIED }
        if (idx >= 0) {
            items[idx] = items[idx].copy(status = SubgoalStatus.FAILED, evidence = evidence, source = source)
        }
    }

    fun upsertVerified(id: String, kind: String, description: String, evidence: String, source: String) {
        val idx = items.indexOfFirst { it.id == id || it.kind == kind }
        if (idx >= 0) {
            items[idx] = items[idx].copy(status = SubgoalStatus.VERIFIED, evidence = evidence, source = source)
        } else {
            items.add(LedgerSubgoal(id, kind, description, SubgoalStatus.VERIFIED, evidence, source))
        }
    }

    val verifiedCount: Int get() = items.count { it.status == SubgoalStatus.VERIFIED }
    val failedCount: Int get() = items.count { it.status == SubgoalStatus.FAILED }
    val unresolvedCount: Int get() = items.count { it.status == SubgoalStatus.PENDING || it.status == SubgoalStatus.IN_PROGRESS || it.status == SubgoalStatus.UNRESOLVED }
    val cancelledCount: Int get() = items.count { it.status == SubgoalStatus.CANCELLED }

    fun unverifiedSubgoals(): List<LedgerSubgoal> = items.filter { it.status != SubgoalStatus.VERIFIED }

    /** Returns `true` ONLY when every tracked required subgoal is VERIFIED (or no ledger items exist). */
    fun canAcceptTaskComplete(): Boolean = items.isEmpty() || items.all { it.status == SubgoalStatus.VERIFIED }

    fun resolveTerminalState(aiRequestedFailure: Boolean): AutonomousLoopState = when {
        cancelledCount > 0 && verifiedCount == 0 -> AutonomousLoopState.CANCELLED
        items.isNotEmpty() && items.all { it.status == SubgoalStatus.VERIFIED } && !aiRequestedFailure -> AutonomousLoopState.COMPLETED
        (verifiedCount > 0 || items.any { it.scrollVerified > 0 }) && (failedCount > 0 || unresolvedCount > 0 || aiRequestedFailure) -> AutonomousLoopState.PARTIALLY_COMPLETED
        aiRequestedFailure -> AutonomousLoopState.FAILED
        items.isEmpty() -> AutonomousLoopState.COMPLETED
        else -> AutonomousLoopState.FAILED
    }

    /** Apply each actual action result once, including verified children of a batch. */
    fun recordAction(action: BridgeAction, cmd: BridgeCommand, result: BridgeResult, verification: VerificationOutcome) {
        if (isEmpty()) return
        fun param(key: String) = (cmd.parameters[key] as? JsonPrimitive)?.contentOrNull
        fun data(key: String) = (result.data?.get(key) as? JsonPrimitive)?.contentOrNull
        val ok = result.status == BridgeResult.STATUS_SUCCESS && result.verified == true &&
            verification.verdict == VerificationVerdict.VERIFIED
        val src = data("backend_detail") ?: result.executorUsed.orEmpty()
        fun mark(kind: String) {
            if (ok) markKindVerified(kind, result.result, src) else markKindFailed(kind, result.result, src)
        }

        when (action) {
            BridgeAction.OPEN_SETTINGS -> mark("open_settings:${param("destination").orEmpty().lowercase(Locale.ROOT)}")
            BridgeAction.OPEN_APP -> {
                val pkg = param("package").orEmpty()
                mark("open_app:$pkg")
                // "Open Settings" can be executed by either standard app launch or root intent.
                // A package launch never proves a particular nested Settings destination.
                if (pkg == BridgeConstants.SETTINGS_PACKAGE) mark("open_settings:root")
            }
            BridgeAction.GET_BATTERY_INFO, BridgeAction.GET_MEMORY_INFO,
            BridgeAction.GET_STORAGE_INFO, BridgeAction.GET_DEVICE_INFO,
            BridgeAction.GET_NETWORK_INFO, BridgeAction.SEARCH_WEB -> mark(action.wireName)
            BridgeAction.ENTER_KEYPAD_SEQUENCE -> {
                val norm = KeypadPlanner.normalizeExpression(param("expression").orEmpty())
                items.firstOrNull {
                    it.kind.startsWith("calculate:") &&
                        KeypadPlanner.normalizeExpression(it.kind.removePrefix("calculate:")) == norm
                }?.let { item ->
                    if (ok || item.status != SubgoalStatus.VERIFIED) {
                        markStatus(item.id, if (ok) SubgoalStatus.VERIFIED else SubgoalStatus.FAILED, result.result, src)
                    }
                }
            }
            BridgeAction.SPEAK -> {
                // A queued utterance is not delivery. STARTED is the strongest current TTS evidence.
                if (ok && data("tts_delivery") == TtsDeliveryState.STARTED.name) mark("speak")
            }
            BridgeAction.SCROLL -> {
                val direction = data("direction") ?: param("direction")
                val slow = (data("slow") ?: param("slow")) == "true"
                val count = data("verified_count")?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val requested = data("requested_count")?.toIntOrNull()?.coerceIn(1, 10) ?: 0
                var remainingCount = count.coerceAtMost(requested)
                val boundary = data("scroll_status") == ScrollVerificationStatus.BOUNDARY_REACHED.name
                for (idx in items.indices) {
                    val item = items[idx]
                    if (item.kind != "scroll" || item.status == SubgoalStatus.VERIFIED ||
                        item.scrollDirection != direction || (item.scrollSlow && !slow)) continue
                    val increment = remainingCount.coerceAtMost((item.scrollRequested - item.scrollVerified).coerceAtLeast(0))
                    remainingCount -= increment
                    val total = item.scrollVerified + increment
                    items[idx] = item.copy(
                        scrollVerified = total,
                        status = when {
                            total >= item.scrollRequested && item.scrollRequested > 0 -> SubgoalStatus.VERIFIED
                            boundary -> SubgoalStatus.FAILED
                            else -> SubgoalStatus.IN_PROGRESS
                        },
                        evidence = "$total/${item.scrollRequested} verified; ${result.result}", source = src,
                    )
                    if (remainingCount == 0 && !boundary) break
                }
            }
            BridgeAction.READ_SCREEN, BridgeAction.INSPECT_SCREEN -> if (ok) mark("read_screen")
            BridgeAction.GO_BACK, BridgeAction.GO_HOME -> mark(action.wireName)
            else -> Unit
        }
        // A verified capture attached to a navigation result is already a screen read.
        // Avoid demanding a redundant read_screen call after an actual screen preview.
        if (ok && !data("screen_preview").isNullOrBlank() &&
            (data("semantic_nodes")?.toIntOrNull() ?: 0) > 0 &&
            data("window_match") == WindowMatchStatus.EXACT_TARGET.name) {
            markKindVerified("read_screen", "Verified target screen captured", src)
        }
    }

    fun remainingScrollCount(direction: String?, slow: Boolean): Int? {
        val matching = items.filter { it.kind == "scroll" && it.scrollDirection == direction && (!it.scrollSlow || slow) }
        if (matching.isEmpty()) return null
        return matching.filter { it.status != SubgoalStatus.FAILED }
            .sumOf { (it.scrollRequested - it.scrollVerified).coerceAtLeast(0) }
    }

    fun progressHint(): String = items.joinToString("; ") {
        val scroll = if (it.scrollRequested > 0) " ${it.scrollVerified}/${it.scrollRequested}" else ""
        "${it.kind}=${it.status.name}$scroll" +
            if (it.kind == "scroll" && it.status == SubgoalStatus.FAILED) " (boundary reached; do not repeat)" else ""
    }

    fun summaryLine(): String =
        items.joinToString("; ") { "${it.id}:${it.status.name.lowercase()}" }

    companion object {
        fun fromPlan(plan: MultiIntentPlan, speakRequested: Boolean): GoalLedger {
            val out = ArrayList<LedgerSubgoal>()
            plan.intents.forEachIndexed { i, intent ->
                when (intent) {
                    is SubIntent.OpenSettings -> out.add(LedgerSubgoal("sg_${i + 1}", "open_settings:${intent.destination.key}", intent.label))
                    is SubIntent.DeviceInfoQuery -> out.add(LedgerSubgoal("sg_${i + 1}", intent.capability, intent.label))
                    is SubIntent.OpenApp -> out.add(LedgerSubgoal("sg_${i + 1}", "open_app:${intent.resolvedPackage ?: intent.appKey}", intent.label))
                    is SubIntent.Calculate -> out.add(LedgerSubgoal("sg_${i + 1}", "calculate:${intent.expression}", intent.label))
                    is SubIntent.WebSearch -> out.add(LedgerSubgoal("sg_${i + 1}", "search_web", intent.label))
                    is SubIntent.SimpleControl -> {
                        val params = intent.command.parameters
                        out.add(LedgerSubgoal(
                            "sg_${i + 1}", intent.action.wireName, intent.label,
                            scrollDirection = (params["direction"] as? JsonPrimitive)?.contentOrNull,
                            scrollRequested = if (intent.action == BridgeAction.SCROLL)
                                (params["amount"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 1 else 0,
                            scrollSlow = (params["slow"] as? JsonPrimitive)?.contentOrNull == "true",
                        ))
                    }
                    is SubIntent.Unresolved -> out.add(LedgerSubgoal("sg_${i + 1}", "unresolved_${i + 1}", intent.rawText, SubgoalStatus.UNRESOLVED))
                }
            }
            if (speakRequested && plan.intents.any { it is SubIntent.DeviceInfoQuery || it is SubIntent.Calculate || (it is SubIntent.SimpleControl && it.action == BridgeAction.READ_SCREEN) }) {
                out.add(LedgerSubgoal("sg_speak", "speak", "Deliver requested answer via TTS"))
            }
            return GoalLedger(out)
        }
    }
}
