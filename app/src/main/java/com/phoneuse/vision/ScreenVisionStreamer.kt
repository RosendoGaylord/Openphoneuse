package com.phoneuse.vision

import com.phoneuse.service.PhoneUseAccessibilityService
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight, on-demand screenshot capture with SHA-1 frame deduplication.
 * Avoids Jarvis's heavy always-on 220 ms polling daemon — captures only when requested
 * or when a UI change event triggers it.
 */
object ScreenVisionStreamer {

    data class Frame(
        val jpegBytes: ByteArray,
        val digestHex: String,
        val changed: Boolean,
        val capturedAtMs: Long,
    )

    private val lastDigest = AtomicReference("")

    /** Pure-JVM 16-hex-char SHA-1 digest used to deduplicate unchanged screenshots. */
    fun computeShortDigest(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(bytes)
        val sb = StringBuilder(16)
        for (i in 0 until minOf(8, digest.size)) {
            sb.append("%02x".format(digest[i]))
        }
        return sb.toString()
    }

    fun reset() {
        lastDigest.set("")
    }

    suspend fun captureOnce(): Frame? {
        val svc = PhoneUseAccessibilityService.instance ?: return null
        val bytes = svc.controller.screenshot() ?: return null
        if (bytes.isEmpty()) return null
        val hash = computeShortDigest(bytes)
        val prev = lastDigest.getAndSet(hash)
        return Frame(
            jpegBytes = bytes,
            digestHex = hash,
            changed = hash != prev,
            capturedAtMs = System.currentTimeMillis(),
        )
    }
}
