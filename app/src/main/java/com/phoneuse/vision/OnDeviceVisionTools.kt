package com.phoneuse.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.phoneuse.service.PhoneUseAccessibilityService
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.max

data class OcrTextTarget(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

/**
 * Offline, zero-API-key on-device vision powered by Google ML Kit:
 * 1. Latin + Devanagari OCR (`extractText`, `extractTextTargets`, `extractScreenText`, `findScreenOcrTargets`)
 * 2. Subject Segmentation (`removeBackgroundPng`) for transparent foreground cutouts
 */
object OnDeviceVisionTools {

    private const val MAX_DIM_PX = 2_048
    private const val TASK_TIMEOUT_SEC = 15L

    fun downscaleBitmap(src: Bitmap, maxSide: Int = MAX_DIM_PX): Bitmap {
        val largest = max(src.width, src.height)
        if (largest <= maxSide) return src
        val ratio = maxSide.toFloat() / largest.toFloat()
        val w = (src.width * ratio).toInt().coerceAtLeast(1)
        val h = (src.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    /** Runs offline OCR on [bitmap]. [script]: `"auto"`, `"latin"`, or `"devanagari"`. */
    fun extractText(bitmap: Bitmap, script: String = "auto"): String {
        val safeBitmap = downscaleBitmap(bitmap)
        val ownsCopy = safeBitmap !== bitmap
        val input = InputImage.fromBitmap(safeBitmap, 0)
        val chosen = script.trim().lowercase(Locale.US)
        val useLatin = chosen != "devanagari" && chosen != "hi"
        val useDevanagari = chosen == "devanagari" || chosen == "hi" || chosen == "auto"

        return try {
            val lines = LinkedHashSet<String>()
            if (useLatin) {
                val latin = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                try {
                    val result = Tasks.await(latin.process(input), TASK_TIMEOUT_SEC, TimeUnit.SECONDS)
                    for (block in result.textBlocks) {
                        val t = block.text.trim()
                        if (t.isNotEmpty()) lines.add(t)
                    }
                } finally {
                    runCatching { latin.close() }
                }
            }
            if (useDevanagari) {
                val dev = TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
                try {
                    val result = Tasks.await(dev.process(input), TASK_TIMEOUT_SEC, TimeUnit.SECONDS)
                    for (block in result.textBlocks) {
                        val t = block.text.trim()
                        val hasDeva = t.any { ch -> ch in '\u0900'..'\u097F' }
                        if (t.isNotEmpty() && (!useLatin || hasDeva)) lines.add(t)
                    }
                } finally {
                    runCatching { dev.close() }
                }
            }
            lines.joinToString("\n")
        } finally {
            if (ownsCopy) safeBitmap.recycle()
        }
    }

    /**
     * Runs offline OCR on [bitmap] and returns individual line bounding boxes scaled to
     * `[displayWidth] x [displayHeight]` display pixels so Accessibility taps hit accurately.
     */
    fun extractTextTargets(
        bitmap: Bitmap,
        displayWidth: Int,
        displayHeight: Int,
        script: String = "auto",
    ): List<OcrTextTarget> {
        val safeBitmap = downscaleBitmap(bitmap)
        val ownsCopy = safeBitmap !== bitmap
        val sx = if (safeBitmap.width > 0 && displayWidth > 0) displayWidth.toFloat() / safeBitmap.width else 1f
        val sy = if (safeBitmap.height > 0 && displayHeight > 0) displayHeight.toFloat() / safeBitmap.height else 1f
        val input = InputImage.fromBitmap(safeBitmap, 0)
        val chosen = script.trim().lowercase(Locale.US)
        val useLatin = chosen != "devanagari" && chosen != "hi"
        val useDevanagari = chosen == "devanagari" || chosen == "hi" || chosen == "auto"

        fun mapBox(box: Rect?): Rect? {
            if (box == null || box.isEmpty) return null
            return Rect(
                (box.left * sx).toInt().coerceAtLeast(0),
                (box.top * sy).toInt().coerceAtLeast(0),
                (box.right * sx).toInt().coerceAtLeast(1),
                (box.bottom * sy).toInt().coerceAtLeast(1),
            )
        }

        return try {
            val out = ArrayList<OcrTextTarget>()
            val seen = HashSet<String>()
            fun collect(blocks: List<com.google.mlkit.vision.text.Text.TextBlock>, devOnly: Boolean) {
                for (block in blocks) {
                    for (line in block.lines) {
                        val t = line.text.trim()
                        if (t.isEmpty()) continue
                        if (devOnly && !t.any { it in '\u0900'..'\u097F' }) continue
                        val rect = mapBox(line.boundingBox) ?: continue
                        val key = "${t.lowercase(Locale.ROOT)}@${rect.left / 12},${rect.top / 12}"
                        if (seen.add(key)) {
                            out.add(OcrTextTarget(t, rect.left, rect.top, rect.right, rect.bottom))
                        }
                    }
                }
            }
            if (useLatin) {
                val latin = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                try {
                    val result = Tasks.await(latin.process(input), TASK_TIMEOUT_SEC, TimeUnit.SECONDS)
                    collect(result.textBlocks, devOnly = false)
                } finally {
                    runCatching { latin.close() }
                }
            }
            if (useDevanagari) {
                val dev = TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
                try {
                    val result = Tasks.await(dev.process(input), TASK_TIMEOUT_SEC, TimeUnit.SECONDS)
                    collect(result.textBlocks, devOnly = useLatin)
                } finally {
                    runCatching { dev.close() }
                }
            }
            out
        } finally {
            if (ownsCopy) safeBitmap.recycle()
        }
    }

    /** Captures the current screen via Luimas AccessibilityService and returns OCR line targets in display pixels. */
    suspend fun findScreenOcrTargets(script: String = "auto"): Result<List<OcrTextTarget>> = runCatching {
        val svc = PhoneUseAccessibilityService.instance
            ?: error("Accessibility service is not connected.")
        val bounds = svc.getSystemService(android.view.WindowManager::class.java).currentWindowMetrics.bounds
        val jpeg = svc.controller.screenshot()
            ?: error("Screen capture blocked or unavailable.")
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            ?: error("Failed to decode screenshot.")
        try {
            extractTextTargets(bmp, bounds.width(), bounds.height(), script)
        } finally {
            bmp.recycle()
        }
    }

    /** Captures the current screen via Luimas AccessibilityService and runs offline OCR. */
    suspend fun extractScreenText(script: String = "auto"): Result<String> = runCatching {
        val svc = PhoneUseAccessibilityService.instance
            ?: error("Accessibility service is not connected.")
        val jpeg = svc.controller.screenshot()
            ?: error("Screen capture blocked or unavailable.")
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            ?: error("Failed to decode screenshot.")
        try {
            extractText(bmp, script)
        } finally {
            bmp.recycle()
        }
    }

    /** Removes background from [bitmap] on-device and returns transparent PNG bytes. */
    fun removeBackgroundPng(bitmap: Bitmap): ByteArray {
        val safeBitmap = downscaleBitmap(bitmap)
        val ownsCopy = safeBitmap !== bitmap
        val input = InputImage.fromBitmap(safeBitmap, 0)
        val options = SubjectSegmenterOptions.Builder()
            .enableForegroundBitmap()
            .build()
        val segmenter = SubjectSegmentation.getClient(options)
        return try {
            val result = Tasks.await(segmenter.process(input), TASK_TIMEOUT_SEC, TimeUnit.SECONDS)
            val fg = result.foregroundBitmap ?: error("No foreground subject detected.")
            try {
                ByteArrayOutputStream().use { out ->
                    fg.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.toByteArray()
                }
            } finally {
                fg.recycle()
            }
        } finally {
            runCatching { segmenter.close() }
            if (ownsCopy) safeBitmap.recycle()
        }
    }
}
