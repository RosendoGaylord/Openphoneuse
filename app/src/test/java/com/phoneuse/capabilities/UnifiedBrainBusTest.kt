package com.phoneuse.capabilities

import com.phoneuse.livevoice.LivePhoneTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedBrainBusTest {

    @Test
    fun instantIntentRouterHandlesCountAppsAndYouTube() {
        assertEquals("count_apps", InstantIntentRouter.matchIntentTag("how many apps on my phone"))
        assertEquals("count_apps", InstantIntentRouter.matchIntentTag("amar phone koto gula app ache"))
        assertEquals("count_apps", InstantIntentRouter.matchIntentTag("ফোনে কতগুলো অ্যাপ আছে"))
        assertEquals("youtube_play", InstantIntentRouter.matchIntentTag("play lofi song on youtube"))
        assertEquals("youtube_play", InstantIntentRouter.matchIntentTag("youtube khule lofi gan chalao"))
    }

    @Test
    fun livePhoneToolsSharesUnifiedBrainBusWithMcp() {
        val names = LivePhoneTools.declarationsJson().map { it.toString() }
        for (expected in listOf(
            "\"list_apps\"", "\"youtube_search\"", "\"memory_recall\"", "\"memory_save\"", "\"ask_offline_brain\"",
        )) {
            assertTrue("Missing unified tool $expected", names.any { it.contains(expected) })
        }
    }
}
