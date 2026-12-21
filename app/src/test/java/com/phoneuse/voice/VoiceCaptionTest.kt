package com.phoneuse.voice

import org.junit.Assert.*
import org.junit.Test

class VoiceCaptionTest {
    @Test fun previewAndFinalResultAreSeparate() {
        val partial = VoiceCaption.command("  Turn on   the flash ")
        assertEquals("Turn on the flash", partial.live("Listening"))
        val command = VoiceCaption.command("Turn on the flashlight")
        assertEquals("Thinking… · Turn on the flashlight", command.live("Thinking"))
        assertEquals("Working… · Turn on the flashlight", command.live("Working"))
        assertEquals("Flashlight is on", VoiceCaption.result("Flashlight is on").live("Speaking"))
        assertEquals("Listening…", VoiceCaption().live("Listening"))
        assertNull(command.live(""))
        assertNull(command.live("Paused"))
        assertNull(command.live("Standby · Luimas"))
    }

    @Test fun longTranscriptIsBoundedWithoutSplittingSurrogatePairs() {
        val text = "a".repeat(179) + "😀" + "b".repeat(100)
        val actual = VoiceCaption.command(text).text
        assertEquals("a".repeat(179) + "…", actual)
    }

    @Test fun captionFollowsRobotAndStaysInsideAvailableScreen() {
        assertEquals(100 to 163, captionPosition(400, 700, 120, 100, 60, 200, 50, 3))
        assertEquals(-100 to 577, captionPosition(400, 700, -130, 630, 60, 200, 50, 3))
        assertEquals(0 to 0, captionPosition(160, 40, 20, 35, 60, 160, 40, 3))
    }
}
