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
}
