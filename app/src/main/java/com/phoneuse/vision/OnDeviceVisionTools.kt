package com.phoneuse.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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

/**
 * Offline, zero-API-key on-device vision powered by Google ML Kit:
 * 1. Latin + Devanagari OCR (`extractText`, `extractScreenText`)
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
