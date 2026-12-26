package com.phoneuse.bridge

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityAndSessionTest {

    @Test
    fun rejectsCommandWithoutAuthorizedSession() {
        val sec = SecurityManager()
        val cmd = BridgeCommand("LUIMAS_V1", "t1", "open_app", buildJsonObject { put("package", "com.android.settings") })

        val d1 = sec.evaluateCommand(cmd, BridgeAction.OPEN_APP, session = null, currentPackage = null)
        assertTrue(d1 is SecurityDecision.Denied)
        assertEquals("UNAUTHORIZED_SESSION", (d1 as SecurityDecision.Denied).errorCode)

        val unauth = TaskSession("s1", "test", userAuthorized = false)
        val d2 = sec.evaluateCommand(cmd, BridgeAction.OPEN_APP, session = unauth, currentPackage = null)
        assertTrue(d2 is SecurityDecision.Denied)
    }

    @Test
    fun emergencyStopBlocksAllCommandsUntilCleared() {
        val sec = SecurityManager()
        val session = TaskSession("s1", "test", userAuthorized = true)
        val cmd = BridgeCommand("LUIMAS_V1", "t1", "read_screen")

        sec.triggerEmergencyStop("test")
        val denied = sec.evaluateCommand(cmd, BridgeAction.READ_SCREEN, session, "com.android.settings")
        assertTrue(denied is SecurityDecision.Denied)
        assertEquals("EMERGENCY_STOPPED", (denied as SecurityDecision.Denied).errorCode)

        sec.clearEmergencyStop()
        assertEquals(SecurityDecision.Allowed, sec.evaluateCommand(cmd, BridgeAction.READ_SCREEN, session, "com.android.settings"))
    }

    @Test
    fun sensitiveActionsRequireExplicitConfirmation() {
        val sec = SecurityManager()
        val session = TaskSession("s1", "test", userAuthorized = true)

        val payTap = BridgeCommand("LUIMAS_V1", "t_pay", "tap", buildJsonObject { put("target_text", "Pay now") })
        assertTrue(sec.evaluateCommand(payTap, BridgeAction.TAP, session, "com.example.shop") is SecurityDecision.RequiresConfirmation)
        assertEquals(
            SecurityDecision.Allowed,
            sec.evaluateCommand(payTap, BridgeAction.TAP, session, "com.example.shop", userConfirmedSensitive = true),
        )

        val deleteTap = BridgeCommand("LUIMAS_V1", "t_del", "tap", buildJsonObject { put("target_text", "Delete file") })
        assertTrue(sec.evaluateCommand(deleteTap, BridgeAction.TAP, session, "com.android.documentsui") is SecurityDecision.RequiresConfirmation)

        val sendTap = BridgeCommand("LUIMAS_V1", "t_send", "tap", buildJsonObject { put("target_text", "Send email") })
        assertTrue(sec.evaluateCommand(sendTap, BridgeAction.TAP, session, "com.google.android.gm") is SecurityDecision.RequiresConfirmation)

        val installerOpen = BridgeCommand("LUIMAS_V1", "t_inst", "open_app", buildJsonObject { put("package", "com.android.packageinstaller") })
        assertTrue(sec.evaluateCommand(installerOpen, BridgeAction.OPEN_APP, session, null) is SecurityDecision.RequiresConfirmation)
    }

    @Test
    fun blocksPasswordAndOtpTextEntry() {
        val sec = SecurityManager()
        val session = TaskSession("s1", "test", userAuthorized = true)
        val cmd = BridgeCommand("LUIMAS_V1", "t_pw", "type_text", buildJsonObject { put("text", "secret"); put("target_hint", "Enter OTP code") })
        val decision = sec.evaluateCommand(cmd, BridgeAction.TYPE_TEXT, session, "com.example.bank")
        assertTrue(decision is SecurityDecision.Denied)
        assertEquals("PROTECTED_FIELD", (decision as SecurityDecision.Denied).errorCode)
    }

    @Test
    fun sessionManagerDetectsDuplicatesLoopsAndStepLimits() {
        val mgr = TaskSessionManager(maxLoopRepeats = 3)
        val s = mgr.startSession("Prototype", userAuthorized = true, maxSteps = 4)

        val cmd1 = BridgeCommand("LUIMAS_V1", "id_1", "scroll", buildJsonObject { put("direction", "down") }, sessionId = s.sessionId)
        assertTrue(mgr.admitCommand(cmd1, screenHash = 100) is AdmissionResult.Accepted)

        // Duplicate task_id rejected
        val dup = mgr.admitCommand(cmd1, screenHash = 100)
        assertEquals("DUPLICATE_TASK_ID", (dup as AdmissionResult.Rejected).errorCode)

        // Repeated identical action on same screen triggers loop detection on 3rd occurrence
        val cmd2 = cmd1.copy(taskId = "id_2")
        val cmd3 = cmd1.copy(taskId = "id_3")
        assertTrue(mgr.admitCommand(cmd2, screenHash = 100) is AdmissionResult.Accepted)
        val loop = mgr.admitCommand(cmd3, screenHash = 100)
        assertEquals("LOOP_DETECTED", (loop as AdmissionResult.Rejected).errorCode)
    }

    @Test
    fun sessionManagerRejectsMismatchAndAfterCancel() {
        val mgr = TaskSessionManager()
        mgr.startSession("Test", userAuthorized = true, sessionId = "sess_a")
        val wrong = BridgeCommand("LUIMAS_V1", "id_1", "back", sessionId = "sess_b")
        assertEquals("SESSION_MISMATCH", (mgr.admitCommand(wrong) as AdmissionResult.Rejected).errorCode)

        mgr.cancelActive("stop")
        val okId = BridgeCommand("LUIMAS_V1", "id_2", "back", sessionId = "sess_a")
        assertEquals("SESSION_CANCELLED", (mgr.admitCommand(okId) as AdmissionResult.Rejected).errorCode)
    }
}
