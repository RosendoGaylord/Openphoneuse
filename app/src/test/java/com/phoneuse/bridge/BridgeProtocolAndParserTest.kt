package com.phoneuse.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeProtocolAndParserTest {

    @Test
    fun parsesValidOpenAppCommand() {
        val raw = """
            {
              "protocol": "LUIMAS_V1",
              "task_id": "test_001",
              "action": "open_app",
              "parameters": {
                "package": "com.android.settings"
              }
            }
        """.trimIndent()

        val result = CommandParser.parseSingle(raw)
        assertTrue(result is CommandParseResult.Success)
        val ok = result as CommandParseResult.Success
        assertEquals("test_001", ok.command.taskId)
        assertEquals(BridgeAction.OPEN_APP, ok.action)
    }

    @Test
    fun extractsCommandFromFencedJsonBlockInAssistantProse() {
        val text = """
            Sure, I'll open Android Settings for you.
            ```json
            {"protocol":"LUIMAS_V1","task_id":"t_42","action":"scroll","parameters":{"direction":"down","amount":1}}
            ```
            Let me know what appears.
        """.trimIndent()

        val result = CommandParser.parseFirst(text)
        assertTrue(result is CommandParseResult.Success)
        assertEquals(BridgeAction.SCROLL, (result as CommandParseResult.Success).action)
    }

    @Test
    fun extractsBalancedInlineCommand() {
        val text = """Execute this: {"protocol":"LUIMAS_V1","task_id":"t_inline","action":"noop","parameters":{"reason":"ok"}} done."""
        val result = CommandParser.parseFirst(text)
        assertTrue(result is CommandParseResult.Success)
        assertEquals("t_inline", (result as CommandParseResult.Success).command.taskId)
    }

    @Test
    fun ignoresPlainProseAndNonProtocolJson() {
        assertTrue(CommandParser.parseFirst("Hello! Settings are on your home screen.") is CommandParseResult.NotFound)
        assertTrue(CommandParser.parseFirst("""{"foo":"bar"}""") is CommandParseResult.NotFound)
    }

    @Test
    fun rejectsUnknownTopLevelFieldsAndUnknownParameters() {
        val extraTop = """{"protocol":"LUIMAS_V1","task_id":"t1","action":"back","parameters":{},"evil":true}"""
        val res1 = CommandParser.parseSingle(extraTop)
        assertTrue(res1 is CommandParseResult.Rejected)

        val extraParam = """{"protocol":"LUIMAS_V1","task_id":"t2","action":"open_app","parameters":{"package":"com.android.settings","cmd":"id"}}"""
        val res2 = CommandParser.parseSingle(extraParam)
        assertTrue(res2 is CommandParseResult.Rejected)
        assertEquals("UNKNOWN_PARAMETER", (res2 as CommandParseResult.Rejected).errorCode)
    }

    @Test
    fun forbidsShellAndUnrestrictedSystemActions() {
        for (bad in listOf("shell", "exec", "sh", "bash", "adb", "su", "install_apk", "uninstall_app")) {
            val raw = """{"protocol":"LUIMAS_V1","task_id":"t_bad","action":"$bad","parameters":{}}"""
            val res = CommandParser.parseSingle(raw)
            assertTrue("Expected rejection for $bad", res is CommandParseResult.Rejected)
            assertEquals("FORBIDDEN_ACTION", (res as CommandParseResult.Rejected).errorCode)
        }
    }

    @Test
    fun rejectsUnsupportedProtocolAndInvalidBounds() {
        val wrongProto = """{"protocol":"LUIMAS_V2","task_id":"t1","action":"back","parameters":{}}"""
        assertEquals("UNSUPPORTED_PROTOCOL", (CommandParser.parseSingle(wrongProto) as CommandParseResult.Rejected).errorCode)

        val badWait = """{"protocol":"LUIMAS_V1","task_id":"t2","action":"wait","parameters":{"duration_ms":99999}}"""
        assertEquals("INVALID_DURATION", (CommandParser.parseSingle(badWait) as CommandParseResult.Rejected).errorCode)

        val badPkg = """{"protocol":"LUIMAS_V1","task_id":"t3","action":"open_app","parameters":{"package":"not a pkg; rm -rf /"}}"""
        assertEquals("INVALID_PACKAGE", (CommandParser.parseSingle(badPkg) as CommandParseResult.Rejected).errorCode)

        val badCoords = """{"protocol":"LUIMAS_V1","task_id":"t4","action":"tap","parameters":{"x":-5,"y":100}}"""
        assertEquals("INVALID_COORDS", (CommandParser.parseSingle(badCoords) as CommandParseResult.Rejected).errorCode)
    }

    @Test
    fun resultSerializesToExpectedJson() {
        val json = BridgeResult.success("test_001", "Android Settings opened", ExecutionBackend.ACCESSIBILITY, verified = true).toJson()
        assertTrue(json.contains("\"protocol\":\"LUIMAS_V1\""))
        assertTrue(json.contains("\"task_id\":\"test_001\""))
        assertTrue(json.contains("\"status\":\"success\""))
        assertTrue(json.contains("\"verified\":true"))
    }
}
