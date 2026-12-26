package com.phoneuse.bridge

import com.phoneuse.screen.ScreenSnapshot

/**
 * Execution backends available to the hybrid bridge runner.
 * Architecture informed by minitap-ai/mobile-use (Apache 2.0) and RikkaApps/Shizuku (Apache 2.0).
 */
enum class ExecutionBackend(val displayName: String) {
    ACCESSIBILITY("Accessibility Service"),
    SHIZUKU("Shizuku (ADB Shell)"),
    VISION_FALLBACK("Vision Fallback"),
    NONE("None"),
}

enum class DiagnosticStatus {
    PASS,
    FAIL,
    BLOCKED,
    NOT_TESTED,
}

enum class DiagnosticTestId(
    val code: String,
    val title: String,
    val requiresInteractiveSend: Boolean = false,
) {
    T01("T01", "Detect ChatGPT foreground activity"),
    T02("T02", "Retrieve Accessibility Node Tree"),
    T03("T03", "Extract visible assistant response text"),
    T04("T04", "Distinguish user vs assistant messages"),
    T05("T05", "Detect response streaming and completion"),
    T06("T06", "Identify and parse LUIMAS_V1 commands"),
    T07("T07", "Locate ChatGPT input field"),
    T08("T08", "Insert text into input field", requiresInteractiveSend = true),
    T09("T09", "Locate and activate Send button", requiresInteractiveSend = true),
    T10("T10", "Detect next assistant response", requiresInteractiveSend = true),
    T11("T11", "Complete bidirectional round trip", requiresInteractiveSend = true),
    T12("T12", "Investigate ChatGPT Voice Mode compatibility"),
}

data class DiagnosticTestResult(
    val id: DiagnosticTestId,
    val status: DiagnosticStatus,
    val summary: String,
    val details: String = "",
    val backend: ExecutionBackend = ExecutionBackend.ACCESSIBILITY,
    val durationMs: Long = 0L,
    val timestampMs: Long = System.currentTimeMillis(),
    val testRunId: String? = null,
)

data class BridgeScreenState(
    val packageName: String?,
    val displayWidth: Int,
    val displayHeight: Int,
    val nodeCount: Int,
    val compressedText: String,
    val structuralHash: Int,
    val snapshot: ScreenSnapshot?,
    val backend: ExecutionBackend,
    val truncated: Boolean = false,
    val capturedAtMs: Long = System.currentTimeMillis(),
    val screenshotBytes: ByteArray? = null,
    val semanticSummary: SemanticScreenSummary? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BridgeScreenState) return false
        return packageName == other.packageName &&
            displayWidth == other.displayWidth &&
            displayHeight == other.displayHeight &&
            nodeCount == other.nodeCount &&
            compressedText == other.compressedText &&
            structuralHash == other.structuralHash &&
            backend == other.backend &&
            truncated == other.truncated &&
            capturedAtMs == other.capturedAtMs
    }

    override fun hashCode(): Int {
        var result = packageName?.hashCode() ?: 0
        result = 31 * result + displayWidth
        result = 31 * result + displayHeight
        result = 31 * result + nodeCount
        result = 31 * result + compressedText.hashCode()
        result = 31 * result + structuralHash
        result = 31 * result + backend.hashCode()
        return result
    }
}

data class BridgeActionOutcome(
    val ok: Boolean,
    val backend: ExecutionBackend,
    val message: String,
    val errorCode: String? = null,
    val durationMs: Long = 0L,
    val transientFailure: Boolean = false,
    val data: Map<String, String> = emptyMap(),
)

enum class VerificationVerdict {
    VERIFIED,
    FAILED,
    UNCERTAIN,
}

enum class VerificationStage {
    DISPATCHED,
    ACCEPTED,
    UI_CHANGED,
    TARGET_STATE_ACHIEVED,
    UNCERTAIN,
    FAILED,
}

data class VerificationOutcome(
    val verdict: VerificationVerdict,
    val evidence: String,
    val beforeHash: Int? = null,
    val afterHash: Int? = null,
    val stage: VerificationStage = when (verdict) {
        VerificationVerdict.VERIFIED -> VerificationStage.TARGET_STATE_ACHIEVED
        VerificationVerdict.UNCERTAIN -> VerificationStage.UNCERTAIN
        VerificationVerdict.FAILED -> VerificationStage.FAILED
    },
    val expectedPackage: String? = null,
    val observedPackage: String? = null,
)

sealed interface RecoveryDecision {
    data class RetrySame(val delayMs: Long, val reason: String) : RecoveryDecision
    data class FallbackTo(val nextBackend: ExecutionBackend, val reason: String) : RecoveryDecision
    data class Stop(val reason: String, val errorCode: String) : RecoveryDecision
}

enum class BridgeResponseState {
    IDLE,
    WAITING_FOR_RESPONSE,
    STREAMING,
    COMPLETED,
    TIMEOUT,
    CANCELLED,
}

