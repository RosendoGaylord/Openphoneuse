package com.phoneuse.taskmemory

import org.junit.Assert.assertEquals
import org.junit.Test

class OfflineTaskResolverTest {
    @Test fun backOnlyWhenDirect() {
        for (phrase in listOf("back", "Go back!", "please press back", "পিছনে যাও", "वापस जाओ")) {
            assertEquals("back", OfflineTaskResolver.resolve(phrase)?.intent)
        }
        for (phrase in listOf("don't go back", "back up files", "go back and delete", "I'm back")) {
            assertEquals(null, OfflineTaskResolver.resolve(phrase))
        }
    }

    @Test fun directCommandsOnly() {
        assertEquals("flashlight_on", OfflineTaskResolver.resolve("I'm fine can you turn on the Flashlight")?.intent)
        assertEquals("flashlight_off", OfflineTaskResolver.resolve("can you turn off the flashlight")?.intent)
        assertEquals("flashlight_on", OfflineTaskResolver.resolve("can you turn on the flashlight")?.intent)
        assertEquals("flashlight_status", OfflineTaskResolver.resolve("Is the flashlight on?")?.intent)
        assertEquals("flashlight_off", OfflineTaskResolver.resolve("टॉर्च बंद कर दो")?.intent)
        assertEquals("flashlight_on", OfflineTaskResolver.resolve("টর্চ চালু করো")?.intent)
        assertEquals("volume_set", OfflineTaskResolver.resolve("set volume to 40%")?.intent)
        assertEquals("brightness_set", OfflineTaskResolver.resolve("brightness 50")?.intent)
        assertEquals(null, OfflineTaskResolver.resolve("don't turn on the flashlight")?.intent)
        assertEquals(null, OfflineTaskResolver.resolve("flashlight on and off")?.intent)
        assertEquals(null, OfflineTaskResolver.resolve("how r u")?.intent)
        assertEquals(null, OfflineTaskResolver.resolve("brightness 120")?.intent)
        assertEquals(null, OfflineTaskResolver.resolve("please tell me how to turn off the flashlight")?.intent)
        assertEquals(40, OfflineTaskResolver.resolve("set volume to 40%")?.argument)
        assertEquals(70, OfflineTaskResolver.resolve("set volume to 70%")?.argument)
    }
}
