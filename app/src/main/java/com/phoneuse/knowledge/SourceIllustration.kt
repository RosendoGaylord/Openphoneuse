package com.phoneuse.knowledge

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection

/**
 * SSRF-safe HTTPS-only source illustration & Wikimedia Commons fetcher.
 * Blocks private, loopback, link-local, multicast, and CGNAT addresses; strips cookies & remote SVGs.
 */
object SourceIllustration {
    private val metaTagRx = Regex("""(?is)<meta\b[^>]{1,8192}>""")
    private val attrRx = Regex("""(?i)\b(property|name|content)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""")
    private val privateHostRx = Regex("""(?i)(localhost|.*\.(?:local|localhost|internal|lan)|[0-9.]+)""")
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(3))
    private val json = Json { ignoreUnknownKeys = true }

    fun publicUrl(raw: String): String? = runCatching {
        val u = URI(raw)
        val host = u.host?.trimEnd('.') ?: return null
        raw.takeIf {
            it.length <= 4096 &&
                u.scheme == "https" &&
                u.rawUserInfo == null &&
                u.port in setOf(-1, 443) &&
                '.' in host &&
                ':' !in host &&
                !privateHostRx.matches(host)
        }
    }.getOrNull()

    fun extractOgImage(html: String, pageUrl: String): String? {
        var secondary: String? = null
        for (tag in metaTagRx.findAll(html.take(224 * 1024))) {
            val attrs = attrRx.findAll(tag.value).associate { m ->
                m.groupValues[1].lowercase() to m.groupValues.drop(2).firstOrNull(String::isNotEmpty).orEmpty().trim()
            }
            val kind = (attrs["property"] ?: attrs["name"])?.lowercase()
            if (kind !in setOf("og:image", "og:image:secure_url", "og:image:url", "twitter:image", "twitter:image:src")) continue
            val raw = attrs["content"]?.replace("&amp;", "&", true)?.replace("&#38;", "&")?.takeIf { it.isNotBlank() } ?: continue
            val abs = runCatching { URI(pageUrl).resolve(raw).toASCIIString() }.getOrNull()?.let(::publicUrl) ?: continue
            if (kind?.startsWith("og:") == true) return abs
            if (secondary == null) secondary = abs
        }
        return secondary
    }

    private fun remainingMs(deadlineNs: Long): Int =
        ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceIn(0L, 2_500L).toInt()

    private fun isUnsafeIp(addr: InetAddress): Boolean {
        val first = addr.address[0].toInt() and 0xFF
        return addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress ||
            (addr.address.size == 16 && first in 252..253) ||
            (addr.address.size == 4 && (first == 0 || first >= 224 || (first == 100 && (addr.address[1].toInt() and 0xFF) in 64..127)))
    }

    private fun safeGet(startUrl: String, deadlineNs: Long, acceptPrefix: String, maxBytes: Int): Pair<String, ByteArray>? {
        var next = startUrl
        repeat(5) {
            val addr = publicUrl(next) ?: return null
            val url = URL(addr)
            if (remainingMs(deadlineNs) < 40 || InetAddress.getAllByName(url.host).any(::isUnsafeIp)) return null
            val conn = url.openConnection() as HttpsURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = remainingMs(deadlineNs).coerceIn(1, 1_100)
                conn.readTimeout = remainingMs(deadlineNs).coerceIn(1, 1_550)
                conn.setRequestProperty("User-Agent", "Luimas/Android (ai.luimas.assistant)")
                conn.setRequestProperty("Accept", if (acceptPrefix == "image/") "image/jpeg,image/png,image/webp" else acceptPrefix)
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = conn.getHeaderField("Location") ?: return null
                    next = URI(addr).resolve(loc).toASCIIString()
                    return@repeat
                }
                if (code !in 200..299 || !conn.contentType.orEmpty().startsWith(acceptPrefix, ignoreCase = true)) return null
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8_192)
                conn.inputStream.use { input ->
                    while (out.size() < maxBytes && remainingMs(deadlineNs) > 0) {
                        val n = input.read(buf, 0, minOf(buf.size, maxBytes - out.size()))
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
                if (remainingMs(deadlineNs) <= 0 || (out.size() == maxBytes && acceptPrefix != "text/html")) return null
                return addr to out.toByteArray()
            } finally {
                conn.disconnect()
            }
        }
        return null
    }

    private fun fetchDataUri(url: String, deadlineNs: Long): String? {
        val bytes = safeGet(url, deadlineNs, "image/", 4 * 1024 * 1024)?.second ?: return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth !in 200..12_000 || opts.outHeight !in 100..12_000) return null
        opts.inSampleSize = 1
        while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize > 1_280) opts.inSampleSize *= 2
        opts.inJustDecodeBounds = false
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val out = ByteArrayOutputStream()
        try {
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)) return null
        } finally {
            bmp.recycle()
        }
        return if (out.size() in 200..650_000) {
            "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } else null
    }

    suspend fun fetchOgImageFromUrls(urls: List<String>): String? {
        val deadline = System.nanoTime() + 2_500_000_000L
        val jobs = urls.mapNotNull(::publicUrl).distinct().take(3).map { url ->
            worker.async {
                runCatching {
                    val (finalUrl, html) = safeGet(url, deadline, "text/html", 224 * 1024) ?: return@runCatching null
                    val hero = extractOgImage(html.toString(Charsets.UTF_8), finalUrl) ?: return@runCatching null
                    fetchDataUri(hero, deadline)
                }.getOrNull()
            }
        }
        return try {
            withTimeoutOrNull(2_500L) {
                while (jobs.any { !it.isCompleted } && remainingMs(deadline) > 70) {
                    jobs.firstOrNull()?.takeIf { it.isCompleted }?.await()?.let { return@withTimeoutOrNull it }
                    delay(35L)
                }
                jobs.filter { it.isCompleted }.firstNotNullOfOrNull { it.await() }
            }
        } finally {
            jobs.forEach { it.cancel() }
        }
    }

    suspend fun fetchCommonsIllustration(subject: String): Pair<String, String>? {
        val deadline = System.nanoTime() + 2_500_000_000L
        val q = URLEncoder.encode("filetype:bitmap " + subject.take(120), "UTF-8")
        val url = "https://commons.wikimedia.org/w/api.php?action=query&format=json&formatversion=2&generator=search&gsrnamespace=6&gsrlimit=4&gsrsearch=$q&prop=imageinfo&iiprop=url&iiurlwidth=1000"
        val job = worker.async {
            runCatching {
                val doc = safeGet(url, deadline, "application/json", 160_000)?.second ?: return@runCatching null
                val pages = json.parseToJsonElement(doc.toString(Charsets.UTF_8))
                    .jsonObject["query"]?.jsonObject?.get("pages")?.jsonArray ?: return@runCatching null
                for (page in pages) {
                    val obj = page.jsonObject
                    val title = obj["title"]?.jsonPrimitive?.content?.removePrefix("File:") ?: continue
                    if (!RichExplanationHub.isTitleRelevantToTopic(subject, title)) continue
                    val info = obj["imageinfo"]?.jsonArray?.firstOrNull()?.jsonObject ?: continue
                    val desc = info["descriptionurl"]?.jsonPrimitive?.content
                        ?.takeIf { it.startsWith("https://commons.wikimedia.org/") } ?: continue
                    val thumb = info["thumburl"]?.jsonPrimitive?.content
                        ?.takeIf { it.startsWith("https://upload.wikimedia.org/") } ?: continue
                    fetchDataUri(thumb, deadline)?.let { return@runCatching it to desc }
                }
                null
            }.getOrNull()
        }
        return try {
            withTimeoutOrNull(2_500L) { job.await() }
        } finally {
            job.cancel()
        }
    }
}
