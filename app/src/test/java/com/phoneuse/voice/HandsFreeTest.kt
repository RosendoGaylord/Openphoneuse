package com.phoneuse.voice
import org.junit.Test
import org.junit.Assert.*

class HandsFreeTest {
    @Test fun wakeRequiresWholePhrase() {
        assertTrue(Spoken.wake("Hey, Luimas!", "Luimas"))
        assertTrue(Spoken.wake("Hey Lui Mas", "Luimas"))
        assertFalse(Spoken.wake("Hey Luimas", "Nova"))
        assertTrue(Spoken.wake("Hey Nova", "Nova"))
        assertFalse(Spoken.wake("Tell Luimas to stop","Luimas"))
        assertFalse(Spoken.wake("Hey Luimas open camera","Luimas"))
    }
    @Test fun returningToChatRequiresExplicitAppName() {
        assertTrue(Spoken.returnToChat("Go back to Luimas!"))
        assertTrue(Spoken.returnToChat("Open Lui Mas"))
        assertFalse(Spoken.returnToChat("back"))
        assertFalse(Spoken.returnToChat("why did you return to Luimas"))
        assertFalse(Spoken.returnToChat("search Luimas"))
    }
    @Test fun explicitTargets() {
        assertEquals(5,Spoken.number("five"))
        assertEquals(14,Spoken.number("14"))
        assertTrue(Spoken.selection.matches("long press 12"))
        assertFalse(Spoken.selection.matches("don't tap 2"))
    }

    @Test fun numbersCoverEveryVisibleControl() {
        for ((word, n) in listOf("three" to 3, "fourteen" to 14, "twenty one" to 21,
            "fifty-nine" to 59, "sixty" to 60, "তিন" to 3, "১২" to 12, "तीन" to 3, "३" to 3)) {
            val match = requireNotNull(Spoken.selection.matchEntire("click number $word"))
            assertEquals(n, Spoken.number(match.groupValues[2]))
        }
        assertFalse(Spoken.selection.matches("click number three and confirm"))
        assertFalse(Spoken.selection.matches("click number sixty one"))
    }

    @Test fun localTapAndWakeAreWholePhrases() {
        assertEquals("click number তিন", VoicePolicy.action("তিন নম্বর ক্লিক করো"))
        assertEquals("click number ३", VoicePolicy.action("नंबर ३ दबाओ"))
        assertEquals("type click number three", VoicePolicy.action("Type click number three"))
        assertTrue(Spoken.wake("Hey,   Lui Mas!", "Luimas"))
        assertFalse(Spoken.wake("Luimas, delete that", "Luimas"))
    }
}
