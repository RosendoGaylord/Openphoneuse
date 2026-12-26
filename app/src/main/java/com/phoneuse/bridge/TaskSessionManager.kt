package com.phoneuse.bridge

import java.util.UUID

data class TaskSession(
    val sessionId: String,
    val label: String,
    val userAuthorized: Boolean,
    val maxSteps: Int = 12,
    val maxRetriesPerStep: Int = 2,
    val commandTimeoutMs: Long = BridgeConstants.DEFAULT_ACTION_TIMEOUT_MS,
    val startedAtMs: Long = System.currentTimeMillis(),
    val stepsExecuted: Int = 0,
    val cancelled: Boolean = false,
    val completed: Boolean = false,
    val failed: Boolean = false,
    val failureReason: String? = null,
    val lastActionSignature: String? = null,
    val consecutiveIdenticalActions: Int = 0,
    val partiallyCompleted: Boolean = false,
) {
    val isActive: Boolean get() = userAuthorized && !cancelled && !completed && !failed && !partiallyCompleted
}

sealed interface AdmissionResult {
    data class Accepted(val session: TaskSession) : AdmissionResult
    data class Rejected(val errorCode: String, val reason: String, val status: String = BridgeResult.STATUS_DENIED) : AdmissionResult
}

/**
 * Manages active bridge task sessions with task correlation, duplicate detection,
 * step caps, retry budgets, timeouts, cancellation, and loop prevention.
 */
class TaskSessionManager(
    private val maxLoopRepeats: Int = 3,
    private val seenIdLimit: Int = 128,
) {
    private val lock = Any()
    private var active: TaskSession? = null
    private val seenTaskIds = LinkedHashSet<String>()
    private val seenFingerprints = LinkedHashSet<String>()

    fun current(): TaskSession? = synchronized(lock) { active }

    fun startSession(
        label: String,
        userAuthorized: Boolean,
        maxSteps: Int = 12,
        maxRetriesPerStep: Int = 2,
        commandTimeoutMs: Long = BridgeConstants.DEFAULT_ACTION_TIMEOUT_MS,
        sessionId: String = "sess_${UUID.randomUUID().toString().take(8)}",
    ): TaskSession {
        val session = TaskSession(
            sessionId = sessionId,
            label = label.take(120),
            userAuthorized = userAuthorized,
            maxSteps = maxSteps.coerceIn(1, 50),
            maxRetriesPerStep = maxRetriesPerStep.coerceIn(0, 4),
            commandTimeoutMs = commandTimeoutMs.coerceIn(1_000L, 60_000L),
        )
        synchronized(lock) {
            active = session
            seenTaskIds.clear()
            seenFingerprints.clear()
        }
        BridgeEventLog.info("TaskSessionManager", "Started session '$sessionId' ($label), authorized=$userAuthorized")
        return session
    }

    fun admitCommand(
        command: BridgeCommand,
        screenHash: Int? = null,
        allowIntentionalRepeat: Boolean = false,
    ): AdmissionResult = synchronized(lock) {
        val session = active
            ?: return AdmissionResult.Rejected("NO_ACTIVE_SESSION", "No active task session")
        if (!session.userAuthorized) {
            return AdmissionResult.Rejected("UNAUTHORIZED_SESSION", "Session is not authorized by user")
        }
        if (session.cancelled) {
            return AdmissionResult.Rejected("SESSION_CANCELLED", "Session has been cancelled", BridgeResult.STATUS_CANCELLED)
        }
        if (session.failed) {
            return AdmissionResult.Rejected("SESSION_FAILED", "Session has already failed: ${session.failureReason ?: "unknown"}", BridgeResult.STATUS_ERROR)
        }
        if (session.completed || session.partiallyCompleted) {
            return AdmissionResult.Rejected("SESSION_COMPLETED", "Session is already completed")
        }
        if (command.sessionId != null && command.sessionId != session.sessionId) {
            return AdmissionResult.Rejected("SESSION_MISMATCH", "session_id mismatch")
        }
        if (session.stepsExecuted >= session.maxSteps && command.parsedAction?.isTerminal != true) {
            return AdmissionResult.Rejected("STEP_LIMIT_REACHED", "Max steps (${session.maxSteps}) reached")
        }
        if (command.taskId in seenTaskIds) {
            return AdmissionResult.Rejected("DUPLICATE_TASK_ID", "Duplicate task_id '${command.taskId}' rejected")
        }

        val fp = BridgeSchemaValidator.fingerprint(command)
        val loopSignature = if (screenHash != null && screenHash != 0) "$fp|screen=$screenHash" else fp
        val identicalCount = if (session.lastActionSignature == loopSignature) {
            session.consecutiveIdenticalActions + 1
        } else {
            1
        }
        if (!allowIntentionalRepeat && identicalCount >= maxLoopRepeats) {
            return AdmissionResult.Rejected(
                "LOOP_DETECTED",
                "Repeated identical action on unchanged screen ($identicalCount times); stopped to prevent loop",
            )
        }

        val updated = session.copy(
            stepsExecuted = session.stepsExecuted + 1,
            lastActionSignature = loopSignature,
            consecutiveIdenticalActions = identicalCount,
        )
        active = updated
        seenTaskIds.add(command.taskId)
        seenFingerprints.add(fp)
        while (seenTaskIds.size > seenIdLimit) {
            seenTaskIds.iterator().let { it.next(); it.remove() }
        }
        while (seenFingerprints.size > seenIdLimit) {
            seenFingerprints.iterator().let { it.next(); it.remove() }
        }
        AdmissionResult.Accepted(updated)
    }

    fun cancelActive(reason: String = "Cancelled"): TaskSession? = synchronized(lock) {
        val current = active ?: return null
        val cancelled = current.copy(cancelled = true)
        active = cancelled
        BridgeEventLog.warn("TaskSessionManager", "Session '${current.sessionId}' cancelled: $reason")
        cancelled
    }

    fun failActive(reason: String = "Failed"): TaskSession? = synchronized(lock) {
        val current = active ?: return null
        val failed = current.copy(failed = true, failureReason = reason)
        active = failed
        BridgeEventLog.warn("TaskSessionManager", "Session '${current.sessionId}' FAILED (${current.stepsExecuted} steps): $reason")
        failed
    }

    fun partialActive(reason: String): TaskSession? = synchronized(lock) {
        val current = active ?: return null
        val partial = current.copy(partiallyCompleted = true, failureReason = reason)
        active = partial
        BridgeEventLog.info("TaskSessionManager", "Session '${current.sessionId}' PARTIALLY_COMPLETED (${current.stepsExecuted} steps): $reason")
        partial
    }

    fun completeActive(): TaskSession? = synchronized(lock) {
        val current = active ?: return null
        if (current.failed || current.cancelled || current.partiallyCompleted) return current
        val done = current.copy(completed = true)
        active = done
        BridgeEventLog.info("TaskSessionManager", "Session '${current.sessionId}' completed (${current.stepsExecuted} steps)")
        done
    }

    fun isDuplicate(taskId: String): Boolean = synchronized(lock) { taskId in seenTaskIds }
}
