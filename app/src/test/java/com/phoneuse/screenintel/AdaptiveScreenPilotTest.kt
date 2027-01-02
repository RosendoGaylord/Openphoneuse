package com.phoneuse.screenintel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveScreenPilotTest {

    @Test
    fun selectsClearWinnerAndRejectsAmbiguousTie() {
        val clear = AdaptiveScreenPilot.selectConfidentCandidate(
            query = "Search",
            candidates = listOf("1" to "Search", "2" to "Settings", "3" to "Profile"),
        )
        assertTrue(clear is SelectionOutcome.Selected)
        assertEquals("1", (clear as SelectionOutcome.Selected).match.id)

        val tie = AdaptiveScreenPilot.selectConfidentCandidate(
            query = "Open",
            candidates = listOf("1" to "Open Chat", "2" to "Open Call"),
        )
        assertTrue("Expected ambiguous tie, got $tie", tie is SelectionOutcome.Ambiguous || tie is SelectionOutcome.NotFound)
    }

    @Test
    fun detectsSparseScreensForAutoOcrFallback() {
        assertTrue(AdaptiveScreenPilot.shouldRunOcrFallback(0))
        assertTrue(AdaptiveScreenPilot.shouldRunOcrFallback(5))
        assertFalse(AdaptiveScreenPilot.shouldRunOcrFallback(12))
    }
}
