package com.phoneuse.bridge

import com.phoneuse.bridge.shizuku.ShizukuCommandValidator
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuAndRecoveryTest {

    @Test
    fun allowlistsSafeShizukuCommands() {
        assertTrue(ShizukuCommandValidator.validate(listOf("wm", "size")) is ShizukuCommandValidator.Result.Allowed)
        assertTrue(ShizukuCommandValidator.validate(listOf("uiautomator", "dump", "/dev/tty")) is ShizukuCommandValidator.Result.Allowed)
        assertTrue(ShizukuCommandValidator.validate(listOf("screencap", "-p")) is ShizukuCommandValidator.Result.Allowed)
        assertTrue(ShizukuCommandValidator.validate(listOf("input", "tap", "540", "1200")) is ShizukuCommandValidator.Result.Allowed)
        assertTrue(ShizukuCommandValidator.validate(listOf("input", "swipe", "540", "1800", "540", "600", "350")) is ShizukuCommandValidator.Result.Allowed)
        assertTrue(ShizukuCommandValidator.validate(listOf("input", "keyevent", "4")) is ShizukuCommandValidator.Result.Allowed)
        assertTrue(ShizukuCommandValidator.validate(listOf("cmd", "package", "resolve-activity", "--brief", "com.android.settings")) is ShizukuCommandValidator.Result.Allowed)
        assertTrue(ShizukuCommandValidator.validate(listOf("am", "start", "-n", "com.android.settings/.Settings")) is ShizukuCommandValidator.Result.Allowed)
        assertTrue(ShizukuCommandValidator.validate(listOf("dumpsys", "activity", "activities")) is ShizukuCommandValidator.Result.Allowed)
        assertTrue(ShizukuCommandValidator.validate(listOf("dumpsys", "activity", "top")) is ShizukuCommandValidator.Result.Allowed)
        assertTrue(ShizukuCommandValidator.validate(listOf("uiautomator", "dump", "--compressed", "/data/local/tmp/luimas_ui.xml")) is ShizukuCommandValidator.Result.Allowed)
        assertTrue(ShizukuCommandValidator.validate(listOf("cat", "/data/local/tmp/luimas_ui.xml")) is ShizukuCommandValidator.Result.Allowed)
    }

    @Test
    fun deniesArbitraryOrDangerousShizukuCommands() {
        assertTrue(ShizukuCommandValidator.validate(listOf("sh", "-c", "id")) is ShizukuCommandValidator.Result.Denied)
        assertTrue(ShizukuCommandValidator.validate(listOf("rm", "-rf", "/sdcard/foo")) is ShizukuCommandValidator.Result.Denied)
        assertTrue(ShizukuCommandValidator.validate(listOf("pm", "uninstall", "com.example.app")) is ShizukuCommandValidator.Result.Denied)
        assertTrue(ShizukuCommandValidator.validate(listOf("monkey", "-p", "com.android.settings", "1")) is ShizukuCommandValidator.Result.Denied)
        assertTrue(ShizukuCommandValidator.validate(listOf("input", "text", "hello")) is ShizukuCommandValidator.Result.Denied)
        assertTrue(ShizukuCommandValidator.validate(listOf("input", "tap", "540;id", "100")) is ShizukuCommandValidator.Result.Denied)
        assertTrue(ShizukuCommandValidator.validate(listOf("am", "start", "-n", "com.foo/.Bar\nrm")) is ShizukuCommandValidator.Result.Denied)
        assertTrue(ShizukuCommandValidator.validate(listOf("input", "keyevent", "26")) is ShizukuCommandValidator.Result.Denied) // power button disallowed
        assertTrue(ShizukuCommandValidator.validate(listOf("cat", "/etc/passwd")) is ShizukuCommandValidator.Result.Denied)
        assertTrue(ShizukuCommandValidator.validate(listOf("uiautomator", "dump", "/sdcard/other.xml")) is ShizukuCommandValidator.Result.Denied)
    }

    @Test
    fun parsesForegroundPackageFromDumpsysActivityAndSkipsSystemUi() {
        val sample = """
            mCurrentFocus=Window{abc u0 com.android.systemui/NotificationShade}
            topResumedActivity=ActivityRecord{1234abcd u0 com.openai.chatgpt/.MainActivity t99}
            mFocusedApp=ActivityRecord{1234abcd u0 com.openai.chatgpt/.MainActivity t99}
        """.trimIndent()
        assertEquals("com.openai.chatgpt", ShizukuExecutor.parseForegroundPackage(sample))

        val oxygenSample = """
            ResumedActivity: ActivityRecord{5678ef u0 com.openai.chatgpt/.MainActivity t42}
        """.trimIndent()
        assertEquals("com.openai.chatgpt", ShizukuExecutor.parseForegroundPackage(oxygenSample))
    }

    @Test
    fun extractsAndUnescapesUiAutomatorXml() {
        val raw = "UI hierchary dumped to: /dev/tty\n<?xml version='1.0'?><hierarchy rotation=\"0\"><node text=\"&quot;LUIMAS_V1&quot;\" content-desc=\"Send &amp; go\"/></hierarchy>\n"
        val xml = ShizukuExecutor.extractXmlDocument(raw)
        assertTrue(xml != null && xml.startsWith("<?xml") && xml.endsWith("</hierarchy>"))
        val summary = ShizukuExecutor.summarizeXml(xml!!, 10)
        assertTrue(summary.contains("\"LUIMAS_V1\""))
        assertTrue(summary.contains("Send & go"))
    }

    @Test
    fun errorRecoveryFallsBackOnShizukuDisconnectAndNeverRetriesTypeText() {
        val mgr = ErrorRecoveryManager(maxRetries = 2, baseBackoffMs = 100L)
        val avail = setOf(ExecutionBackend.ACCESSIBILITY, ExecutionBackend.SHIZUKU, ExecutionBackend.VISION_FALLBACK)

        val disconnect = mgr.decide(
            BridgeAction.READ_SCREEN,
            ExecutionBackend.SHIZUKU,
            avail,
            0,
            BridgeActionOutcome(false, ExecutionBackend.SHIZUKU, "dead", "SHIZUKU_DEAD_BINDER"),
        )
        assertTrue(disconnect is RecoveryDecision.FallbackTo)
        assertEquals(ExecutionBackend.ACCESSIBILITY, (disconnect as RecoveryDecision.FallbackTo).nextBackend)

        val typeFail = mgr.decide(
            BridgeAction.TYPE_TEXT,
            ExecutionBackend.ACCESSIBILITY,
            avail,
            0,
            BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "partial write", "TYPE_FAILED", transientFailure = false),
        )
        assertTrue(typeFail is RecoveryDecision.Stop)

        val retry = mgr.decide(
            BridgeAction.READ_SCREEN,
            ExecutionBackend.ACCESSIBILITY,
            avail,
            0,
            BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "timeout", "TIMEOUT", transientFailure = true),
        )
        assertTrue(retry is RecoveryDecision.RetrySame)
    }

    @Test
    fun actionVerifierChecksOpenAppAndScrollEvidence() {
        val before = BridgeScreenState("com.android.launcher", 1080, 2400, 10, "home", 111, null, ExecutionBackend.ACCESSIBILITY)
        val afterSettings = BridgeScreenState("com.android.settings", 1080, 2400, 42, "settings", 222, null, ExecutionBackend.ACCESSIBILITY)
        val cmdOpen = BridgeCommand("LUIMAS_V1", "t1", "open_app", buildJsonObject { put("package", "com.android.settings") })

        assertEquals(
            VerificationVerdict.VERIFIED,
            ActionVerifier.verify(cmdOpen, BridgeAction.OPEN_APP, BridgeActionOutcome(true, ExecutionBackend.ACCESSIBILITY, "ok"), before, afterSettings).verdict,
        )
        assertEquals(
            VerificationVerdict.FAILED,
            ActionVerifier.verify(cmdOpen, BridgeAction.OPEN_APP, BridgeActionOutcome(true, ExecutionBackend.ACCESSIBILITY, "ok"), before, before).verdict,
        )

        val cmdScroll = BridgeCommand("LUIMAS_V1", "t2", "scroll", buildJsonObject { put("direction", "down") })
        assertEquals(
            VerificationVerdict.UNCERTAIN,
            ActionVerifier.verify(cmdScroll, BridgeAction.SCROLL, BridgeActionOutcome(true, ExecutionBackend.ACCESSIBILITY, "ok"), afterSettings, afterSettings).verdict,
        )
    }

    @Test
    fun eventLogRedactsTokensAndSecrets() {
        val cleaned = BridgeEventLog.redact("token=abc123456789 Bearer eyJhbGciOiJIUzI1NiJ9.abcdef sk-1234567890abcdef")
        assertFalse(cleaned.contains("abc123456789"))
        assertFalse(cleaned.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(cleaned.contains("sk-1234567890abcdef"))
        assertTrue(cleaned.contains("[REDACTED]"))
    }
}
