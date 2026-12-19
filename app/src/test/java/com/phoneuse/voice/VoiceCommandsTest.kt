package com.phoneuse.voice

import com.phoneuse.app.VoiceLanguage
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class VoiceCommandsTest {
    @Test fun explicitVoiceLanguagesOverridePhoneLocale() {
        assertEquals("bn-IN", speechLanguageTag(VoiceLanguage.BENGALI, Locale.US))
        assertEquals("en-US", speechLanguageTag(VoiceLanguage.ENGLISH, Locale.KOREA))
        assertEquals("hi-IN", speechLanguageTag(VoiceLanguage.HINDI, Locale.US))
    }

    @Test fun onlyStandaloneCommandsEndTheSession() {
        for (s in listOf("থামো।", " Stop! ", "रुको।")) assertTrue(isEndVoice(s))
        for (s in listOf("stop the music", "গান থামাও", "बस स्टॉप")) assertFalse(isEndVoice(s))
    }
}
