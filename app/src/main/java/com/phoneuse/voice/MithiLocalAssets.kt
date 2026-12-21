package com.phoneuse.voice

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Serves ONLY the pinned, public voice assets to the local WebView and its workers.
 * A real loopback origin supports nested workers and WASM fetches that can bypass
 * WebViewClient.shouldInterceptRequest. No text, audio, credentials or APIs use HTTP.
 */
internal class MithiLocalAssets(private val context: Context) : AutoCloseable {
    private val allowed = MithiPack.manifest(context)
    private val directory = MithiPack.directory(context)
    private val bundled = setOf("host.html", "host.mjs", "worker.mjs")
    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val workers = ThreadPoolExecutor(6, 6, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(32))
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val prefix = "/voice/${UUID.randomUUID()}/"
    val origin = "http://127.0.0.1:${server.localPort}"
    val page = "$origin${prefix}host.html"

    init {
        Thread({
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                if (server.isClosed) { socket.close(); break }
                sockets.add(socket)
                try {
                    workers.execute {
                        try { socket.use { serve(it) } }
                        catch (_: Exception) { }
                        finally { sockets.remove(socket) }
                    }
                } catch (_: Exception) {
                    sockets.remove(socket)
                    runCatching { socket.close() }
                }
            }
        }, "MithiLocalAssets").apply { isDaemon = true; start() }
    }

    fun permits(url: android.net.Uri): Boolean =
        url.scheme == "http" && url.host == "127.0.0.1" &&
            url.port == server.localPort && name(url.encodedPath.orEmpty()) != null

    private fun name(path: String): String? {
        if (!path.startsWith(prefix)) return null
        return path.removePrefix(prefix).takeIf { it in bundled || it in allowed }
    }

    private fun line(input: InputStream, limit: Int = 4096): String {
        val result = StringBuilder()
        while (true) {
            val b = input.read()
            check(b >= 0 && result.length < limit)
            if (b == 10) return result.toString().removeSuffix("\r")
            result.append(b.toChar())
        }
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 5000
        val input = BufferedInputStream(socket.getInputStream())
        val parts = line(input).split(' ')
        var host: String? = null
        var budget = 16384
        while (true) {
            val next = line(input)
            budget -= next.length + 2
            check(budget >= 0)
            if (next.isEmpty()) break
            if (next.substringBefore(':').equals("Host", true)) host = next.substringAfter(':').trim()
        }
        val out = socket.getOutputStream().buffered()
        val asset = if (parts.size == 3 && parts[0] == "GET" &&
            host == "127.0.0.1:${server.localPort}") name(parts[1].substringBefore('?')) else null
        if (asset == null) {
            out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            return
        }
        val resource: Pair<InputStream, Long> = if (asset in bundled) {
            val data = context.assets.open("mithi/$asset").use { it.readBytes() }
            data.inputStream() to data.size.toLong()
        } else {
            val file = File(directory, asset)
            val size = allowed.getValue(asset).size
            check(file.isFile && file.length() == size)
            file.inputStream() to size
        }
        val mime = when {
            asset.endsWith(".mjs") || asset.endsWith(".js") -> "application/javascript"
            asset.endsWith(".html") -> "text/html; charset=utf-8"
            asset.endsWith(".json") -> "application/json"
            asset.endsWith(".wasm") -> "application/wasm"
            else -> "application/octet-stream"
        }
        resource.first.use { data ->
            val headers = listOf(
                "HTTP/1.1 200 OK",
                "Content-Type: $mime",
                "Content-Length: ${resource.second}",
                "Connection: close",
                "Cache-Control: no-store",
                "X-Content-Type-Options: nosniff",
                "Cross-Origin-Opener-Policy: same-origin",
                "Cross-Origin-Embedder-Policy: require-corp",
                "Cross-Origin-Resource-Policy: same-origin",
                "Content-Security-Policy: default-src 'none'; script-src 'self' 'unsafe-eval' blob:; worker-src 'self' blob:; connect-src 'self';",
            ).joinToString("\r\n", postfix = "\r\n\r\n")
            out.write(headers.toByteArray(Charsets.US_ASCII))
            data.copyTo(out)
            out.flush()
        }
    }

    override fun close() {
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
        workers.shutdownNow()
        sockets.clear()
    }
}
