package com.phoneuse.voice

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class KokoroPolicyTest {
    @Test fun englishOnly() {
        assertTrue(KokoroPolicy.supported("Turn on the flashlight.", Locale.US))
        assertFalse(KokoroPolicy.supported("ফ্ল্যাশলাইট চালু করো", Locale.US))
        assertFalse(KokoroPolicy.supported("Turn on the flashlight.", Locale.forLanguageTag("bn-IN")))
        assertFalse(KokoroPolicy.supported("Flashlight चालू करो", Locale.US))
    }

    @Test fun onlyPinnedArchivePathsAreExtracted() {
        val root = "kokoro-int8-multi-lang-v1_0/"
        assertEquals("model.onnx", KokoroPolicy.destination(root + "model.int8.onnx"))
        assertNull(KokoroPolicy.destination(root + "../model.int8.onnx"))
        assertNull(KokoroPolicy.destination("other/voices.bin"))
        assertNull(KokoroPolicy.destination(root + "dict/test"))
    }

    @Test fun chunksPreserveWordsAndBoundInferenceLength() {
        val input = "Hello Luimas. This is a longer test. ".repeat(20).trim()
        val chunks = KokoroPolicy.chunks(input, 80)
        assertTrue(chunks.all { it.length <= 80 && it.isNotBlank() })
        assertEquals(input, chunks.joinToString(" "))
        assertEquals(listOf("Hello"), KokoroPolicy.chunks("Hello"))
        assertEquals(listOf(3, 2, 11, 16), KokoroPolicy.voices.map { it.id })
    }
}
