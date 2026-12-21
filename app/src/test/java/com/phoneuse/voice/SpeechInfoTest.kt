package com.phoneuse.voice

import com.phoneuse.app.VoiceLanguage
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class SpeechInfoTest {
    private val google = VoiceEngine.Service("com.google.android.googlequicksearchbox", "speech")
    private val info = SpeechInfo(google, "en-IN", connected = true, switching = false)

    @Test fun regionalChoicesKeepUsPreferencesAndIndianEnglishSeparate() {
        assertEquals("en-IN", speechLanguageTag(VoiceLanguage.ENGLISH_INDIA, Locale.US))
        assertEquals("en-US", speechLanguageTag(VoiceLanguage.valueOf("ENGLISH"), Locale("en", "IN")))
        assertEquals("bn-IN", speechLanguageTag(VoiceLanguage.BENGALI, Locale.US))
        assertEquals("hi-IN", speechLanguageTag(VoiceLanguage.HINDI, Locale.US))
        assertTrue(speechLocale("en-US").contains("US"))
        assertTrue(speechLocale("en-IN").contains("India"))
        assertTrue(speechLocale("en").contains("unknown"))
    }

    @Test fun switchListRespectsChosenEnglish() {
        assertEquals(listOf("en-US", "hi-IN", "bn-IN"), switchLanguages("en-US"))
        assertEquals(listOf("en-IN", "hi-IN", "bn-IN"), switchLanguages("bn-IN"))
    }

    @Test fun detectedLanguageDoesNotOverrideRequestedLanguage() {
        val reports = SpeechReports()
        val key = reports.begin(info)
        assertNull(reports.snapshot.value.active?.detected)
        reports.language(key, "en")
        assertEquals("en", reports.snapshot.value.active?.detected)
        reports.language(key, "en-us")
        assertEquals("en-US", reports.snapshot.value.active?.detected)
        assertEquals("en-IN", reports.snapshot.value.active?.requested)
        reports.language(key, "spoof\ntext")
        assertEquals("en-US", reports.snapshot.value.active?.detected)
    }

    @Test fun missingScoresStayUnknownAndLastResultSurvivesRelisten() {
        val reports = SpeechReports()
        val key = reports.begin(info)
        for (value in listOf(-1f, Float.NaN, 5f, null)) {
            reports.score(key, value)
            assertNull(reports.snapshot.value.active?.confidence)
        }
        reports.score(key, 0.866f)
        reports.end(key)
        val next = reports.begin(info)
        assertNull(reports.snapshot.value.active?.confidence)
        assertEquals(87, reports.snapshot.value.last?.confidence)
        reports.end(next, VoiceError.NO_MATCH)
        assertEquals(87, reports.snapshot.value.last?.confidence)
    }

    @Test fun staleAndBackgroundCallbacksCannotReplaceActiveMetadata() {
        val reports = SpeechReports()
        val first = reports.begin(info)
        val offline = info.copy(engine = VoiceEngine.OnDevice, requested = "bn-IN")
        val next = reports.begin(offline)
        reports.language(first, "hi-IN")
        reports.score(null, 1f)
        reports.end(first)
        assertEquals(offline, reports.snapshot.value.active)
        assertEquals("Offline · bn-IN", reports.snapshot.value.badge("Listening"))
        reports.end(next, VoiceError.LANGUAGE)
        assertNull(reports.snapshot.value.badge("Working"))
        assertEquals(VoiceError.LANGUAGE, reports.snapshot.value.last?.error)
    }

    @Test fun badgesStayHiddenDuringStandbyAndSpeech() {
        val state = SpeechSnapshot(active = info, last = info)
        assertTrue(state.badge("Listening")!!.contains("en-IN"))
        assertTrue(state.badge("Thinking")!!.contains("Google"))
        for (phase in listOf("Speaking", "Standby", "Paused", "")) assertNull(state.badge(phase))
    }
}
