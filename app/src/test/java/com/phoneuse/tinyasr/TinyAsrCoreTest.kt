package com.phoneuse.tinyasr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TinyAsrCoreTest {

    @Test
    fun featuredPacksContainEnglishHindiAndBengaliFirst() {
        val packs = TinyAsrCatalog.buildPacks(TinyAsrCatalog.DEFAULT_ENTRIES)
        val featured = packs.filter { it.featured }.map { it.code }
        assertEquals(listOf("en", "hi", "bn"), featured)
        assertTrue(packs.size >= 10)
    }

    @Test
    fun modelsJsonResolverHonorsVersionAndSkipsHelpers() {
        val raw = """
            [
              {"languages":["tinylid"],"model":"https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/tinylid.bin.gz","version":10},
              {"languages":["bn"],"model":"https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/bn.tzf.gz","version":10},
              {"languages":["bn"],"model":"https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/bn-v12.tzf.gz","version":12},
              {"languages":["hi","mr"],"model":"https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/hi-mr-ur.tzf.gz","version":10}
            ]
        """.trimIndent()
        val parsed = TinyAsrCatalog.parseModelsJson(raw)
        val resolved = TinyAsrCatalog.resolve(parsed, libVersion = 10)
        assertFalse("tinylid" in resolved)
        assertEquals("bn.tzf", resolved["bn"]?.fileName)
        assertEquals("hi-mr-ur.tzf", resolved["hi"]?.fileName)
        assertEquals("hi-mr-ur.tzf", resolved["mr"]?.fileName)
    }

    @Test
    fun sharedModelFileIsOnlyDeletedWhenNoKeptLanguageUsesIt() {
        val resolved = TinyAsrCatalog.resolve(TinyAsrCatalog.DEFAULT_ENTRIES)
        assertFalse(TinyAsrCatalog.canDeleteFile("hi-mr-ur.tzf", setOf("hi", "mr"), "hi", resolved))
        assertTrue(TinyAsrCatalog.canDeleteFile("hi-mr-ur.tzf", setOf("hi", "bn"), "hi", resolved))
        assertTrue(TinyAsrCatalog.canDeleteFile("bn.tzf", setOf("hi", "bn"), "bn", resolved))
    }

    @Test
    fun eventParserJoinsCommitPartialAndReplaceEvents() {
        val json = """
            [
              {"type":"commit","words":[{"text":"নমস্কার"},{"text":"বন্ধু,"}]},
              {"type":"partial","open":[{"text":"কেমন"}],"tail":[{"text":"আছো"}]}
            ]
        """.trimIndent()
        val parsed = TinyAsrEventParser.parseEvents(json)
        assertEquals("নমস্কার বন্ধু,", parsed.committedDelta)
        assertEquals("কেমন আছো", parsed.partial)
        val rep = TinyAsrEventParser.parseEvents("""[{"type":"replace","words":[{"text":"Hello"},{"text":"world."}]}]""")
        assertEquals("Hello world.", rep.replacement)
    }
}
