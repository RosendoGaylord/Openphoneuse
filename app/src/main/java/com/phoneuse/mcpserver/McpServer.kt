package com.phoneuse.mcpserver

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class McpToolDefinition(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
)

data class McpToolCallResult(
    val payload: JsonObject,
    val isError: Boolean = false,
)

data class McpResourceDefinition(
    val uri: String,
    val name: String,
    val description: String,
    val mimeType: String = "application/json",
)

data class McpPromptArgument(
    val name: String,
    val description: String,
    val required: Boolean = false,
)

data class McpPromptDefinition(
    val name: String,
    val description: String,
    val arguments: List<McpPromptArgument> = emptyList(),
)

data class McpPromptMessage(
    val role: String,
    val text: String,
)

class McpToolError(message: String, val code: String = "tool_error") : RuntimeException(message)

interface McpBackend {
    fun listTools(): List<McpToolDefinition>
    fun call(name: String, arguments: JsonObject): McpToolCallResult
    fun listResources(): List<McpResourceDefinition> = emptyList()
    fun readResource(uri: String): String = throw McpToolError("Unknown resource: $uri", "resource_not_found")
    fun listPrompts(): List<McpPromptDefinition> = emptyList()
    fun getPrompt(name: String, arguments: JsonObject): List<McpPromptMessage> =
        throw McpToolError("Unknown prompt: $name", "prompt_not_found")
}

/**
 * Dependency-free loopback-only Streamable HTTP MCP Server (JSON-RPC 2.0, protocol `2025-06-18`).
 * Binds strictly to `127.0.0.1`, enforces constant-time Bearer token auth, and reports latency
 * via `X-Luimas-Latency-Ms`.
 */
