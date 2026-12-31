package com.phoneuse.screenintel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class MistakeRuleEngineTest {

    private class InMemoryStorage : MistakeRuleEngine.RuleStorage {
        var data: String? = null
        override fun read(): String? = data
        override fun write(value: String) { data = value }
    }

    private lateinit var store: InMemoryStorage

    @Before
    fun setUp() {
        store = InMemoryStorage()
        MistakeRuleEngine.clearForTest(store)
    }

    @Test
    fun englishContrastPersistsAndVetoesWrongControl() {
        MistakeRuleEngine.recordUiAction(
            appPkg = "com.example.shop",
            toolName = "tap",
            userGoal = "checkout",
            nodeId = "n1",
            resolvedLabel = "Cancel",
            shortResId = "btn_cancel",
            xNorm = 0.2f,
            yNorm = 0.8f,
            preDigestHash = "h1",
            preClickSeq = 1L,
            nowMs = 1_000L,
        )
        val rule = MistakeRuleEngine.detectAndLearnCorrection(
            utterance = "not cancel, click continue",
            activeAppPkg = "com.example.shop",
            nowMs = 2_000L,
        )
        assertNotNull(rule)
        assertEquals("cancel", rule?.forbiddenLabel)
        assertEquals("continue", rule?.preferredTarget)

        val wrongScore = MistakeRuleEngine.scoreAdjustment(
            "com.example.shop",
            "checkout",
            SimpleNodeRef("Cancel", "com.example.shop:id/btn_cancel", 0.2f, 0.8f),
        )
        val rightScore = MistakeRuleEngine.scoreAdjustment(
            "com.example.shop",
            "checkout",
            SimpleNodeRef("Continue", "com.example.shop:id/btn_continue", 0.8f, 0.8f),
        )
        assertEquals(MistakeRuleEngine.HARD_VETO_SCORE, wrongScore)
        assertEquals(MistakeRuleEngine.PREFERRED_BOOST_SCORE, rightScore)

        // Reload from storage confirms persistence.
        MistakeRuleEngine.clearForTest(store)
        assertEquals(1, MistakeRuleEngine.getRulesSnapshot().size)
    }

    @Test
    fun bengaliContrastLearnsRule() {
        MistakeRuleEngine.recordUiAction(
            appPkg = "com.example.app",
            toolName = "tap",
            userGoal = "settings",
            nodeId = "n2",
            resolvedLabel = "ডিলিট",
            shortResId = "btn_del",
            xNorm = 0.3f,
            yNorm = 0.5f,
            preDigestHash = "h2",
            preClickSeq = 2L,
            nowMs = 1_000L,
        )
        val rule = MistakeRuleEngine.detectAndLearnCorrection(
            utterance = "ডিলিট না, সেভ ক্লিক করো",
            activeAppPkg = "com.example.app",
            nowMs = 2_000L,
        )
        assertNotNull(rule)
        assertEquals("ডিলিট", rule?.forbiddenLabel)
        assertEquals("সেভ", rule?.preferredTarget)
    }

    @Test
    fun redirectNeverAuthorizesSendAction() {
        MistakeRuleEngine.saveRule(
            appPackage = "com.whatsapp",
            userGoal = "open chat",
            wrongTarget = "archive",
            correctTarget = "send",
        )
        assertNull(MistakeRuleEngine.redirectQuery("com.whatsapp", "open chat"))
    }
}
