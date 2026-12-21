package com.phoneuse.taskmemory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalPlansTest {
    @Test fun separatesAndResolvesSteps() {
        val words = requireNotNull(PlanWords.parts("Open Settings, set brightness to 40%, reduce volume to 20% and go back."))
        assertEquals(4, words.size)
        assertEquals("settings", OpenCommand.parse(words[0]))
        assertEquals(OfflineTaskResolver.Match("brightness_set", 40), OfflineTaskResolver.resolve(words[1]))
        assertEquals(OfflineTaskResolver.Match("volume_set", 20), OfflineTaskResolver.resolve(PlanWords.expand(words[2], null)))
        assertEquals("back", OfflineTaskResolver.resolve(words[3])?.intent)
    }

    @Test fun contextIsSpecific() {
        assertEquals("flashlight off", PlanWords.expand("turn it off", "flashlight_on"))
        assertEquals("turn it off", PlanWords.expand("turn it off", "open"))
        assertEquals("set volume to 20%", PlanWords.expand("set it to 20%", "volume_set"))
        assertEquals("set brightness to 30%", PlanWords.expand("set it to 30%", "brightness_read"))
        assertEquals("don't turn it on", PlanWords.expand("don't turn it on", "flashlight_off"))
    }

    @Test fun boundaries() {
        assertNull(PlanWords.parts("back, , back"))
        assertNull(PlanWords.parts(List(7) { "back" }.joinToString(" then ")))
        assertEquals(2, PlanWords.parts("टॉर्च चालू करो और फिर टॉर्च बंद करो")?.size)
        assertEquals(2, PlanWords.parts("টর্চ চালু করো তারপর বন্ধ করো")?.size)
    }

    @Test fun boundRoutinesKeepTheVerifiedPackagesAndOrder() {
        assertEquals(true, PlanWords.sameTargets("a|b", listOf("a", "b")))
        assertEquals(false, PlanWords.sameTargets("a|b", listOf("b", "a")))
        assertEquals(false, PlanWords.sameTargets("a", listOf("different")))
        assertEquals(false, PlanWords.sameTargets("a|a", listOf("a")))
        assertEquals(true, PlanWords.sameTargets("", emptyList()))
        assertEquals(false, PlanWords.sameTargets(null, listOf("unverified")))
    }
}
