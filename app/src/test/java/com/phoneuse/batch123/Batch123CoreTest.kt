package com.phoneuse.batch123

import com.phoneuse.capabilities.ContactsAndCommsHub
import com.phoneuse.capabilities.MacroHub
import com.phoneuse.livevoice.LivePhoneTools
import com.phoneuse.overlay.CursorIdle
import com.phoneuse.screenintel.SpokenNumberNormalizer
import com.phoneuse.screenintel.VisibleVoiceTap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Batch123CoreTest {

    @Test
    fun cursorIdlePhaseRemainsFiniteAndResets() {
        val idle = CursorIdle()
        idle.move(1000L, 120L)
        val duringMove = idle.angle(1050L)
        val afterRest = idle.angle(2000L)
        assertTrue(duringMove.isFinite())
        assertTrue(afterRest.isFinite())
        idle.reset()
        assertTrue(idle.angle(0L).isFinite())
    }

    @Test
    fun spokenNumberNormalizerHandlesEnHiBn() {
        assertEquals("3", SpokenNumberNormalizer.normalizeDigits("৩"))
        assertEquals("42", SpokenNumberNormalizer.normalizeDigits("৪२"))
        assertEquals(3, SpokenNumberNormalizer.parseSingleInt("তিন"))
        assertEquals(5, SpokenNumberNormalizer.parseSingleInt("paanch"))
        assertEquals(24, SpokenNumberNormalizer.parseSingleInt("twenty four"))
        assertEquals("+918609771126", SpokenNumberNormalizer.extractPhoneDigits("plus 91 8609771126"))
        assertEquals("9988", SpokenNumberNormalizer.extractPhoneDigits("double nine double eight"))
    }

    @Test
    fun visibleVoiceTapParsesMultilingualCommands() {
        val showEn = VisibleVoiceTap.parseCommand("show numbers")
        assertNotNull(showEn)
        assertNull(showEn!!.number)

        val showBn = VisibleVoiceTap.parseCommand("নাম্বার দেখাও")
        assertNotNull(showBn)
        assertNull(showBn!!.number)

        val tapEn = VisibleVoiceTap.parseCommand("tap number three")
        assertEquals(3, tapEn?.number)

        val tapBn = VisibleVoiceTap.parseCommand("নাম্বার ৩ ক্লিক করো")
        assertEquals(3, tapBn?.number)

        val hide = VisibleVoiceTap.parseCommand("hide numbers")
        assertTrue(hide?.clear == true)
    }

    @Test
    fun macroHubAndContactsMatchCleanly() {
        assertNotNull(MacroHub.matchByQuery("turn on focus mode"))
        assertNotNull(MacroHub.matchByQuery("ফোকাস মোড"))
        assertNotNull(MacroHub.matchByQuery("night mode"))
        assertEquals("মা", ContactsAndCommsHub.canonicalAliasKey("  মা! "))
        assertEquals("mom", ContactsAndCommsHub.canonicalAliasKey("Mom "))
    }

    @Test
    fun livePhoneToolsIncludesAllNewBatch123Tools() {
        val decls = LivePhoneTools.declarationsJson()
        val names = decls.map { it.toString() }
        assertTrue(decls.size >= 25)
        for (expected in listOf(
            "\"show_numbers\"", "\"tap_number\"", "\"hide_numbers\"",
            "\"system_setting\"", "\"window_control\"",
            "\"save_contact_alias\"", "\"find_contact\"", "\"dial_contact\"",
            "\"list_macros\"", "\"run_macro\"",
            "\"toggle_ai_cursor\"", "\"toggle_floating_companion\"",
        )) {
            assertTrue("Missing tool $expected", names.any { it.contains(expected) })
        }
    }
}
