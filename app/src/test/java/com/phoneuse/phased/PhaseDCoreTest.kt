package com.phoneuse.phased

import com.phoneuse.holo.HoloHudTemplate
import com.phoneuse.holo.VisualLessonEngine
import com.phoneuse.knowledge.ParallelKnowledgeMatrix
import com.phoneuse.knowledge.RichExplanationHub
import com.phoneuse.knowledge.SourceIllustration
import com.phoneuse.localbrain.LocalModelManager
import com.phoneuse.localbrain.RuntimeIntegrity
import com.phoneuse.mcpserver.McpBackend
import com.phoneuse.mcpserver.McpServer
import com.phoneuse.mcpserver.McpToolCallResult
import com.phoneuse.mcpserver.McpToolDefinition
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

class PhaseDCoreTest {

    @Test
    fun runtimeIntegrityPinsArm64AndCatalogIsHttps() {
        val pin = RuntimeIntegrity.pin("arm64-v8a")
        assertNotNull(pin)
        assertEquals(64, pin!!.sha256.length)
        assertTrue(LocalModelManager.CATALOG.size >= 4)
        for (spec in LocalModelManager.CATALOG) {
            assertTrue("Non-allowlisted URL: ${spec.downloadUrl}", LocalModelManager.isAllowedDownloadUrl(spec.downloadUrl))
        }
        assertFalse(LocalModelManager.isAllowedDownloadUrl("http://huggingface.co/model.litertlm"))
        assertFalse(LocalModelManager.isAllowedDownloadUrl("https://evil.example.com/model.litertlm"))
    }

    @Test
    fun sourceIllustrationBlocksSsrfTargets() {
        assertNull(SourceIllustration.publicUrl("http://example.com/a.jpg"))
        assertNull(SourceIllustration.publicUrl("https://localhost/a.jpg"))
        assertNull(SourceIllustration.publicUrl("https://127.0.0.1/a.jpg"))
        assertNull(SourceIllustration.publicUrl("https://10.0.0.5/a.jpg"))
        assertNull(SourceIllustration.publicUrl("https://service.internal/a.jpg"))
        assertNotNull(SourceIllustration.publicUrl("https://upload.wikimedia.org/wikipedia/commons/a.jpg"))
    }

    @Test
    fun richExplanationHubChecksRelevanceAndWikiLang() {
        assertTrue(RichExplanationHub.isTitleRelevantToTopic("OnePlus 12R", "OnePlus_12R_phone.jpg"))
        assertFalse(RichExplanationHub.isTitleRelevantToTopic("OnePlus 12R", "Flag_of_India.svg"))
        assertFalse(RichExplanationHub.isTitleRelevantToTopic("OnePlus 12R", "Company_logo.png"))
        assertEquals("bn", ParallelKnowledgeMatrix.detectWikiLang("রবীন্দ্রনাথ ঠাকুর"))
        assertEquals("hi", ParallelKnowledgeMatrix.detectWikiLang("भारत"))
        assertEquals("en", ParallelKnowledgeMatrix.detectWikiLang("Snapdragon 8 Gen 2"))
    }

    @Test
    fun visualLessonsAndHoloTemplateWorkOffline() {
        val abc = VisualLessonEngine.alphabetLesson()
        assertEquals(26, abc.cards.size)
        val bn = VisualLessonEngine.bengaliVowelsLesson()
        assertEquals(11, bn.cards.size)
        val table7 = VisualLessonEngine.multiplicationTable(7, 10)
        assertEquals("70", table7.cards.last().title)
        val html = HoloHudTemplate.buildBriefDocument("<script>x</script>", "test", listOf("A & B"), "Wiki")
        assertFalse(html.contains("<script>x</script>"))
        assertTrue(html.contains("&lt;script&gt;x&lt;/script&gt;"))
        assertTrue(html.contains("A &amp; B"))
        assertTrue(html.contains("toggleSpeak()"))

        val eightBullets = (1..8).map { "Point $it" }
        val fullHtml = HoloHudTemplate.buildBriefDocument("Einstein", "Physicist", eightBullets, "Wiki", spectralPreset = 0)
        assertTrue(fullHtml.contains("Point 8"))
        assertTrue(fullHtml.contains("rgba(15, 9, 4, 0.54)"))
        assertTrue(fullHtml.contains("#FFBF2C"))
    }

    @Test
    fun loopbackMcpServerEnforcesAuthAndHandlesJsonRpc() {
        val backend = object : McpBackend {
            override fun listTools() = listOf(
                McpToolDefinition("echo", "Echo test", buildJsonObject { put("type", "OBJECT") }),
            )
            override fun call(name: String, arguments: JsonObject) =
                McpToolCallResult(buildJsonObject { put("ok", true); put("tool", name) })
        }
        val server = McpServer(port = 0, expectedToken = "secret-token-123", backend = backend)
        val port = server.start()
        try {
            // Unauthenticated POST must return 401
            val unauth = (URL("http://127.0.0.1:$port/mcp").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            unauth.outputStream.use { it.write("""{"jsonrpc":"2.0","id":1,"method":"ping"}""".toByteArray()) }
            assertEquals(401, unauth.responseCode)
            unauth.disconnect()

            // Authenticated initialize + tools/call
            val init = (URL("http://127.0.0.1:$port/mcp").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer secret-token-123")
            }
            init.outputStream.use { it.write("""{"jsonrpc":"2.0","id":1,"method":"initialize"}""".toByteArray()) }
            assertEquals(200, init.responseCode)
            val initBody = init.inputStream.bufferedReader().readText()
            assertTrue(initBody.contains(McpServer.PROTOCOL_VERSION))
            init.disconnect()
        } finally {
            server.stop()
        }
    }
}
