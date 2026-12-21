package com.phoneuse.service

import kotlinx.coroutines.delay

/** A rejected action can still have modified the document. Only retry a verified unchanged field. */
internal object VerifiedEdit {
    enum class Attempt { SET, FOCUSED_SET, PASTE, IME }
    enum class Dispatch { SKIPPED, REJECTED, ACCEPTED }

    suspend fun run(
        original: String,
        requested: String,
        read: suspend () -> String?,
        dispatch: suspend (Attempt) -> Dispatch,
    ): Boolean {
        for (attempt in Attempt.entries) {
            when (read()) {
                requested -> return true
                original -> Unit
                else -> return false
            }
            val result = dispatch(attempt)
            if (result == Dispatch.SKIPPED) continue
            repeat(7) { index ->
                if (index != 0) delay(65)
                when (read()) {
                    requested -> return true
                    original -> Unit
                    else -> return false
                }
            }
            // Includes delayed and unreadable commits. Never follow an accepted write with another.
            if (result == Dispatch.ACCEPTED) return false
        }
        return false
    }

    /** Paste and commitText insert at the cursor. Only an empty or fully selected field is a replacement. */
    fun canInsert(original: String, start: Int, end: Int): Boolean =
        original.isEmpty() || (minOf(start, end) == 0 && maxOf(start, end) == original.length)
}
