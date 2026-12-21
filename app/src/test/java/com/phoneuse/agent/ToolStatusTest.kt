package com.phoneuse.agent

import com.phoneuse.phone.PhoneOutcome
import com.phoneuse.phone.PhoneReply
import org.junit.Assert.assertEquals
import org.junit.Test

class ToolStatusTest {
    @Test fun statusDependsOnFactsNotTranslatedText() {
        for (text in listOf("요청함", "অনুমতি প্রয়োজন", "हो गया", "SUCCESS")) {
            assertEquals(ToolStatus.SUCCESS, PhoneReply.Ok(text, outcome = PhoneOutcome.alarmVerified).statusForModel())
            assertEquals(ToolStatus.ACTION_REQUESTED, PhoneReply.Ok(text, outcome = PhoneOutcome.alarmRequested).statusForModel())
            assertEquals(ToolStatus.ACTION_REQUESTED, PhoneReply.Ok(text, outcome = PhoneOutcome.timerRequested).statusForModel())
            assertEquals(ToolStatus.VERIFICATION_FAILED, PhoneReply.Ok(text, outcome = PhoneOutcome.alarmVerificationFailed).statusForModel())
            assertEquals(ToolStatus.FAILED, PhoneReply.Failed(text).statusForModel())
        }
        assertEquals(ToolStatus.CANCELLED, PhoneReply.Cancelled.statusForModel())
    }

    @Test fun permissionDoesNotRequireANewCardOrChangeRawOutput() {
        val result = ToolResult("OK", null, null, null, fact = ActionFact.Permission)
        assertEquals("""{"status":"PERMISSION_REQUIRED"}""" + "\nOK", result.outputForModel())
        assertEquals("OK", result.output)
        assertEquals("OK", result.copy(fact = ActionFact.Read).outputForModel())
    }
}
