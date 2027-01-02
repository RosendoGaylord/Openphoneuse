package com.phoneuse.screenintel

import android.graphics.BitmapFactory

/**
 * Keeps only lightweight 24x40 local tile FNV-1a hashes, never retaining a full screenshot.
 * Used before coordinate taps to prove the target 3x3 neighborhood did not shift since capture.
 */
class VisualTapProof private constructor(
    private val width: Int,
    private val height: Int,
    private val tiles: LongArray,
) {
    fun agrees(other: VisualTapProof, x: Float, y: Float): Boolean {
        if (width != other.width || height != other.height || x !in 0f..<1f || y !in 0f..<1f) return false
        val col = (x * COLS).toInt()
        val row = (y * ROWS).toInt()
        for (r in maxOf(0, row - 1)..minOf(ROWS - 1, row + 1)) {
            for (c in maxOf(0, col - 1)..minOf(COLS - 1, col + 1)) {
                if (tiles[r * COLS + c] != other.tiles[r * COLS + c]) return false
            }
        }
        return true
    }

    companion object {
        private const val COLS = 24
        private const val ROWS = 40

        internal fun fromPixels(width: Int, height: Int, pixels: IntArray): VisualTapProof? {
            if (width < COLS || height < ROWS || pixels.size < width * height) return null
            val hashes = LongArray(COLS * ROWS) { -0x340d631b7bdddcdbL }
            for (y in 0 until height) {
                val rowOffset = y * width
                val tileRow = (y * ROWS / height) * COLS
                for (x in 0 until width) {
                    val i = tileRow + x * COLS / width
                    hashes[i] = (hashes[i] xor pixels[rowOffset + x].toLong()) * 0x100000001b3L
                }
            }
            return VisualTapProof(width, height, hashes)
        }

        fun from(bytes: ByteArray): VisualTapProof? {
            val options = BitmapFactory.Options().apply { inSampleSize = 4 }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
            return try {
                val w = bitmap.width
                val h = bitmap.height
                if (w < COLS || h < ROWS) return null
                val hashes = LongArray(COLS * ROWS) { -0x340d631b7bdddcdbL }
                val row = IntArray(w)
                for (y in 0 until h) {
                    bitmap.getPixels(row, 0, w, 0, y, w, 1)
                    val tileRow = (y * ROWS / h) * COLS
                    for (x in row.indices) {
                        val i = tileRow + x * COLS / w
                        hashes[i] = (hashes[i] xor row[x].toLong()) * 0x100000001b3L
                    }
                }
                VisualTapProof(w, h, hashes)
            } finally {
                bitmap.recycle()
            }
        }
    }
}
