package com.phoneuse.bridge

import com.phoneuse.bridge.shizuku.ShizukuCommandValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase23ReliabilityTest {

    @Test
    fun settingsToOplusBatteryDelegationIsAuthorizedAndTracked() {
        val tracker = TargetNavigationTracker()
        tracker.setExplicitTarget("com.android.settings", triggerAction = "open_app")

        val t = tracker.observeTransition(
            observedPackage = "com.oplus.battery",
            observedActivity = "com.oplus.battery/com.oplus.powermanager.fuelgaue.PowerConsumptionActivity",
            triggerAction = "click_element",
            targetLabel = "Battery",
            ownPackage = "ai.luimas.assistant",
        )
        assertNotNull(t)
        assertEquals(TransitionClassification.AUTHORIZED_DELEGATION, t!!.classification)
        assertEquals("com.android.settings", tracker.originalTargetPackage)
        assertEquals("com.oplus.battery", tracker.activeTargetPackage)
        assertEquals(
            "com.oplus.battery/com.oplus.powermanager.fuelgaue.PowerConsumptionActivity",
            tracker.activeTargetActivity,
        )
        // Exact active non-launcher destination first, parent Settings as fallback.
        assertEquals(listOf("com.oplus.battery", "com.android.settings"), tracker.restorationCandidates())
    }

    @Test
    fun unrelatedOrAiOrOverlayPackagesAreNeverAdoptedAsActiveTarget() {
        val tracker = TargetNavigationTracker()
        tracker.setExplicitTarget("com.android.settings", triggerAction = "open_app")

        val aiHop = tracker.observeTransition(
            observedPackage = BridgeConstants.CHATGPT_PACKAGE,
            triggerAction = "click_element",
            targetLabel = "Battery",
            ownPackage = "ai.luimas.assistant",
        )
        assertEquals(TransitionClassification.IGNORED_OVERLAY_OR_AI, aiHop!!.classification)
        assertEquals("com.android.settings", tracker.activeTargetPackage)

        val selfHop = tracker.observeTransition(
            observedPackage = "ai.luimas.assistant",
            triggerAction = "click_element",
            ownPackage = "ai.luimas.assistant",
        )
        assertEquals(TransitionClassification.IGNORED_OVERLAY_OR_AI, selfHop!!.classification)

        val launcherHop = tracker.observeTransition(
            observedPackage = "com.android.launcher",
            triggerAction = "open_app",
            ownPackage = "ai.luimas.assistant",
        )
        assertEquals(TransitionClassification.IGNORED_OVERLAY_OR_AI, launcherHop!!.classification)

        val randomApp = tracker.observeTransition(
            observedPackage = "com.random.untrusted.app",
            triggerAction = "click_element",
            targetLabel = "Battery",
            ownPackage = "ai.luimas.assistant",
        )
        assertEquals(TransitionClassification.UNEXPECTED_PACKAGE, randomApp!!.classification)
        assertEquals("com.android.settings", tracker.activeTargetPackage)

        val nonNavShift = tracker.observeTransition(
            observedPackage = "com.oplus.battery",
            triggerAction = "inspect_screen",
            ownPackage = "ai.luimas.assistant",
        )
        assertEquals(TransitionClassification.UNEXPECTED_PACKAGE, nonNavShift!!.classification)
        assertEquals("com.android.settings", tracker.activeTargetPackage)
    }

    @Test
    fun launcherAndSensitiveDelegationHelpersClassifyCorrectly() {
        assertTrue(TargetNavigationTracker.isLauncherPackage("com.android.launcher"))
        assertTrue(TargetNavigationTracker.isLauncherPackage("com.oplus.launcher"))
        assertFalse(TargetNavigationTracker.isLauncherPackage("com.oplus.battery"))
        assertTrue(TargetNavigationTracker.isSensitiveDelegatedPackage("com.google.android.permissioncontroller"))
        assertTrue(TargetNavigationTracker.isSensitiveDelegatedPackage("com.android.packageinstaller"))
        assertFalse(TargetNavigationTracker.isSensitiveDelegatedPackage("com.oplus.battery"))
    }

    @Test
    fun shizukuParsesFullForegroundComponentForNonLauncherRestoration() {
        val sample = """
            topResumedActivity=ActivityRecord{abc u0 com.oplus.battery/.PowerUsageSummary t42}
            mFocusedApp=ActivityRecord{def u0 com.android.systemui/.StatusBar t1}
        """.trimIndent()
        val parsed = ShizukuExecutor.parseForegroundComponent(sample)
        assertNotNull(parsed)
        assertEquals("com.oplus.battery", parsed!!.first)
        assertEquals("com.oplus.battery/com.oplus.battery.PowerUsageSummary", parsed.second)
        assertEquals("com.oplus.battery", ShizukuExecutor.parseForegroundPackage(sample))

        val allowed = ShizukuCommandValidator.validate(listOf("am", "start", "-n", parsed.second!!))
        assertTrue("Expected non-launcher component to pass validator", allowed is ShizukuCommandValidator.Result.Allowed)

        val denied = ShizukuCommandValidator.validate(listOf("am", "start", "-n", "com.oplus.battery/.Foo;rm -rf /"))
        assertTrue(denied is ShizukuCommandValidator.Result.Denied)
    }

    @Test
    fun trackerClearAndResetBehavePredictably() {
        val tracker = TargetNavigationTracker()
        tracker.setExplicitTarget("com.android.settings")
        tracker.recordCaptured("com.android.settings")
        assertTrue(tracker.snapshotLabel().contains("orig=com.android.settings"))
        assertTrue(tracker.snapshotLabel().contains("cap=com.android.settings"))

        tracker.clearTarget("Home pressed")
        assertNull(tracker.activeTargetPackage)

        tracker.reset()
        assertNull(tracker.originalTargetPackage)
        assertNull(tracker.lastObservedForeground)
        assertTrue(tracker.history.isEmpty())
    }
}
