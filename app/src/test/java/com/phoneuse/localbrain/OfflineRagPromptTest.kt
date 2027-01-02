package com.phoneuse.localbrain

import com.phoneuse.knowledge.VisualBrief
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineRagPromptTest {

    @Test
    fun fallsBackToPlainPromptWhenOfflineOrEmpty() {
        assertEquals("What is gravity?", OfflineRagPrompt.build("What is gravity?", null))
        val empty = VisualBrief("x", "x", "", "", emptyList())
        assertEquals("Hi", OfflineRagPrompt.build("Hi", empty))
    }

    @Test
    fun groundsPromptWithLiveFactsAndSources() {
        val brief = VisualBrief(
            topic = "OnePlus 12R",
            title = "OnePlus 12R",
            subtitle = "2024 smartphone",
            summary = "Snapdragon 8 Gen 2 phone.",
            bullets = listOf("Features Snapdragon 8 Gen 2 chipset.", "Has 100W fast charging."),
            platforms = listOf("Wikipedia (en)", "Wikidata"),
        )
        val prompt = OfflineRagPrompt.build("OnePlus 12R features?", brief)
        assertTrue(prompt.contains("Wikipedia (en), Wikidata"))
        assertTrue(prompt.contains("Snapdragon 8 Gen 2"))
        assertTrue(prompt.contains("User question: OnePlus 12R features?"))
    }
}
