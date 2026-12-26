package com.phoneuse.bridge.freeai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicReference

data class FreeAiModelInfo(
    val id: String,
    val label: String,
    val url: String,
    val active: Boolean,
)

data class FreeAiHealth(
    val ok: Boolean,
    val ready: Boolean,
    val browserRunning: Boolean,
    val busy: Boolean,
    val activeModel: String,
    val latencyMs: Long,
    val errorCode: String? = null,
    val message: String = "",
)

data class FreeAiGenerateResult(
    val ok: Boolean,
    val requestId: String,
    val model: String = "",
    val reply: String = "",
    val source: String = "",
    val latencyMs: Long = 0L,
    val errorCode: String? = null,
    val message: String = "",
    val retryable: Boolean = false,
)

/**
 * Authenticated, strictly loopback-only HTTP client for `freeai-worker.js`.
 *
 * Security invariants:
 * - Only `127.0.0.1` and `localhost` are accepted — refuses LAN/internet hosts.
 * - Bearer auth token is sent via header and NEVER logged or included in error strings.
 * - Bounded timeouts and response size cap (128 KB).
 * - Supports explicit cancellation of the in-flight HTTP request.
 */
class FreeAiClient(
    private val host: String = "127.0.0.1",
    private val portProvider: () -> Int,
    private val tokenProvider: () -> String,
    private val timeoutMsProvider: () -> Long = { FreeAiPrefs.DEFAULT_TIMEOUT_MS },
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = false }
    private val activeConn = AtomicReference<HttpURLConnection?>(null)

    init {
        require(isAllowedLoopbackHost(host)) { "FreeAiClient only permits loopback hosts (127.0.0.1 / localhost)" }
    }

    fun cancelActive() {
        activeConn.getAndSet(null)?.let { conn ->
            runCatching { conn.disconnect() }
        }
    }

    suspend fun health(): FreeAiHealth = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        val resp = request("GET", "/health", null, timeoutMs = 4_000L)
        val latency = System.currentTimeMillis() - start
        if (!resp.ok || resp.json == null) {
            return@withContext FreeAiHealth(
                ok = false, ready = false, browserRunning = false, busy = false, activeModel = "",
                latencyMs = latency, errorCode = resp.errorCode, message = resp.message,
            )
        }
        val o = resp.json
        FreeAiHealth(
            ok = o.boolField("ok") == true,
            ready = o.boolField("ready") == true,
            browserRunning = o.boolField("browserRunning") == true,
            busy = o.boolField("busy") == true,
            activeModel = o.strField("activeModel").orEmpty(),
            latencyMs = latency,
        )
    }

    suspend fun models(): Pair<List<FreeAiModelInfo>, String?> = withContext(Dispatchers.IO) {
        val resp = request("GET", "/models", null, timeoutMs = 5_000L)
        if (!resp.ok || resp.json == null) return@withContext emptyList<FreeAiModelInfo>() to (resp.message.ifBlank { resp.errorCode })
        val arr = resp.json["models"]?.let { runCatching { it.jsonArray }.getOrNull() } ?: return@withContext emptyList<FreeAiModelInfo>() to "Invalid models response"
        val out = arr.mapNotNull { el ->
            val obj = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            FreeAiModelInfo(
                id = obj.strField("id") ?: return@mapNotNull null,
                label = obj.strField("label").orEmpty(),
                url = obj.strField("url").orEmpty(),
                active = obj.boolField("active") == true,
            )
        }
        out to null
    }

    suspend fun selectModel(modelId: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val body = buildJsonObject { put("model", modelId) }.toString()
        val resp = request("POST", "/model", body, timeoutMs = 15_000L)
        if (resp.ok) true to (resp.json?.strField("label") ?: modelId)
        else false to (resp.message.ifBlank { resp.errorCode ?: "MODEL_SWITCH_FAILED" })
    }

    suspend fun generate(
        requestId: String,
        prompt: String,
        model: String,
        timeoutMs: Long = timeoutMsProvider(),
    ): FreeAiGenerateResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        val safeTimeout = timeoutMs.coerceIn(5_000L, 180_000L)
        val body = buildJsonObject {
            put("request_id", requestId)
            put("prompt", prompt)
            put("model", model)
            put("timeout_ms", safeTimeout)
        }.toString()

        val resp = request("POST", "/generate", body, timeoutMs = safeTimeout + 5_000L)
        val latency = System.currentTimeMillis() - start
        if (!resp.ok || resp.json == null) {
            return@withContext FreeAiGenerateResult(
                ok = false,
                requestId = requestId,
                model = model,
                latencyMs = latency,
                errorCode = resp.errorCode ?: "WORKER_ERROR",
                message = resp.message,
                retryable = resp.retryable,
            )
        }
        val o = resp.json
        val echoedId = o.strField("request_id").orEmpty()
        if (echoedId.isNotEmpty() && echoedId != requestId) {
            return@withContext FreeAiGenerateResult(
                ok = false,
                requestId = requestId,
                model = model,
                latencyMs = latency,
                errorCode = "STALE_OR_MISMATCHED_RESPONSE",
                message = "Response request_id '$echoedId' did not match '$requestId'",
                retryable = false,
            )
        }
        val reply = o.strField("reply").orEmpty()
        if (reply.isBlank()) {
            return@withContext FreeAiGenerateResult(
                ok = false,
                requestId = requestId,
                model = model,
                latencyMs = latency,
                errorCode = o.strField("errorCode") ?: "EMPTY_REPLY",
                message = o.strField("message") ?: "Worker returned an empty reply",
                retryable = o.boolField("retryable") == true,
            )
        }
        FreeAiGenerateResult(
            ok = true,
            requestId = requestId,
            model = o.strField("model") ?: model,
            reply = reply,
            source = o.strField("source") ?: "freeai_worker",
            latencyMs = o.longField("latencyMs") ?: latency,
        )
    }

    suspend fun cancelRemote(requestId: String? = null): Boolean = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            if (!requestId.isNullOrBlank()) put("request_id", requestId)
        }.toString()
        request("POST", "/cancel", body, timeoutMs = 3_000L).ok
    }

    suspend fun shutdown(): Boolean = withContext(Dispatchers.IO) {
        request("POST", "/shutdown", "{}", timeoutMs = 3_000L).ok
    }

    private data class RawHttpResult(
        val ok: Boolean,
        val status: Int,
        val json: JsonObject?,
        val errorCode: String?,
        val message: String,
        val retryable: Boolean = false,
    )

    private fun request(method: String, path: String, jsonBody: String?, timeoutMs: Long): RawHttpResult {
        if (!isAllowedLoopbackHost(host)) {
            return RawHttpResult(false, 0, null, "NON_LOOPBACK_HOST", "Refusing non-loopback connection")
        }
        val token = tokenProvider().trim()
        if (token.length < 16) {
            return RawHttpResult(false, 401, null, "TOKEN_MISSING", "FreeAi Bearer token is missing or too short")
        }
        val port = portProvider().coerceIn(1024, 65535)
        val url = URL("http://$host:$port$path")
        var conn: HttpURLConnection? = null
        return try {
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 4_000
                readTimeout = timeoutMs.coerceIn(2_000L, 190_000L).toInt()
                useCaches = false
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Accept", "application/json")
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            activeConn.set(conn)
            if (jsonBody != null) {
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.let { readBoundedUtf8(it, MAX_RESPONSE_BYTES) }.orEmpty()
            val parsed = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            if (code in 200..299 && parsed?.boolField("ok") == true) {
                RawHttpResult(true, code, parsed, null, "")
            } else {
                val errCode = parsed?.strField("errorCode") ?: "HTTP_$code"
                val msg = parsed?.strField("message") ?: raw.take(180).ifBlank { "HTTP $code" }
                val retryable = parsed?.boolField("retryable") == true || code == 429 || code >= 500
                RawHttpResult(false, code, parsed, errCode, sanitizeToken(msg, token), retryable)
            }
        } catch (t: Throwable) {
            val isTimeout = t is java.net.SocketTimeoutException
            RawHttpResult(
                ok = false,
                status = if (isTimeout) 504 else 0,
                json = null,
                errorCode = if (isTimeout) "TIMEOUT" else "CONNECTION_FAILED",
                message = sanitizeToken(t.message ?: t.javaClass.simpleName, token),
                retryable = isTimeout,
            )
        } finally {
            activeConn.compareAndSet(conn, null)
            runCatching { conn?.disconnect() }
        }
    }

    private fun readBoundedUtf8(stream: java.io.InputStream, maxBytes: Int): String {
        BufferedInputStream(stream).use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    out.write(buf, 0, n - (total - maxBytes))
                    break
                }
                out.write(buf, 0, n)
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }

    private fun sanitizeToken(text: String, token: String): String =
        if (token.isNotEmpty()) text.replace(token, "[TOKEN_REDACTED]") else text

    private fun JsonObject.strField(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    private fun JsonObject.boolField(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.longField(k: String): Long? = (this[k] as? JsonPrimitive)?.longOrNull

    companion object {
        const val MAX_RESPONSE_BYTES = 128 * 1024

        fun isAllowedLoopbackHost(host: String): Boolean {
            val h = host.trim().lowercase()
            return h == "127.0.0.1" || h == "localhost"
        }
    }
}
