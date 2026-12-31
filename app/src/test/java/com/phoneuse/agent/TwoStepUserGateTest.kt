package com.phoneuse.agent

import com.phoneuse.risk.RiskCategory
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TwoStepUserGateTest {

    private class QueueGate(private val answers: MutableList<Boolean>) : UserGate {
        val prompts = mutableListOf<String>()
        override suspend fun confirm(category: RiskCategory, summary: String): Boolean {
            prompts.add(summary)
            return answers.removeFirst()
        }
        override suspend fun ask(question: String, options: List<String>): String = ""
        override suspend fun handToUser(reason: String) = Unit
    }

    @Test
    fun offDefaultsToSingleStep() = runTest {
        val inner = QueueGate(mutableListOf(true))
        val gate = TwoStepUserGate(inner)
        assertTrue(gate.confirm(RiskCategory.MONEY, "Pay \$10"))
        assertEquals(1, inner.prompts.size)
    }

    @Test
    fun step1NoStopsImmediatelyWithoutStep2() = runTest {
        val inner = QueueGate(mutableListOf(false))
        val gate = TwoStepUserGate(inner, twoStepPayments = { true })
        assertFalse(gate.confirm(RiskCategory.MONEY, "Pay \$10"))
        assertEquals(1, inner.prompts.size)
        assertTrue(inner.prompts[0].startsWith("Step 1 of 2"))
    }

    @Test
    fun step1YesStep2NoDeniesExecution() = runTest {
        val inner = QueueGate(mutableListOf(true, false))
        val gate = TwoStepUserGate(inner, twoStepDelete = { true })
        assertFalse(gate.confirm(RiskCategory.DELETE, "Delete all alarms"))
        assertEquals(2, inner.prompts.size)
        assertTrue(inner.prompts[0].startsWith("Step 1 of 2"))
        assertTrue(inner.prompts[1].startsWith("Step 2 of 2"))
    }

    @Test
    fun bothYesAllowsPaymentDeleteAndPassword() = runTest {
        for (cat in listOf(RiskCategory.MONEY, RiskCategory.DELETE, RiskCategory.SECURITY)) {
            val inner = QueueGate(mutableListOf(true, true))
            val gate = TwoStepUserGate(
                inner,
                twoStepPayments = { true },
                twoStepDelete = { true },
                twoStepPasswords = { true },
            )
            assertTrue(gate.confirm(cat, "Action"))
            assertEquals(2, inner.prompts.size)
        }
    }

    @Test
    fun nonTwoStepCategoryStaysSingleStep() = runTest {
        val inner = QueueGate(mutableListOf(true))
        val gate = TwoStepUserGate(inner, twoStepPayments = { true }, twoStepDelete = { true })
        assertTrue(gate.confirm(RiskCategory.CHANGE, "Set alarm"))
        assertEquals(1, inner.prompts.size)
    }
}
