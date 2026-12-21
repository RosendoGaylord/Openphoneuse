package com.phoneuse.voice

import org.junit.Assert.*
import org.junit.Test

class HandsFreeWorkflowTest {
    @Test fun approvalsAreSingleUseAndSpecificToOperation() {
        fun mail() = AlarmTicket("message", AlarmTicket.Kind.MAIL).apply { begin() }
        assertNull(mail().decide("approve help", "en"))
        assertNull(mail().decide("হ্যাঁ", "bn"))
        assertNull(mail().decide("do not confirm email", "en"))
        assertEquals(false, mail().decide("বাতিল", "bn"))
        val one = mail()
        assertEquals(true, one.decide("ইমেইল পাঠাও", "bn"))
        assertNull(one.decide("ইমেইল পাঠাও", "bn"))
        val help = AlarmTicket("question", AlarmTicket.Kind.HELP).apply { begin() }
        assertEquals(true, help.decide("मदद लो", "hi"))
    }

    @Test fun ambiguousOrSensitiveMailStaysOnTheManualCard() {
        assertTrue(AlarmTicket.canReadMail("a@example.org", "Meeting", "See you tomorrow"))
        assertFalse(AlarmTicket.canReadMail("a@example.org,b@example.org", "", "Hello"))
        assertFalse(AlarmTicket.canReadMail("a@example.org", "OTP", "secret"))
        assertFalse(AlarmTicket.canReadMail("a@example.org", "", "১২৩৪৫৬"))
        assertFalse(AlarmTicket.canReadMail("a@example.org", "", "x".repeat(601)))
    }

    @Test fun screenCommandsAndChanges() {
        assertEquals("screen overview", VoicePolicy.action("স্ক্রিনে কী কী আছে?"))
        assertEquals("read controls", VoicePolicy.action("बटन बताओ"))
        assertEquals("scroll and read", VoicePolicy.action("Scroll down and read."))
        val spoken = PageSpeech.describe("Test", listOf("Title", "Save"), listOf("Save", "Save"), true, true, "bn-IN")
        assertEquals("Test. বাটন · Save. স্ক্রল করা যায়", spoken)
        assertEquals(listOf("new"), PageSpeech.newLabels(listOf("old"), listOf("old", "new", "new")))
        assertTrue(PageSpeech.newLabels(listOf("old"), listOf("old")).isEmpty())
    }

    @Test fun onlyExplicitNonemptyNotes() {
        assertEquals("Buy Tea", PageSpeech.note("Save a text note: Buy Tea"))
        assertEquals("কাল দেখা হবে", PageSpeech.note("নোট সেভ করো কাল দেখা হবে"))
        assertNull(PageSpeech.note("নোট সেভ করো"))
        assertNull(PageSpeech.note("type save text note hello"))
        assertNull(PageSpeech.note("save text note " + "x".repeat(8001)))
    }
}
