package com.phoneuse.livevoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveVoiceCoreTest {

    @Test
    fun speechEvidenceNeedsFourOfFiveFrames() {
        val ev = SpeechEvidence()
        assertFalse(ev.accept(true, protectedLaunch = false))
        assertFalse(ev.accept(true, protectedLaunch = false))
        assertFalse(ev.accept(false, protectedLaunch = false))
        assertFalse(ev.accept(true, protectedLaunch = false))
        assertTrue(ev.accept(true, protectedLaunch = false))
    }

    @Test
    fun liveReplyGateDropsLateOutputAfterInterrupt() {
        val gate = LiveReplyGate()
        assertTrue(gate.acceptOutput(1_000L))
        gate.interrupt(1_100L)
        assertTrue(gate.discard(1_500L))
        assertFalse(gate.acceptOutput(1_500L))
        assertFalse(gate.discard(3_000L))
        assertTrue(gate.acceptOutput(3_000L))
    }

    @Test
    fun launchWindowAndCloudVoiceGateWork() {
        val w = LaunchWindow()
        w.armAt(1_000L)
        assertTrue(w.suppressAt(2_000L))
        w.confirmAt(2_000L)
        assertFalse(w.suppressAt(2_100L))
        assertTrue(w.suppressAt(2_600L))
        assertFalse(w.suppressAt(3_500L))

        val ownerA = Any()
        val ownerB = Any()
        val gate = CloudVoiceGate()
        assertTrue(gate.allowsLocal())
        gate.claim(ownerA)
        assertFalse(gate.allowsLocal())
        assertTrue(gate.allowsFeedback(ownerA))
        gate.claim(ownerB)
        assertFalse(gate.allowsFeedback(ownerA))
        gate.release(ownerA)
        gate.release(ownerB)
        assertTrue(gate.allowsLocal())
    }

    @Test
    fun speechSilenceMatchesEnglishHindiAndBengali() {
        assertTrue(SpeechSilence.matches("stop speaking"))
        assertTrue(SpeechSilence.matches("चुप हो जाओ"))
        assertTrue(SpeechSilence.matches("চুপ করো"))
        assertTrue(SpeechSilence.matches("luimas কথা বন্ধ করো"))
        assertFalse(SpeechSilence.matches("open youtube and play music"))
    }

    @Test
    fun universalLanguageRouterDetectsIndicAndBanglish() {
        assertEquals("bn", UniversalLanguageRouter.detectLanguageCode("কেমন আছো বন্ধু"))
        assertEquals("bn", UniversalLanguageRouter.detectLanguageCode("ami ekhon bhalo ache"))
        assertEquals("hi", UniversalLanguageRouter.detectLanguageCode("नमस्ते भाई कैसे हो"))
        assertEquals("ne", UniversalLanguageRouter.detectLanguageCode("तिमी कस्तो छौ साथी"))
        assertEquals("ko", UniversalLanguageRouter.detectLanguageCode("안녕하세요"))
        assertEquals("en", UniversalLanguageRouter.detectLanguageCode("open settings", "auto"))
    }

    @Test
    fun geminiModelDiscoveryRanksLiveAndSearchModels() {
        val body = """
            {
              "models": [
                {"name": "models/gemini-2.5-flash", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3.8-live", "supportedGenerationMethods": ["bidiGenerateContent"]},
                {"name": "models/gemini-2.5-flash-native-audio-preview-12-2025", "supportedGenerationMethods": ["bidiGenerateContent"]},
                {"name": "models/gemini-4-hydrogen", "supportedGenerationMethods": ["generateContent"]}
              ]
            }
        """.trimIndent()
        val cat = GeminiModelDiscovery.parse(body)
        assertEquals("gemini-3.8-live", cat.live.first())
        assertEquals("gemini-4-hydrogen", cat.search.first())
    }

    @Test
    fun voiceDrainCosineGainEndsAtZero() {
        assertEquals(1f, VoiceDrain.gain(0), 0.001f)
        assertEquals(0f, VoiceDrain.gain(12), 0.001f)
    }
}
