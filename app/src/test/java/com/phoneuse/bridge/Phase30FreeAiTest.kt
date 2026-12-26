package com.phoneuse.bridge

import com.phoneuse.bridge.freeai.FreeAiClient
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

class Phase30FreeAiTest {

    @Test(expected = IllegalArgumentException::class)
    fun clientStrictlyRejectsNonLoopbackHosts() {
        FreeAiClient(
            host = "192.168.1.50",
            portProvider = { 17841 },
            tokenProvider = { "valid-token-1234567890" },
        )
    }

    @Test
    fun clientAuthenticatesCorrelatesAndRejectsStaleOrUnauthorizedResponses() = runBlocking {
        val secret = "super-secret-loopback-token-98765"
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port

        server.createContext("/health") { ex ->
            val auth = ex.requestHeaders.getFirst("Authorization").orEmpty()
            val (code, body) = if (auth == "Bearer $secret") {
                200 to """{"ok":true,"ready":true,"browserRunning":false,"busy":false,"activeModel":"deepseek"}"""
            } else {
                401 to """{"ok":false,"errorCode":"UNAUTHORIZED","message":"Bad token $auth"}"""
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        server.createContext("/generate") { ex ->
            val reqBody = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            val (code, body) = when {
                reqBody.contains("stale_req") ->
                    200 to """{"ok":true,"request_id":"wrong_old_id","model":"deepseek","reply":"{\"protocol\":\"LUIMAS_V1\",\"task_id\":\"old\",\"action\":\"noop\",\"parameters\":{}}"}"""
                reqBody.contains("malformed_req") ->
                    502 to """{"ok":false,"errorCode":"RATE_LIMITED_429","message":"Rate limit hit","retryable":true}"""
                else ->
                    200 to """{"ok":true,"request_id":"ok_req","model":"deepseek","source":"network_json","latencyMs":12,"reply":"{\"protocol\":\"LUIMAS_V1\",\"task_id\":\"ok_req\",\"action\":\"noop\",\"parameters\":{\"reason\":\"ok\"}}"}"""
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        server.start()
        try {
            // 1. Wrong token -> 401 and token NEVER leaked in error message
            val badClient = FreeAiClient(
                host = "127.0.0.1",
                portProvider = { port },
                tokenProvider = { "wrong-token-1234567890" },
            )
            val badHealth = badClient.health()
            assertFalse(badHealth.ok)
            assertEquals("UNAUTHORIZED", badHealth.errorCode)
            assertFalse(badHealth.message.contains("wrong-token-1234567890"))

            // 2. Valid token -> healthy
            val goodClient = FreeAiClient(
                host = "127.0.0.1",
                portProvider = { port },
                tokenProvider = { secret },
            )
            val h = goodClient.health()
            assertTrue(h.ok)
            assertEquals("deepseek", h.activeModel)

            // 3. Valid correlated generate
            val okGen = goodClient.generate("ok_req", "probe", "deepseek")
            assertTrue(okGen.ok)
            assertEquals("ok_req", okGen.requestId)
            assertTrue(okGen.reply.contains("LUIMAS_V1"))

            // 4. Stale / mismatched request_id rejected
            val staleGen = goodClient.generate("stale_req", "probe", "deepseek")
            assertFalse(staleGen.ok)
            assertEquals("STALE_OR_MISMATCHED_RESPONSE", staleGen.errorCode)

            // 5. Structured provider error preserved (never treated as AI reply string)
            val errGen = goodClient.generate("malformed_req", "probe", "deepseek")
            assertFalse(errGen.ok)
            assertEquals("RATE_LIMITED_429", errGen.errorCode)
            assertTrue(errGen.retryable)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun loopbackHostValidatorAcceptsOnlyLocalhostAnd127001() {
        assertTrue(FreeAiClient.isAllowedLoopbackHost("127.0.0.1"))
        assertTrue(FreeAiClient.isAllowedLoopbackHost("localhost"))
        assertFalse(FreeAiClient.isAllowedLoopbackHost("0.0.0.0"))
        assertFalse(FreeAiClient.isAllowedLoopbackHost("www.yiaho.com"))
    }
}
