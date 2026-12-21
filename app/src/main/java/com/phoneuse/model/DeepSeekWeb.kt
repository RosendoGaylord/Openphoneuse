package com.phoneuse.model

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.Keep
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import okio.source
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Internal routing marker, never a network URL. The Web token belongs only to this provider. */
object DeepSeekWeb {
    const val BASE_URL = "https://deepseek-web.luimas.invalid/v1/"
    const val HOST = "deepseek-web.luimas.invalid"
    const val DEFAULT_MODEL = "deepseek-chat"
    private val PREFIX = Regex("""^(?:authorization\s*:\s*)?bearer\s+""", RegexOption.IGNORE_CASE)
    private val TOKEN = Regex("""[A-Za-z0-9._~+/\-]+={0,2}""")

    internal fun normalizeToken(raw: String): String? {
        val value = raw.trim().replaceFirst(PREFIX, "").filterNot(Char::isWhitespace)
        return value.takeIf { it.length in 16..4096 && TOKEN.matches(it) }
    }

    /** Deliberately excludes password login, account mutations and arbitrary URLs. */
    internal fun allowedUpstream(url: HttpUrl, method: String): Boolean {
        if (!url.isHttps || url.host != "chat.deepseek.com" || url.port != 443 ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) return false
        return when (method) {
            "GET" -> url.encodedPath in setOf(
                "/api/v0/client/settings", "/api/v0/users/current",
                "/api/v0/chat_session/fetch_page", "/api/v0/file/fetch_files",
            )
            "POST" -> url.encodedPath in setOf(
                "/api/v0/chat_session/create", "/api/v0/chat/create_pow_challenge",
                "/api/v0/chat/completion", "/api/v0/chat/continue", "/api/v0/file/upload_file",
            )
            else -> false
        }
    }
}

/**
 * A synthetic OkHttp endpoint lets ChatCompletionsClient keep its established SSE, tool and cancellation logic.
 * The MIT-licensed ds2api bundle executes locally in a restricted, non-navigable WebView. Only this provider's
 * two endpoints enter the bridge; all other providers use the original HTTP stack. No listening socket, Termux,
 * browser cookie store, password login or public proxy is involved.
 */
