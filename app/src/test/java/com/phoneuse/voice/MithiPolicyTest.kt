package com.phoneuse.voice

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class MithiPolicyTest {
    @Test fun allAdvertisedPreviewLanguagesRouteCorrectly() {
        assertEquals(11, MithiPolicy.languages.size)
        MithiPolicy.languages.forEach {
            assertEquals(it.code, MithiPolicy.language(it.sample, Locale.forLanguageTag(it.code)))
        }
        assertEquals(listOf("charvi", "satvik"), MithiPolicy.voices.map { it.first })
    }

    @Test fun scriptsWinOverDeviceLanguageAndEnglishLoanWords() {
        assertEquals("bn", MithiPolicy.language("Flashlight চালু করো", Locale.US))
        assertEquals("hi", MithiPolicy.language("बैटरी कितनी है?", Locale.US))
        assertEquals("mr", MithiPolicy.language("नमस्कार", Locale.forLanguageTag("mr-IN")))
        assertEquals("en", MithiPolicy.language("Hello there", Locale.forLanguageTag("bn-IN")))
        assertNull(MithiPolicy.language("안녕하세요", Locale.US))
    }
}
