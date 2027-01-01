package com.phoneuse.phasec

import com.phoneuse.livevoice.DEEPGRAM_VOICES
import com.phoneuse.livevoice.DeepgramTtsClient
import com.phoneuse.livevoice.FastMessagingPilot
import com.phoneuse.livevoice.LivePhoneTools
import com.phoneuse.localbrain.LocalLlmHub
import com.phoneuse.vision.ScreenVisionStreamer
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhaseCCoreTest {

    @Test
    fun deepgramSpeakUrlBuildsLinear16At24k() {
        val url = DeepgramTtsClient.buildSpeakUrl("aura-2-thalia-en", 24_000)
        assertTrue(url.contains("model=aura-2-thalia-en"))
        assertTrue(url.contains("encoding=linear16"))
        assertTrue(url.contains("sample_rate=24000"))
        assertTrue(url.contains("container=none"))
        assertTrue(DEEPGRAM_VOICES.any { it.id == "aura-asteria-en" })
    }

    @Test
    fun deepgramHybridRouterFallsBackForBengaliAndHindi() {
        assertFalse(DeepgramTtsClient.requiresNativeVoiceFallback("Hello, how are you?", "aura-2-thalia-en"))
        assertFalse(DeepgramTtsClient.requiresNativeVoiceFallback("Kemon acho bondhu?", "aura-2-thalia-en"))
        assertTrue(DeepgramTtsClient.requiresNativeVoiceFallback("আমি ভালো আছি!", "aura-2-thalia-en"))
        assertTrue(DeepgramTtsClient.requiresNativeVoiceFallback("मैं आपकी मदद कर सकता हूँ।", "aura-2-thalia-en"))
        assertTrue(DeepgramTtsClient.requiresNativeVoiceFallback("Hello আমি ready", "aura-2-thalia-en"))
        assertTrue(DeepgramTtsClient.requiresNativeVoiceFallback("こんにちは", "aura-2-thalia-en"))
        assertFalse(DeepgramTtsClient.requiresNativeVoiceFallback("こんにちは", "aura-2-ama-ja"))
    }

    @Test
    fun livePhoneToolsDeclarationsContainCoreTools() {
        val names = LivePhoneTools.declarationsJson()
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }
            .toSet()
        assertTrue("open_app" in names)
        assertTrue("tap_text" in names)
        assertTrue("type_text" in names)
        assertTrue("open_uri" in names)
        assertTrue("fast_whatsapp_message" in names)
        assertTrue("fast_sms" in names)
        assertTrue("compose_sms" in names)
        assertTrue("run_agent_task" in names)
        assertTrue("read_screen" in names)
        assertTrue("ocr_screen" in names)
        assertTrue("remember_mistake" in names)
        assertEquals("smsto:9876543210?body=Hello%20world", LivePhoneTools.buildSmsUri("98765 43210", "Hello world"))
    }

    @Test
    fun fastMessagingPilotParsesBanglishWhatsAppAndSms() {
        val wa = FastMessagingPilot.parseFastWhatsApp(
            "WhatsApp kholen 86097711 26 a number at message likhkar hay Tumi kemon acho reply karo",
        )
        assertEquals("whatsapp", wa?.channel)
        assertEquals("918609771126", wa?.recipient)
        assertEquals("hay Tumi kemon acho", wa?.message)
        assertEquals(
            "https://api.whatsapp.com/send?phone=918609771126&text=Hi%20there",
            FastMessagingPilot.buildWhatsAppUri("918609771126", "Hi there"),
        )

        val sms = FastMessagingPilot.parseFastSms("SMS 9876543210 saying I will be late")
        assertEquals("sms", sms?.channel)
        assertEquals("9876543210", sms?.recipient)
        assertEquals("I will be late", sms?.message)
    }

    @Test
    fun localLlmHubRanksFastestModelAndDetectsDeepQueries() {
        val picked = LocalLlmHub.pickFastestModel(listOf("llama3:8b", "qwen2.5:1.5b", "qwen2.5:0.5b"))
        assertEquals("qwen2.5:0.5b", picked)
        assertTrue(LocalLlmHub.isDeepTaskQuery("Explain how transformers work in detail"))
        assertTrue(LocalLlmHub.isDeepTaskQuery("বিস্তারিত ব্যাখ্যা করো"))
        assertFalse(LocalLlmHub.isDeepTaskQuery("open camera"))
    }

    @Test
    fun screenVisionDigestChangesWhenBytesChange() {
        val d1 = ScreenVisionStreamer.computeShortDigest(byteArrayOf(1, 2, 3, 4))
        val d2 = ScreenVisionStreamer.computeShortDigest(byteArrayOf(1, 2, 3, 4))
        val d3 = ScreenVisionStreamer.computeShortDigest(byteArrayOf(1, 2, 3, 5))
        assertEquals(16, d1.length)
        assertEquals(d1, d2)
        assertNotEquals(d1, d3)
    }
}