class McpServer(
    private val port: Int,
    private val expectedToken: String,
    private val backend: McpBackend,
    private val serverName: String = "Luimas",
    private val serverVersion: String = "0.1.0-voice",
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val running = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    val boundPort: Int
        get() = serverSocket?.localPort ?: -1

    fun start(): Int {
        if (!running.compareAndSet(false, true)) return boundPort
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 16)
        serverSocket = ss
        acceptThread = Thread({ acceptLoop(ss) }, "luimas-mcp-accept").apply {
            isDaemon = true
            start()
        }
        return ss.localPort
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        executor.shutdownNow()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val socket = try {
                ss.accept()
            } catch (_: SocketException) {
                break
            } catch (_: Exception) {
                continue
            }
            executor.execute { handleClient(socket) }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 15_000
            val input = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()
            val req = try {
                readHttpRequest(input)
            } catch (_: SocketTimeoutException) {
                return
            } catch (_: EOFException) {
                return
            } catch (_: Exception) {
                writeHttp(out, 400, "Bad Request", """{"error":"bad_request"}""", 0L)
                return
            }

            val startNs = System.nanoTime()
            if (expectedToken.isNotBlank()) {
                val auth = req.headers["authorization"].orEmpty()
                val provided = if (auth.startsWith("Bearer ", ignoreCase = true)) auth.substring(7).trim() else ""
                if (!constantTimeEquals(expectedToken, provided)) {
                    writeHttp(out, 401, "Unauthorized", """{"error":"unauthorized"}""", elapsedMs(startNs))
                    return
                }
            }

            if (req.method == "GET" && req.path == "/health") {
                val body = buildJsonObject {
                    put("ok", true)
                    put("server", serverName)
                    put("version", serverVersion)
                    put("port", boundPort)
                }.toString()
                writeHttp(out, 200, "OK", body, elapsedMs(startNs))
                return
            }

            if (req.method != "POST") {
                writeHttp(out, 405, "Method Not Allowed", """{"error":"method_not_allowed"}""", elapsedMs(startNs))
                return
            }

            val responseJson = handleJsonRpc(req.body)
            if (responseJson == null) {
                writeHttp(out, 202, "Accepted", "", elapsedMs(startNs))
            } else {
                writeHttp(out, 200, "OK", responseJson, elapsedMs(startNs))
            }
        }
    }

    internal fun handleJsonRpc(rawBody: String): String? {
        val root = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull()
            ?: return rpcError(JsonNull, -32700, "Parse error")
        val id: JsonElement = root["id"] ?: JsonNull
        val method = root["method"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val params = root["params"] as? JsonObject ?: buildJsonObject {}

        if (method.startsWith("notifications/")) return null

        return try {
            val result: JsonObject = when (method) {
                "initialize" -> buildJsonObject {
                    put("protocolVersion", PROTOCOL_VERSION)
                    put(
                        "capabilities",
                        buildJsonObject {
                            put("tools", buildJsonObject { put("listChanged", false) })
                            put("resources", buildJsonObject { put("listChanged", false) })
                            put("prompts", buildJsonObject { put("listChanged", false) })
                        },
                    )
                    put(
                        "serverInfo",
                        buildJsonObject {
                            put("name", serverName)
                            put("version", serverVersion)
                        },
                    )
                }

                "ping" -> buildJsonObject {}

                "tools/list" -> buildJsonObject {
                    put(
                        "tools",
                        buildJsonArray {
                            for (tool in backend.listTools()) {
                                add(
                                    buildJsonObject {
                                        put("name", tool.name)
                                        put("description", tool.description)
                                        put("inputSchema", tool.inputSchema)
                                    },
                                )
                            }
                        },
                    )
                }

                "tools/call" -> {
                    val name = params["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val args = params["arguments"] as? JsonObject ?: buildJsonObject {}
                    val callRes = backend.call(name, args)
                    buildJsonObject {
                        put(
                            "content",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("type", "text")
                                        put("text", callRes.payload.toString())
                                    },
                                )
                            },
                        )
                        put("isError", callRes.isError)
                    }
                }

                "resources/list" -> buildJsonObject {
                    put(
                        "resources",
                        buildJsonArray {
                            for (res in backend.listResources()) {
                                add(
                                    buildJsonObject {
                                        put("uri", res.uri)
                                        put("name", res.name)
                                        put("description", res.description)
                                        put("mimeType", res.mimeType)
                                    },
                                )
                            }
                        },
                    )
                }

                "resources/read" -> {
                    val uri = params["uri"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val text = backend.readResource(uri)
                    buildJsonObject {
                        put(
                            "contents",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("uri", uri)
                                        put("mimeType", "application/json")
                                        put("text", text)
                                    },
                                )
                            },
                        )
                    }
                }

                "prompts/list" -> buildJsonObject {
                    put(
                        "prompts",
                        buildJsonArray {
                            for (p in backend.listPrompts()) {
                                add(
                                    buildJsonObject {
                                        put("name", p.name)
                                        put("description", p.description)
                                        put(
                                            "arguments",
                                            buildJsonArray {
                                                for (a in p.arguments) {
                                                    add(
                                                        buildJsonObject {
                                                            put("name", a.name)
                                                            put("description", a.description)
                                                            put("required", a.required)
                                                        },
                                                    )
                                                }
                                            },
                                        )
                                    },
                                )
                            }
                        },
                    )
                }

                "prompts/get" -> {
                    val name = params["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val args = params["arguments"] as? JsonObject ?: buildJsonObject {}
                    val msgs = backend.getPrompt(name, args)
                    buildJsonObject {
                        put(
                            "messages",
                            buildJsonArray {
                                for (m in msgs) {
                                    add(
                                        buildJsonObject {
                                            put("role", m.role)
                                            put(
                                                "content",
                                                buildJsonObject {
                                                    put("type", "text")
                                                    put("text", m.text)
                                                },
                                            )
                                        },
                                    )
                                }
                            },
                        )
                    }
                }

                else -> return rpcError(id, -32601, "Method not found: $method")
            }

            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("result", result)
            }.toString()
        } catch (e: McpToolError) {
            rpcError(id, -32000, "${e.code}: ${e.message}")
        } catch (e: Exception) {
            rpcError(id, -32603, e.message ?: "Internal server error")
        }
    }

    private fun rpcError(id: JsonElement, code: Int, message: String): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put(
                "error",
                buildJsonObject {
                    put("code", code)
                    put("message", message)
                },
            )
        }.toString()

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private fun readLineAscii(input: BufferedInputStream): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (out.size() == 0) throw EOFException()
                break
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
            if (out.size() > MAX_HEADER_LINE) error("Header line too long")
        }
        return out.toString(StandardCharsets.ISO_8859_1.name())
    }

    private fun readHttpRequest(input: BufferedInputStream): HttpRequest {
        val requestLine = readLineAscii(input)
        val parts = requestLine.split(" ")
        if (parts.size < 2) error("Invalid request line")
        val method = parts[0].uppercase(Locale.ROOT)
        val path = parts[1].substringBefore("?")
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLineAscii(input)
            if (line.isEmpty()) break
            val sep = line.indexOf(':')
            if (sep <= 0) continue
            headers[line.substring(0, sep).trim().lowercase(Locale.ROOT)] = line.substring(sep + 1).trim()
            if (headers.size > 64) error("Too many headers")
        }
        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        require(contentLength in 0..MAX_BODY_BYTES) { "Body too large" }
        val bodyBytes = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val n = input.read(bodyBytes, offset, contentLength - offset)
            if (n < 0) throw EOFException()
            offset += n
        }
        return HttpRequest(method, path, headers, bodyBytes.toString(StandardCharsets.UTF_8))
    }

    private fun writeHttp(out: OutputStream, status: Int, reason: String, body: String, latencyMs: Long) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n")
            append("X-Luimas-Latency-Ms: $latencyMs\r\n")
            append("\r\n")
        }
        out.write(header.toByteArray(StandardCharsets.ISO_8859_1))
        if (bytes.isNotEmpty()) out.write(bytes)
        out.flush()
    }

    private fun elapsedMs(startNs: Long): Long = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)

    companion object {
        const val PROTOCOL_VERSION = "2025-06-18"
        const val DEFAULT_PORT_START = 8789
        const val DEFAULT_PORT_END = 8799
        private const val MAX_HEADER_LINE = 8_192
        private const val MAX_BODY_BYTES = 1_048_576

        fun constantTimeEquals(expected: String, actual: String): Boolean =
            MessageDigest.isEqual(
                expected.toByteArray(StandardCharsets.UTF_8),
                actual.toByteArray(StandardCharsets.UTF_8),
            )
    }
}
