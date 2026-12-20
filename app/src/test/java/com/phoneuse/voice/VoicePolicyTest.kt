package com.phoneuse.voice

import org.junit.Assert.*
import org.junit.Test

class VoicePolicyTest {
    @Test fun namesAreCandidatesNotArbitraryMatches() {
        assertEquals(0,VoicePolicy.distance("chrome","chrome"))
        assertEquals(1,VoicePolicy.distance("chorme","chome"))
        assertEquals(2,VoicePolicy.distance("senator","cinetor"))
        assertEquals(99,VoicePolicy.distance("senator","compass"))
        assertEquals(99,VoicePolicy.distance("fb","ft"))
    }
    @Test fun followUpsExpire() {
        assertTrue(VoicePolicy.fresh(3000))
        assertFalse(VoicePolicy.fresh(45001))
        assertFalse(VoicePolicy.fresh(-1))
    }
    @Test fun dictationPreservesText() {
        assertEquals("My Trip!",VoicePolicy.typed("Type there My Trip!"))
        assertEquals("Hello",VoicePolicy.typed("লেখো Hello"))
        assertTrue(VoicePolicy.contextualTyping("write there Rahul"))
        assertFalse(VoicePolicy.contextualTyping("type hello"))
        assertNull(VoicePolicy.typed("he asked me to type a word"))
    }
    @Test fun controlsRequireAWholeCommand() {
        assertFalse(VoicePolicy.stop("type stop task"))
        assertTrue(VoicePolicy.stop("STOP TASK."))
        assertTrue(VoicePolicy.stop("থামো"))
        assertTrue(VoicePolicy.interrupt("चुप रहो"))
        assertFalse(VoicePolicy.yes("yes and send it"))
    }
    @Test fun languagesAndAliases() {
        assertEquals("bn-IN",VoicePolicy.speechTag("Chrome খুলছি।","en-IN"))
        assertEquals("hi-IN",VoicePolicy.speechTag("खोल रहा हूँ","en-IN"))
        assertEquals("en-IN",VoicePolicy.speechTag("Done.","hi-IN"))
        assertEquals("search now",VoicePolicy.action("সার্চ দাও।"))
        assertEquals("scroll down",VoicePolicy.action("नीचे स्क्रॉल करो"))
    }
}
