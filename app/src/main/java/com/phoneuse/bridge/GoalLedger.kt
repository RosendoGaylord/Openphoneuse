package com.phoneuse.bridge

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
        verifiedCount > 0 && (failedCount > 0 || unresolvedCount > 0 || aiRequestedFailure) -> AutonomousLoopState.PARTIALLY_COMPLETED
        aiRequestedFailure -> AutonomousLoopState.FAILED
        items.isEmpty() -> AutonomousLoopState.COMPLETED
        else -> AutonomousLoopState.FAILED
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
                    is SubIntent.SimpleControl -> out.add(LedgerSubgoal("sg_${i + 1}", intent.action.wireName, intent.label))
                    is SubIntent.Unresolved -> out.add(LedgerSubgoal("sg_${i + 1}", "unresolved_${i + 1}", intent.rawText, SubgoalStatus.UNRESOLVED))
                }
            }
            if (speakRequested && plan.intents.any { it is SubIntent.DeviceInfoQuery || it is SubIntent.Calculate }) {
                out.add(LedgerSubgoal("sg_speak", "speak", "Deliver requested answer via TTS"))
            }
            return GoalLedger(out)
        }
    }
}
