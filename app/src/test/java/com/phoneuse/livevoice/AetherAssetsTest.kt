package com.phoneuse.livevoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AetherAssetsTest {

    private fun assetsRoot(): File {
        val candidates = listOf(File("src/main/assets"), File("app/src/main/assets"))
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Missing assets directory in ${candidates.map { it.path }}")
    }

    @Test
    fun bothAetherModelsExistAndExposeAndroidBridgeWithCoreControls() {
        val root = assetsRoot()
        for (name in listOf("prism.html", "ember.html")) {
            val f = File(root, "aether/$name")
            val html = f.readText(Charsets.UTF_8)
            assertTrue("$name should be self-contained WebGL2 (>500KB)", f.length() > 500_000L)
            assertTrue("$name missing window.AETHER_BRIDGE", "window.AETHER_BRIDGE" in html)
            assertTrue("$name missing setState", "setState:" in html)
            assertTrue("$name missing applyConfig", "applyConfig:" in html)
            assertTrue("$name missing setPaused", "setPaused:" in html)
            assertTrue("$name missing surge", "surge:" in html)
            assertTrue("$name missing setBg", "setBg:" in html)
            val opens = Regex("<script\\b").findAll(html).count()
            val closes = Regex("</script>").findAll(html).count()
            assertEquals("$name unbalanced <script> tags", opens, closes)
        }
    }

    @Test
    fun onlyRequestedCompanionsRemain() {
        val root = assetsRoot()
        assertTrue(File(root, "lumi").isDirectory)
        assertTrue(File(root, "nova").isDirectory)
        for (removed in listOf("aero", "aura", "pulse", "winged_visor")) {
            assertFalse("$removed asset directory should be removed", File(root, removed).exists())
        }
        assertEquals(
            setOf("aether_prism", "aether_ember", "lumi", "nova"),
            LIVE_COMPANIONS.map { it.id }.toSet(),
        )
        assertEquals(setOf("lumi", "nova"), LiveCompanionView.COMPANION_SPECS.keys)
    }

    @Test
    fun aetherCoreDefaultsMatchHtmlControls() {
        val cfg = AetherCoreConfig()
        assertEquals(0.30f, cfg.rotationSpeed, 0.001f)
        assertEquals(0.54f, cfg.bloomIntensity, 0.001f)
        assertEquals(1.05f, cfg.particleIntensity, 0.001f)
        assertEquals(1.30f, cfg.micSensitivity, 0.001f)
        assertEquals(1, cfg.spectralPreset)
        assertEquals(AetherModel.PRISM, AetherModel.fromId(null))
        assertEquals(AetherModel.EMBER, AetherModel.fromId("aether_ember"))
    }
}
