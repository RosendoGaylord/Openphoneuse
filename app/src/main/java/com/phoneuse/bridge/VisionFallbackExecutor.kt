package com.phoneuse.bridge

import java.security.MessageDigest

/**
 * Fallback-only screenshot capture executor used when neither Accessibility Node Tree
 * nor Shizuku UI hierarchy dump provides usable structure.
 *
 * Preserves Luimas's existing screenshot-based AI analysis without requiring an external API key
 * for basic capture/diagnostic verification. Never performs blind taps.
 */
class VisionFallbackExecutor(
    private val accessibilityExecutor: AccessibilityExecutor,
    private val shizukuExecutor: ShizukuExecutor,
) : BridgeExecutor {
    override val backend: ExecutionBackend = ExecutionBackend.VISION_FALLBACK

    override fun isAvailable(): Boolean = accessibilityExecutor.isAvailable() || shizukuExecutor.isAvailable()

    override suspend fun foregroundPackage(): String? =
        accessibilityExecutor.foregroundPackage() ?: shizukuExecutor.foregroundPackage()

    override suspend fun readScreen(maxNodes: Int): BridgeScreenState? {
        val bytes = captureScreenshot() ?: return null
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val shortHash = digest.take(4).fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xff) }
        val pkg = foregroundPackage()
        val summary = "Vision fallback screenshot captured (${bytes.size} bytes, sha256=${digest.take(6).joinToString("") { "%02x".format(it) }}). " +
            "Use Luimas's existing screenshot-based AI analysis to interpret visual-only content."
        return BridgeScreenState(
            packageName = pkg,
            displayWidth = 0,
            displayHeight = 0,
            nodeCount = 0,
            compressedText = summary,
            structuralHash = shortHash,
            snapshot = null,
            backend = backend,
            screenshotBytes = bytes,
        )
    }

    override suspend fun captureScreenshot(): ByteArray? =
        accessibilityExecutor.captureScreenshot() ?: if (shizukuExecutor.isAvailable()) shizukuExecutor.captureScreenshot() else null

    override suspend fun openApp(packageName: String) =
        BridgeActionOutcome(false, backend, "Vision fallback is read-only", "VISION_READ_ONLY")

    override suspend fun scroll(direction: String) =
        BridgeActionOutcome(false, backend, "Vision fallback is read-only", "VISION_READ_ONLY")

    override suspend fun tap(x: Int, y: Int) =
        BridgeActionOutcome(false, backend, "Vision fallback refuses blind taps", "VISION_READ_ONLY")

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) =
        BridgeActionOutcome(false, backend, "Vision fallback is read-only", "VISION_READ_ONLY")

    override suspend fun typeText(text: String, targetHint: String?, resourceId: String?, index: Int?) =
        BridgeActionOutcome(false, backend, "Vision fallback is read-only", "VISION_READ_ONLY")

    override suspend fun back() =
        BridgeActionOutcome(false, backend, "Vision fallback is read-only", "VISION_READ_ONLY")

    override suspend fun home() =
        BridgeActionOutcome(false, backend, "Vision fallback is read-only", "VISION_READ_ONLY")

    override fun cancelActive() = Unit
}
