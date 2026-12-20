package com.phoneuse.taskmemory

import org.junit.Assert.assertEquals
import org.junit.Test

class OpenCommandTest {
    @Test fun spellingCorrections() {
        assertEquals("cinetor", OpenCommand.spelling("c i n e t o r"))
        assertEquals("cinetor", OpenCommand.parse("Open C I N E T O R"))
        assertEquals("cinetor", OpenCommand.parse("Open Cine Tor"))
        assertEquals("cinetor", OpenCommand.spelling("C-I-N-E-T-O-R."))
        assertEquals(null, OpenCommand.spelling("Senator"))
        assertEquals(null, OpenCommand.spelling("no thanks"))
        assertEquals(null, OpenCommand.parse("c i n e t o r"))
    }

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

    @Test fun unresolvedVoiceLaunchNeedsClarification() {
        for (request in listOf("Open Senator", "please launch Chrome", "Chrome খোলো", "Chrome खोलो", "start Maps app")) {
            assertEquals(true, OpenCommand.requiresTarget(request))
        }
        for (task in listOf("start a timer", "open https://example.com", "open Chrome then search", "do not open Maps")) {
            assertEquals(false, OpenCommand.requiresTarget(task))
        }
    }
}
