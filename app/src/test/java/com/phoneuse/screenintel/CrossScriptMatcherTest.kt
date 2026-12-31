package com.phoneuse.screenintel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossScriptMatcherTest {

    @Test
    fun devanagariAndLatinSkeletonsMatch() {
        assertEquals(
            CrossScriptMatcher.toConsonantSkeleton("युवराज"),
            CrossScriptMatcher.toConsonantSkeleton("Yuvraj"),
        )
        assertEquals(
            CrossScriptMatcher.toConsonantSkeleton("स्काईडाइव"),
            CrossScriptMatcher.toConsonantSkeleton("Skydive"),
        )
        assertEquals(
            CrossScriptMatcher.toConsonantSkeleton("फेसबुक"),
            CrossScriptMatcher.toConsonantSkeleton("Facebook"),
        )
    }

    @Test
    fun bengaliAndLatinSkeletonsMatch() {
        assertEquals(
            CrossScriptMatcher.toConsonantSkeleton("ফেসবুক"),
            CrossScriptMatcher.toConsonantSkeleton("Facebook"),
        )
        assertEquals(
            CrossScriptMatcher.toConsonantSkeleton("মেসেজ"),
            CrossScriptMatcher.toConsonantSkeleton("Message"),
        )
        assertEquals(
            CrossScriptMatcher.toConsonantSkeleton("০১২৩৪৫৬৭৮৯"),
            "0123456789",
        )
    }

    @Test
    fun bengaliAndHindiSynonymsScoreHigh() {
        assertTrue(CrossScriptMatcher.scoreCrossScriptMatch("খুঁজুন", "Search") >= 0.90f)
        assertTrue(CrossScriptMatcher.scoreCrossScriptMatch("পাঠাও", "Send") >= 0.90f)
        assertTrue(CrossScriptMatcher.scoreCrossScriptMatch("সেটিংস", "Settings") >= 0.90f)
        assertTrue(CrossScriptMatcher.scoreCrossScriptMatch("रील्स", "Reels") >= 0.90f)
    }

    @Test
    fun negationBlocksMatch() {
        assertEquals(0f, CrossScriptMatcher.scoreCrossScriptMatch("don't click send", "Send"))
        assertEquals(0f, CrossScriptMatcher.scoreCrossScriptMatch("না send", "Send"))
    }

    @Test
    fun snapRectPicksHighestIouAndRespectsArea() {
        val candidates = listOf(
            CrossScriptMatcher.BoundsCandidate("outer", "Outer", ScreenRect(0, 0, 500, 500), clickable = false),
            CrossScriptMatcher.BoundsCandidate("btn", "OK", ScreenRect(100, 100, 220, 160), clickable = true),
        )
        val hit = CrossScriptMatcher.snapRectToBestCandidate(ScreenRect(105, 102, 215, 158), candidates)
        assertNotNull(hit)
        assertEquals("btn", hit?.id)
    }

    @Test
    fun visualTapProofDetectsLocalChangeOnly() {
        val w = 48
        val h = 80
        val pixelsA = IntArray(w * h) { 0xFF112233.toInt() }
        val pixelsB = pixelsA.clone()
        pixelsB[10 * w + 5] = 0xFFFFFFFF.toInt() // top-left corner change

        val a = VisualTapProof.fromPixels(w, h, pixelsA)!!
        val b = VisualTapProof.fromPixels(w, h, pixelsB)!!
        assertFalse(a.agrees(b, 0.1f, 0.12f))
        assertTrue(a.agrees(b, 0.8f, 0.8f))
    }
}
