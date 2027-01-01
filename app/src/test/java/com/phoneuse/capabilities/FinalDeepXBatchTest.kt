package com.phoneuse.capabilities

import com.phoneuse.livevoice.LivePhoneTools
import com.phoneuse.vision.LiveScreenMemoryEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FinalDeepXBatchTest {

    @Test
    fun instantIntentRouterMatchesEnHiBn() {
        assertEquals("torch_on", InstantIntentRouter.matchIntentTag("turn on flashlight"))
        assertEquals("torch_off", InstantIntentRouter.matchIntentTag("টর্চ বন্ধ করো"))
        assertEquals("volume", InstantIntentRouter.matchIntentTag("set volume to ৫০"))
        assertEquals("brightness", InstantIntentRouter.matchIntentTag("brightness 40"))
        assertEquals("split_screen", InstantIntentRouter.matchIntentTag("open split screen"))
        assertEquals("screenshot", InstantIntentRouter.matchIntentTag("স্ক্রিনশট নাও"))
        assertEquals("open_app", InstantIntentRouter.matchIntentTag("open WhatsApp"))
        assertEquals("open_app", InstantIntentRouter.matchIntentTag("ইউটিউব খোলো"))
    }

    @Test
    fun liveScreenMemoryRecordsAndSearches() {
        LiveScreenMemoryEngine.clear()
        LiveScreenMemoryEngine.record("com.amazon", "OnePlus 12R Price ₹39,999")
        LiveScreenMemoryEngine.record("com.whatsapp", "Hello from friend")
        assertEquals("com.amazon", LiveScreenMemoryEngine.previous()?.packageName)
        assertEquals(1, LiveScreenMemoryEngine.search("39,999").size)
        LiveScreenMemoryEngine.clear()
    }

    @Test
    fun livePhoneToolsIncludesFinalDeepXBatch() {
        val raw = LivePhoneTools.declarationsJson().map { it.toString() }
        for (name in listOf("\"reels_and_media\"", "\"file_ops\"", "\"screen_memory\"", "\"mark_screen\"", "\"what_is_marked\"")) {
            assertTrue("Missing tool $name", raw.any { it.contains(name) })
        }
    }
}
