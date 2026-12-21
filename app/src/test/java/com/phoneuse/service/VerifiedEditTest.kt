package com.phoneuse.service

import com.phoneuse.service.VerifiedEdit.Attempt
import com.phoneuse.service.VerifiedEdit.Dispatch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VerifiedEditTest {
    private val draft = "Subject\nবাংলা नमस्ते 🌱"
    private val attempts = mutableListOf<Attempt>()
    private var text: String? = ""

    private fun edit(send: (Attempt) -> Dispatch) = runBlocking {
        VerifiedEdit.run("", draft, { text }) {
            attempts.add(it)
            send(it)
        }
    }

    @Test fun verifiedDirectWriteStopsImmediately() {
        assertTrue(edit { text = draft; Dispatch.ACCEPTED })
        assertEquals(listOf(Attempt.SET), attempts)
    }

    @Test fun existingTextIsNotDuplicated() {
        text = draft
        assertTrue(edit { error("already done") })
        assertTrue(attempts.isEmpty())
    }

    @Test fun pasteAfterRejectedSetDoesNotAlsoCommit() {
        assertTrue(edit {
            when (it) {
                Attempt.SET -> Dispatch.REJECTED
                Attempt.FOCUSED_SET -> Dispatch.SKIPPED
                Attempt.PASTE -> { text = draft; Dispatch.ACCEPTED }
                Attempt.IME -> error("duplicate")
            }
        })
        assertEquals(Attempt.PASTE, attempts.last())
    }

    @Test fun customEditorCanSkipClipboard() {
        assertTrue(edit {
            if (it == Attempt.IME) { text = draft; Dispatch.ACCEPTED } else Dispatch.SKIPPED
        })
        assertEquals(Attempt.entries.toList(), attempts)
    }

    @Test fun acceptedButUnverifiedWriteNeverRetries() {
        assertFalse(edit { Dispatch.ACCEPTED })
        assertEquals(listOf(Attempt.SET), attempts)
    }

    @Test fun rejectedActionMayHaveWritten() {
        assertTrue(edit { text = draft; Dispatch.REJECTED })
        assertEquals(1, attempts.size)
    }

    @Test fun lossOfFocusStopsBeforeFallback() {
        assertFalse(edit { text = null; Dispatch.REJECTED })
        assertEquals(1, attempts.size)
    }

    @Test fun partialEditIsNotOverwritten() {
        assertFalse(edit { text = "Subject"; Dispatch.REJECTED })
        assertEquals(1, attempts.size)
    }

    @Test fun insertionRequiresEmptyOrExactFullSelection() {
        assertTrue(VerifiedEdit.canInsert("", -1, -1))
        assertTrue(VerifiedEdit.canInsert("ABC", 3, 0))
        assertFalse(VerifiedEdit.canInsert("ABC", 1, 2))
        assertFalse(VerifiedEdit.canInsert("ABC", 3, 3))
    }
}