internal class DeepSeekWebInterceptor(context: Context) : Interceptor {
    private val app = context.applicationContext
    private val bundle by lazy { app.assets.open("deepseek-web/bridge.js").bufferedReader().use { it.readText() } }
    private val upstream = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(170, TimeUnit.SECONDS).build()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host != DeepSeekWeb.HOST) return chain.proceed(request)
        if (!request.url.isHttps || request.url.port != 443 || request.url.username.isNotEmpty() ||
            request.url.password.isNotEmpty() || request.url.query != null || request.url.fragment != null ||
            (request.method to request.url.encodedPath) !in setOf("GET" to "/v1/models", "POST" to "/v1/chat/completions")) {
            throw IOException("Unsupported DeepSeek Web request")
        }
        val token = DeepSeekWeb.normalizeToken(request.header("Authorization").orEmpty())
            ?: throw IOException("Enter a valid DeepSeek Web token in Settings.")
        val data = Buffer()
        request.body?.let {
            if (it.contentLength() > MAX_BODY) throw IOException("DeepSeek Web request too large")
            it.writeTo(data)
        }
        if (data.size > MAX_BODY) throw IOException("DeepSeek Web request too large")
        val session = Session(app, upstream, chain.call(), request, token, data.readUtf8())
        try {
            session.start(bundle)
            return session.awaitResponse()
        } catch (e: Exception) {
            session.abort()
            if (e is IOException) throw e
            throw IOException("DeepSeek Web bridge could not start", e)
        }
    }

    @Keep
    class Session(
        private val app: Context,
        private val upstream: OkHttpClient,
        private val caller: Call,
        private val request: Request,
        private val token: String,
        private val requestText: String,
    ) {
        private val main = Handler(Looper.getMainLooper())
        private val finished = AtomicBoolean()
        private val started = AtomicBoolean()
        private val loaded = AtomicBoolean()
        private val failure = AtomicReference<IOException?>()
        private val headersReady = CountDownLatch(1)
        private val sequence = AtomicInteger()
        private val uploads = ConcurrentHashMap<String, ByteArrayOutputStream>()
        private val calls = ConcurrentHashMap<String, Call>()
        private val responses = ConcurrentHashMap<String, Response>()
        private val input = PipedInputStream(128 * 1024)
        private val output = PipedOutputStream(input)
        @Volatile private var view: WebView? = null
        @Volatile private var status = 0
        @Volatile private var contentType = "application/json"
        @Volatile private var watchdog: ScheduledFuture<*>? = null

        @SuppressLint("SetJavaScriptEnabled")
        fun start(script: String) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(175)
            watchdog = WATCHDOG.scheduleAtFixedRate({
                if (caller.isCanceled() || System.nanoTime() >= deadline) {
                    fail(IOException("DeepSeek Web request cancelled or timed out"))
                }
            }, 200, 200, TimeUnit.MILLISECONDS)
            main.post {
                if (finished.get()) return@post
                try {
                    val web = WebView(app)
                    view = web
                    with(web.settings) {
                        javaScriptEnabled = true
                        domStorageEnabled = false
                        allowFileAccess = false
                        allowContentAccess = false
                        blockNetworkLoads = true
                        setSupportMultipleWindows(false)
                        mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    }
                    web.addJavascriptInterface(this, "LuimasDeepSeekNative")
                    web.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
                            WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(byteArrayOf()))
                        override fun onPageFinished(view: WebView, url: String) {
                            if (!finished.get() && loaded.compareAndSet(false, true)) {
                                try { view.evaluateJavascript(script, null) }
                                catch (_: Exception) { fail(IOException("DeepSeek Web runtime unavailable")) }
                            }
                        }
                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                            this@Session.view = null
                            view.destroy()
                            fail(IOException("DeepSeek Web runtime stopped"))
                            return true
                        }
                    }
                    web.loadDataWithBaseURL("https://" + DeepSeekWeb.HOST + "/", "<!doctype html><meta charset=utf-8>",
                        "text/html", "UTF-8", null)
                } catch (_: Exception) {
                    fail(IOException("DeepSeek Web runtime unavailable"))
                }
            }
        }

        fun awaitResponse(): Response {
            if (!headersReady.await(175, TimeUnit.SECONDS)) throw IOException("DeepSeek Web response timed out")
            failure.get()?.let { throw it }
            if (status !in 200..599) throw IOException("Invalid DeepSeek Web response")
            val bodySource = object : ForwardingSource(input.source()) {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    val count = super.read(sink, byteCount)
                    if (count == -1L) failure.get()?.let { throw it }
                    return count
                }
                override fun close() {
                    try { super.close() } finally { abort() }
                }
            }.buffer()
            val body = object : ResponseBody() {
                override fun contentType() = this@Session.contentType.toMediaTypeOrNull()
                override fun contentLength() = -1L
                override fun source(): BufferedSource = bodySource
            }
            return Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(status).message("DeepSeek Web").header("Content-Type", contentType).body(body).build()
        }

        @JavascriptInterface fun info(): String = JSONObject()
            .put("method", request.method).put("path", request.url.encodedPath)
            .put("token", token).put("bodyLength", requestText.length).toString()

        @JavascriptInterface fun requestChunk(offset: Int): String {
            if (offset !in 0 until requestText.length) return ""
            var end = minOf(offset + 16 * 1024, requestText.length)
            if (end < requestText.length && requestText[end - 1].isHighSurrogate()) end--
            return requestText.substring(offset, end)
        }

        @JavascriptInterface fun beginUpload(): String {
            ensureOpen()
            if (uploads.size >= 8) throw IOException("Too many uploads")
            return sequence.incrementAndGet().toString().also { uploads[it] = ByteArrayOutputStream() }
        }

        @JavascriptInterface fun appendUpload(id: String, data: String) {
            ensureOpen()
            val buffer = uploads[id] ?: throw IOException("Upload closed")
            val bytes = Base64.decode(data, Base64.DEFAULT)
            if (buffer.size().toLong() + bytes.size > MAX_BODY) throw IOException("Upload too large")
            buffer.write(bytes)
        }

        @JavascriptInterface fun dropUpload(id: String) { uploads.remove(id) }

        @JavascriptInterface fun open(rawUrl: String, method: String, headerJson: String, upload: String): String {
            val id = sequence.incrementAndGet().toString()
            try {
                ensureOpen()
                val url = rawUrl.toHttpUrlOrNull() ?: throw IOException("Invalid upstream address")
                if (!DeepSeekWeb.allowedUpstream(url, method)) throw IOException("Unsupported upstream address")
                val headers = JSONObject(headerJson)
                val builder = Request.Builder().url(url)
                for (name in headers.keys()) {
                    val lower = name.lowercase(java.util.Locale.ROOT)
                    val value = headers.getString(name)
                    if (lower in OMIT_HEADERS) continue
                    if (lower == "authorization" && value != "Bearer " + token) throw IOException("Unexpected credentials")
                    builder.header(name, value)
                }
                val bytes = if (upload.isNotEmpty()) {
                    uploads.remove(upload)?.toByteArray() ?: throw IOException("Upload closed")
                } else byteArrayOf()
                val body = if (method == "POST") bytes.toRequestBody(headers.optString("content-type").toMediaTypeOrNull()) else null
                val call = upstream.newCall(builder.method(method, body).build())
                calls[id] = call
                ensureOpen()
                val response = call.execute()
                responses[id] = response
                ensureOpen()
                return JSONObject().put("id", id).put("status", response.code)
                    .put("headers", JSONObject().put("content-type", response.header("content-type") ?: "application/octet-stream")).toString()
            } catch (_: Exception) {
                closeFetch(id)
                return JSONObject().put("error", "DeepSeek Web upstream request failed").toString()
            }
        }

        @JavascriptInterface fun read(id: String): String {
            try {
                ensureOpen()
                val response = responses[id] ?: throw IOException("Response closed")
                val chunk = Buffer()
                val count = response.body?.source()?.read(chunk, 16L * 1024) ?: -1L
                if (count == -1L) {
                    closeFetch(id)
                    return JSONObject().put("done", true).toString()
                }
                return JSONObject().put("data", Base64.encodeToString(chunk.readByteArray(), Base64.NO_WRAP)).toString()
            } catch (_: Exception) {
                closeFetch(id)
                return JSONObject().put("error", "DeepSeek Web upstream stream interrupted").toString()
            }
        }

        @JavascriptInterface fun closeFetch(id: String) {
            calls.remove(id)?.cancel()
            runCatching { responses.remove(id)?.close() }
        }

        @JavascriptInterface fun resultStart(code: Int, type: String) {
            ensureOpen()
            if (code !in 200..599 || !started.compareAndSet(false, true)) throw IOException("Invalid response")
            contentType = type
            status = code
            headersReady.countDown()
        }

        @JavascriptInterface fun resultChunk(data: String) {
            ensureOpen()
            if (!started.get()) throw IOException("Missing response headers")
            output.write(Base64.decode(data, Base64.DEFAULT))
        }

        @JavascriptInterface fun resultEnd() {
            if (!started.get()) fail(IOException("DeepSeek Web returned no response")) else release()
        }

        @JavascriptInterface fun resultFail() {
            fail(IOException("DeepSeek Web adapter failed"))
        }

        private fun ensureOpen() {
            if (finished.get() || caller.isCanceled()) throw IOException("DeepSeek Web request cancelled")
        }

        private fun fail(error: IOException) {
            if (finished.get()) return
            failure.compareAndSet(null, error)
            release()
        }

        private fun release() {
            if (!finished.compareAndSet(false, true)) return
            watchdog?.cancel(false)
            calls.values.forEach { it.cancel() }
            responses.values.forEach { runCatching { it.close() } }
            calls.clear()
            responses.clear()
            uploads.clear()
            runCatching { output.close() }
            headersReady.countDown()
            main.post {
                view?.let {
                    it.removeJavascriptInterface("LuimasDeepSeekNative")
                    it.stopLoading()
                    it.destroy()
                }
                view = null
            }
        }

        fun abort() {
            runCatching { input.close() }
            release()
        }
    }

    private companion object {
        const val MAX_BODY = 16L * 1024 * 1024
        val OMIT_HEADERS = setOf("host", "content-length", "transfer-encoding", "connection", "accept-encoding", "cookie")
        val WATCHDOG = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "DeepSeekWebWatchdog").apply { isDaemon = true } }
    }
}
