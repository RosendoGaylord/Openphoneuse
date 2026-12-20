package com.phoneuse.taskmemory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ActionEvidenceTest {
    private val page = WindowState("browser", 1, false)

    @Test fun closingKeyboardNeverAdvancesAPlanEvenIfTheWindowAlsoChanges() {
        val typing = page.copy(keyboard = true)
        assertEquals(BackEffect.KEYBOARD, typing.backEffect(page))
        assertEquals(BackEffect.KEYBOARD, typing.backEffect(page.copy(id = 2)))
        assertNull(typing.backEffect(typing.copy(id = 2)))
    }

    @Test fun onlyAChangedWindowCountsAsNavigation() {
        assertNull(page.backEffect(page))
        assertNull(page.backEffect(page.copy(pkg = "com.android.systemui")))
        assertNull(page.backEffect(page.copy(pkg = "android.permissioncontroller")))
        assertEquals(BackEffect.WINDOW, page.backEffect(page.copy(id = 2)))
        assertEquals(BackEffect.WINDOW, page.backEffect(page.copy(pkg = "home")))
    }

    @Test fun transientRootsCannotVerifyALaunch() = runBlocking {
        val samples = listOf("browser", null, "browser", "other", "browser", "browser").iterator()
        assertEquals("browser", stableObservation(1000, 1) { samples.next() })
        assertFalse(samples.hasNext())
    }

    @Test fun observationsExpireWithoutReplayingTheAction() = runBlocking {
        assertNull(stableObservation<String>(25, 2) { null })
    }
}