enum class ShizukuState(val label: String) {
    NOT_INSTALLED("Not installed"),
    STOPPED("Installed · Not running"),
    PERMISSION_REQUIRED("Running · Permission required"),
    READY("Running · Authorized"),
    DISCONNECTED("Disconnected"),
}

data class ShizukuStatusSnapshot(
    val state: ShizukuState,
    val installed: Boolean = false,
    val binderAlive: Boolean = false,
    val permissionGranted: Boolean = false,
    val serverUid: Int? = null,
    val serverVersion: Int? = null,
    val userServiceBound: Boolean = false,
    val detail: String = "",
) {
    val isUsable: Boolean get() = state == ShizukuState.READY && binderAlive && permissionGranted
}

/**
 * Common abstraction for deterministic Android execution backends.
 * Allows seamless fallback between Accessibility Service, optional Shizuku, and Vision fallback.
 */
interface BridgeExecutor {
    val backend: ExecutionBackend
    fun isAvailable(): Boolean
    suspend fun foregroundPackage(): String?
    suspend fun readScreen(maxNodes: Int = 600): BridgeScreenState?
    suspend fun openApp(packageName: String): BridgeActionOutcome
    suspend fun scroll(direction: String): BridgeActionOutcome
    suspend fun tap(x: Int, y: Int): BridgeActionOutcome
    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 300L): BridgeActionOutcome
    suspend fun typeText(text: String, targetHint: String? = null, resourceId: String? = null, index: Int? = null): BridgeActionOutcome
    suspend fun back(): BridgeActionOutcome
    suspend fun home(): BridgeActionOutcome
    suspend fun captureScreenshot(): ByteArray?
    fun cancelActive()
}

data class ForegroundWindowReport(
    val packageName: String?,
    val ownAppInFront: Boolean,
    val activeWindowPackage: String?,
    val windowPackages: List<String>,
    val activeIsSystem: Boolean,
    val keyboardVisible: Boolean,
    val nodeCount: Int,
    val source: String,
    val detail: String = "",
)

enum class TextVerificationStatus {
    EXACT_MATCH,
    NORMALIZED_MATCH,
    PARTIAL_MATCH,
    EMPTY_FIELD,
    MISMATCH,
    FIELD_NOT_FOUND,
    WRONG_FOREGROUND,
    STALE_OR_MISSING_TREE,
}

data class TextVerificationResult(
    val status: TextVerificationStatus,
    val verified: Boolean,
    val observedPreview: String = "",
    val observedLength: Int = 0,
    val expectedLength: Int = 0,
    val attempts: Int = 0,
    val elapsedMs: Long = 0L,
    val detail: String = "",
)

data class SendVerificationResult(
    val verified: Boolean,
    val composerCleared: Boolean = false,
    val probeVisibleInChat: Boolean = false,
    val streamingStarted: Boolean = false,
    val elapsedMs: Long = 0L,
    val detail: String = "",
)

enum class RoundTripStage(val label: String) {
    INSERTION("Insertion"),
    INSERTION_VERIFICATION("Insertion verify"),
    SENDING("Sending"),
    RESPONSE_EXTRACTION("Response extract"),
    JSON_PARSING("JSON parsing"),
}

enum class StageStatus {
    PENDING,
    RUNNING,
    PASS,
    FAIL,
    BLOCKED,
    SKIPPED,
}

data class StageReport(
    val stage: RoundTripStage,
    val status: StageStatus,
    val summary: String,
    val details: String = "",
    val durationMs: Long = 0L,
    val timestampMs: Long = System.currentTimeMillis(),
)

object BridgeConstants {
    const val CHATGPT_PACKAGE = "com.openai.chatgpt"
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val SETTINGS_PACKAGE = "com.android.settings"
    const val PROTOCOL_VERSION = "LUIMAS_V1"
    const val DIAG_PROBE_MARKER = "LUIMAS_DIAG_PROBE"
    const val DIAG_PROBE_TASK_ID = "diag_rt_01"
    const val DIAG_PROBE_MESSAGE =
        """$DIAG_PROBE_MARKER: Reply ONLY with {"protocol":"LUIMAS_V1","task_id":"$DIAG_PROBE_TASK_ID","action":"noop","parameters":{"reason":"ok"}}"""

    fun buildDiagProbeMessage(taskId: String): String =
        """$DIAG_PROBE_MARKER: Reply ONLY with {"protocol":"$PROTOCOL_VERSION","task_id":"$taskId","action":"noop","parameters":{"reason":"ok"}}"""
    const val MAX_COMMAND_CHARS = 16_384
    const val MAX_RESULT_CHARS = 8_000
    const val DEFAULT_ACTION_TIMEOUT_MS = 10_000L
    const val DEFAULT_RESPONSE_TIMEOUT_MS = 45_000L
    const val DEFAULT_MANUAL_SEND_TIMEOUT_MS = 90_000L
    const val DEFAULT_STREAM_QUIET_MS = 1_800L
}
