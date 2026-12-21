package com.phoneuse.taskmemory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppCatalogTest {
    @Test fun resolvesSpellingAndKeepsDistinctPackages() {
        val catalog = AppCatalog(listOf(
            LaunchEntry("CineTor", "webtor.app"),
            LaunchEntry("Cine Tor", "webtor.app"),
            LaunchEntry("Camera", "camera.one"),
            LaunchEntry("Camera", "camera.two")
        ))
        assertEquals(3, catalog.packages.size)
        val key = requireNotNull(OpenCommand.parse("open c i n e t o r"))
        assertEquals(listOf("webtor.app"), catalog.matches(key))
        assertEquals(2, catalog.matches("camera").size)
        assertTrue(catalog.matches("senator").isEmpty())
        assertTrue(catalog.matches("cine").isEmpty())
    }
}
