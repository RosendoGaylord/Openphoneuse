package com.phoneuse.voice
import org.junit.Test
import org.junit.Assert.*

class HandsFreeTest {
    @Test fun wakeRequiresWholePhrase() {
        assertTrue(Spoken.wake("Hey, Nova!", "Nova"))
        assertFalse(Spoken.wake("Tell Nova to stop","Nova"))
        assertFalse(Spoken.wake("Hey Nova open camera","Nova"))
    }
    @Test fun returningToChatRequiresExplicitAppName() {
        assertTrue(Spoken.returnToChat("Go back to OpenPhoneUse!"))
        assertTrue(Spoken.returnToChat("Open Open Phone Use"))
        assertFalse(Spoken.returnToChat("back"))
        assertFalse(Spoken.returnToChat("why did you return to OpenPhoneUse"))
        assertFalse(Spoken.returnToChat("search OpenPhoneUse"))
    }
    @Test fun explicitTargets() {
        assertEquals(5,Spoken.number("five"))
        assertEquals(14,Spoken.number("14"))
        assertTrue(Spoken.selection.matches("long press 12"))
        assertFalse(Spoken.selection.matches("don't tap 2"))
    }
}
