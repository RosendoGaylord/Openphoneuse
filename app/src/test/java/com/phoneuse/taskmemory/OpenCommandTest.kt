package com.phoneuse.taskmemory

import org.junit.Assert.assertEquals
import org.junit.Test

class OpenCommandTest {
    @Test fun appRequests() {
        assertEquals("settings", OpenCommand.parse("open setting"))
        assertEquals("settings", OpenCommand.parse("open settings"))
        assertEquals("settings", OpenCommand.parse("Launch settings"))
        assertEquals("settings", OpenCommand.parse("Can you open phone settings?"))
        assertEquals("youtube", OpenCommand.parse("open You Tube"))
        assertEquals("youtube", OpenCommand.parse("launch YouTube app"))
        assertEquals("settings", OpenCommand.parse("सेटिंग खोलो"))
        assertEquals("settings", OpenCommand.parse("সেটিংস খোলো"))
        assertEquals(null, OpenCommand.parse("don't open settings"))
        assertEquals(null, OpenCommand.parse("open settings and turn on wifi"))
        assertEquals(null, OpenCommand.parse("open https://example.com"))
        assertEquals(null, OpenCommand.parse("open settings then delete files"))
    }
}
