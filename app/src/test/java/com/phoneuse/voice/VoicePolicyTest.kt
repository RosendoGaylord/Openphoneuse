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
    @Test fun choiceRequiresUniqueExactLabelOrValidNumber() {
        val items = listOf("chrome", "chrome beta", "maps", "maps")
        fun select(key: String, i: Int? = null) = VoicePolicy.choose(items,i,key) { it }
        assertNull(select("chrom"))
        assertNull(select("maps"))
        assertNull(select("chrome",9))
        assertEquals("chrome",select("chrome"))
        assertEquals("chrome beta",select("",2))
    }

    @Test fun contextualPhrasesPreservePayloadAndWaitForMissingText() {
        for (prefix in listOf("type there","write there","সেখানে লিখো","वहाँ लिखो")) {
            assertNull(VoicePolicy.typed(prefix))
            assertTrue(VoicePolicy.contextualTyping(prefix))
            assertEquals("Weather Tomorrow!",VoicePolicy.typed("$prefix Weather Tomorrow!"))
            assertEquals(6000L,commandPauseMs(prefix,3000L))
        }
        assertEquals("therefore",VoicePolicy.typed("type therefore"))
    }

    @Test fun repeatOnlyReusesFreshScroll() {
        assertEquals("scroll down", VoicePolicy.repeatDirection(VoicePolicy.action("do the same"),"scroll down",45000))
        assertNull(VoicePolicy.repeatDirection("again","scroll down",45001))
        assertNull(VoicePolicy.repeatDirection("again","send",1))
        assertEquals("scroll down", VoicePolicy.action("scroll নিচে"))
        assertEquals("search now", VoicePolicy.action("search करो"))
    }

    @Test fun cancellationIsAnExactCommand() {
        for (stop in listOf("cancel task","কাজ বাতিল করো","काम रद्द करो")) {
            assertTrue(VoicePolicy.stop(stop))
            assertEquals("cancel",VoicePolicy.action(stop))
            assertFalse(VoicePolicy.stop("type $stop"))
            assertEquals(900L,commandPauseMs(stop,3000L))
        }
    }

    @Test fun typeAndCorrectKeepCaseAndSpacing() {
        for (request in listOf("Type there, My Trip!", "ওখানে type করো My Trip!", "वहाँ टाइप करो My Trip!")) {
            assertTrue(VoicePolicy.contextualTyping(request))
            assertEquals("My Trip!", VoicePolicy.typed(request))
        }
        assertEquals("type there, Hello", VoicePolicy.typed("Type type there, Hello"))
        assertEquals("Friday!", VoicePolicy.correction("Replace last word with Friday!"))
        assertEquals("Meet  Friday!  ", VoicePolicy.correct("Meet  tomorrow  ", "Friday!"))
        assertNull(VoicePolicy.correct(" ", "Friday"))
        assertNull(VoicePolicy.correction("type replace last word with stop"))
    }

    @Test fun incompleteCommandsWaitForARealTarget() {
        for (phrase in listOf("open", "type there,", "ওখানে type করো", "वहाँ टाइप करो", "replace last word with", "tap number")) {
            assertTrue(unfinishedCommand(phrase))
            assertEquals(6000L, commandPauseMs(phrase, 3000))
        }
        assertFalse(unfinishedCommand("type open"))
        assertFalse(unfinishedCommand("open Chrome"))
        assertEquals(900L, commandPauseMs("Cancel the task!", 10000))
    }

    @Test fun namedSensitiveTargetsRequireASeparateConfirmation() {
        for (label in listOf("Send", "Pay now", "Delete photo", "পাঠান", "भुगतान करें", "Buy now")) {
            assertTrue(label, VoicePolicy.needsTapConfirmation(label))
        }
        assertFalse(VoicePolicy.needsTapConfirmation("Sender"))
        assertEquals("confirm tap", VoicePolicy.action("চাপ নিশ্চিত করো।"))
        assertFalse(VoicePolicy.action("yes") == "confirm tap")
        assertFalse(VoicePolicy.action("type confirm tap") == "confirm tap")
    }

    @Test fun browserNamesAreExactAcrossScripts() {
        assertEquals("chrome", VoicePolicy.chromeName("ক্রোম"))
        assertEquals("chrome", VoicePolicy.chromeName("क्रोम"))
        assertEquals("ক্রোমবিটা", VoicePolicy.chromeName("ক্রোমবিটা"))
    }
}
