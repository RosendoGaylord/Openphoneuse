package com.phoneuse.livevoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AetherAssetsTest {

    private fun assetFile(name: String): File {
        val candidates = listOf(
            File("src/main/assets/aether/$name"),
            File("app/src/main/assets/aether/$name"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Missing Aether asset $name in ${candidates.map { it.path }}")
    }

    @Test
    fun bothAetherModelsExistAndExposeAndroidBridge() {
        for (name in listOf("prism.html", "ember.html")) {
            val f = assetFile(name)
            val html = f.readText(Charsets.UTF_8)
            assertTrue("$name should be self-contained WebGL2 (>500KB)", f.length() > 500_000L)
            assertTrue("$name missing window.AETHER_BRIDGE", "window.AETHER_BRIDGE" in html)
            assertTrue("$name missing setState", "setState:" in html)
            assertTrue("$name missing setPaused", "setPaused:" in html)
            assertTrue("$name missing surge", "surge:" in html)
            assertTrue("$name missing setBg", "setBg:" in html)
            val opens = Regex("<script\\b").findAll(html).count()
            val closes = Regex("</script>").findAll(html).count()
            assertEquals("$name unbalanced <script> tags", opens, closes)
        }
    }

    @Test
    fun aetherModelLookupDefaultsToPrism() {
        assertEquals(AetherModel.PRISM, AetherModel.fromId(null))
        assertEquals(AetherModel.PRISM, AetherModel.fromId("aether_prism"))
        assertEquals(AetherModel.EMBER, AetherModel.fromId("ember"))
        assertEquals(AetherModel.EMBER, AetherModel.fromId("aether_ember"))
    }
}
