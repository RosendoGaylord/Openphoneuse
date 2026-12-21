package com.phoneuse.agent

import org.junit.Assert.*
import org.junit.Test

class PhoneWorkflowTest {
    @Test fun installedAndSupportedOnly() {
        val available = setOf("com.adobe.reader", "other.editor", "random")
        fun pdf(skip: Set<String>, preferred: String?) = PhoneWorkflow.candidates(
            "pdf", available, setOf("other.editor", "absent"), skip, preferred)
        assertEquals(listOf("com.adobe.reader", "other.editor"), pdf(emptySet(), "random"))
        assertEquals("other.editor", pdf(emptySet(), "other.editor").first())
        assertEquals(listOf("other.editor"), pdf(setOf("com.adobe.reader"), "com.adobe.reader"))
    }

    @Test fun helpUsesOnlyKnownAssistantsAndFixedQuestions() {
        val apps = setOf("com.openai.chatgpt", "untrusted")
        assertEquals(listOf("com.openai.chatgpt"),
            PhoneWorkflow.candidates("assistant", apps, apps, emptySet(), "untrusted"))
        assertNull(PhoneWorkflow.question("assistant"))
        assertNull(PhoneWorkflow.question("pdf private document"))
        for (task in PhoneWorkflow.apps.keys - "assistant") assertNotNull(PhoneWorkflow.question(task))
    }

    @Test fun returnStackAndFailureBudgetArePerRun() {
        val trail = AppTrail()
        trail.arrived("files", "acrobat", false)
        trail.arrived("acrobat", "helper", false)
        assertEquals("acrobat", trail.previous())
        trail.arrived("helper", "acrobat", true)
        assertEquals("files", trail.previous())
        trail.reject("pdf", "acrobat")
        assertTrue("acrobat" in trail.blocked("pdf"))
        assertTrue(trail.blocked("photo").isEmpty())
        repeat(12) { trail.attempt() }
        assertFalse(trail.canSwitch)
        assertTrue(AppTrail().canSwitch)
    }
}
