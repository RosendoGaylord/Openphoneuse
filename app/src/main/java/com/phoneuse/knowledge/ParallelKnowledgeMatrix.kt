package com.phoneuse.knowledge

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Keyless parallel public knowledge aggregator ($0 core).
 * Queries simultaneously on a bounded IO pool:
 *   1. Wikipedia REST Summary (EN, plus BN/HI when script matches)
 *   2. Wikidata Entity Graph
 *   3. DuckDuckGo Instant Answer
 *   4. Google News RSS
 *   5. Hacker News Algolia
 *   6. OpenLibrary books
 *   7. arXiv preprints
 */
object ParallelKnowledgeMatrix {
    private const val UA = "Luimas/Android (ai.luimas.assistant)"
    private const val MAX_BYTES = 512_000
    private const val CACHE_MAX = 48
    private const val CACHE_TTL_MS = 15 * 60_000L

    private val json = Json { ignoreUnknownKeys = true }
    private val pool = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(8))

    private data class CacheEntry(val brief: VisualBrief, val savedAtMs: Long)

    private val cache = object : LinkedHashMap<String, CacheEntry>(CACHE_MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?) = size > CACHE_MAX
    }

    fun detectWikiLang(topic: String): String = when {
        topic.any { it.code in 0x0980..0x09FF } -> "bn"
        topic.any { it.code in 0x0900..0x097F } -> "hi"
        else -> "en"
    }

    fun clearCache() {
        synchronized(cache) { cache.clear() }
    }

    suspend fun lookup(rawTopic: String, timeoutMs: Long = 4_500L): VisualBrief {
        val topic = RichExplanationHub.normalizeTopic(rawTopic)
        if (topic.isBlank()) {
            return VisualBrief(topic = "", title = "", subtitle = "", summary = "", bullets = emptyList())
        }
        val cacheKey = topic.lowercase()
        val now = System.currentTimeMillis()
        synchronized(cache) {
            cache[cacheKey]?.takeIf { now - it.savedAtMs < CACHE_TTL_MS }?.let { return it.brief }
        }

        val lang = detectWikiLang(topic)
        val collected = Collections.synchronizedList(mutableListOf<PlatformHit>())
        val jobs = buildList {
            add(pool.async { runCatching { fetchWikipedia(topic, lang) }.getOrNull()?.let { collected.add(it) } })
            if (lang != "en") {
                add(pool.async { runCatching { fetchWikipedia(topic, "en") }.getOrNull()?.let { collected.add(it) } })
            }
            add(pool.async { runCatching { fetchWikidata(topic, lang) }.getOrNull()?.let { collected.add(it) } })
            add(pool.async { runCatching { fetchDuckDuckGo(topic) }.getOrNull()?.let { collected.add(it) } })
            add(pool.async { runCatching { fetchGoogleNewsRss(topic) }.getOrNull()?.let { collected.add(it) } })
            add(pool.async { runCatching { fetchHackerNews(topic) }.getOrNull()?.let { collected.add(it) } })
            add(pool.async { runCatching { fetchOpenLibrary(topic) }.getOrNull()?.let { collected.add(it) } })
            add(pool.async { runCatching { fetchArxiv(topic) }.getOrNull()?.let { collected.add(it) } })
        }

        withTimeoutOrNull(timeoutMs) { jobs.joinAll() }
        jobs.forEach { if (!it.isCompleted) it.cancel() }
        val hits = synchronized(collected) { collected.toList() }

        val brief = RichExplanationHub.mergeHits(topic, hits)
        if (brief.bullets.isNotEmpty() || brief.sources.isNotEmpty()) {
            synchronized(cache) { cache[cacheKey] = CacheEntry(brief, now) }
        }
        return brief
    }

    private fun httpGet(url: String, accept: String = "application/json"): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 2_500
            readTimeout = 3_200
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", accept)
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8_192)
            conn.inputStream.use { input ->
                while (out.size() < MAX_BYTES) {
                    val n = input.read(buf, 0, minOf(buf.size, MAX_BYTES - out.size()))
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
            out.toString(StandardCharsets.UTF_8.name())
        } finally {
            conn.disconnect()
        }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun fetchWikipedia(topic: String, lang: String): PlatformHit? {
        val slug = enc(topic.replace(" ", "_"))
        val body = httpGet("https://$lang.wikipedia.org/api/rest_v1/page/summary/$slug") ?: return null
        val obj = json.parseToJsonElement(body).jsonObject
        val title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val desc = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val extract = obj["extract"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (extract.isBlank()) return null
        val thumb = obj["thumbnail"]?.jsonObject?.get("source")?.jsonPrimitive?.contentOrNull.orEmpty()
        val pageUrl = obj["content_urls"]?.jsonObject?.get("desktop")?.jsonObject?.get("page")?.jsonPrimitive?.contentOrNull.orEmpty()
        return PlatformHit(
            platform = "Wikipedia ($lang)",
            title = title,
            subtitle = desc,
            lines = extract.split(Regex("""(?<=[.!?।])\s+""")).filter { it.length > 15 }.take(4),
            imageUrl = thumb,
            sources = if (pageUrl.isNotBlank()) listOf(BriefSource(title, pageUrl, "Wikipedia")) else emptyList(),
            priority = if (lang == "en") 90 else 95,
            wikibaseId = obj["wikibase_item"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }

    private fun fetchWikidata(topic: String, lang: String): PlatformHit? {
        val body = httpGet("https://www.wikidata.org/w/api.php?action=wbsearchentities&search=${enc(topic)}&language=$lang&format=json&limit=2")
            ?: return null
        val first = json.parseToJsonElement(body).jsonObject["search"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
        val label = first["label"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val desc = first["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val qid = first["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val url = first["concepturi"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (label.isBlank() && desc.isBlank()) return null
        return PlatformHit(
            platform = "Wikidata",
            title = label,
            subtitle = desc,
            lines = if (desc.isNotBlank()) listOf("$label — $desc") else emptyList(),
            stats = if (qid.isNotBlank()) listOf(BriefMetric("Entity", qid)) else emptyList(),
            sources = if (url.isNotBlank()) listOf(BriefSource("$label ($qid)", url, "Wikidata")) else emptyList(),
            priority = 70,
            wikibaseId = qid,
        )
    }

    private fun fetchDuckDuckGo(topic: String): PlatformHit? {
        val body = httpGet("https://api.duckduckgo.com/?q=${enc(topic)}&format=json&no_html=1&skip_disambig=1") ?: return null
        val obj = json.parseToJsonElement(body).jsonObject
        val abstract = obj["AbstractText"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val heading = obj["Heading"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val url = obj["AbstractURL"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (abstract.isBlank()) return null
        return PlatformHit(
            platform = "DuckDuckGo",
            title = heading,
            lines = listOf(abstract.take(320)),
            sources = if (url.isNotBlank()) listOf(BriefSource(heading.ifBlank { topic }, url, "DuckDuckGo")) else emptyList(),
            priority = 80,
        )
    }

    private fun fetchGoogleNewsRss(topic: String): PlatformHit? {
        val xml = httpGet("https://news.google.com/rss/search?q=${enc(topic)}&hl=en-IN&gl=IN&ceid=IN:en", "application/xml,text/xml")
            ?: return null
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        val doc = factory.newDocumentBuilder().parse(xml.byteInputStream(StandardCharsets.UTF_8))
        val items = doc.getElementsByTagName("item")
        val lines = mutableListOf<String>()
        val sources = mutableListOf<BriefSource>()
        for (i in 0 until minOf(items.length, 3)) {
            val el = items.item(i).childNodes
            var title = ""
            var link = ""
            for (j in 0 until el.length) {
                when (el.item(j).nodeName) {
                    "title" -> title = el.item(j).textContent.orEmpty().trim()
                    "link" -> link = el.item(j).textContent.orEmpty().trim()
                }
            }
            if (title.isNotBlank()) {
                lines.add("News: $title")
                if (link.isNotBlank()) sources.add(BriefSource(title, link, "Google News"))
            }
        }
        if (lines.isEmpty()) return null
        return PlatformHit(platform = "Google News", lines = lines, sources = sources, priority = 55)
    }

    private fun fetchHackerNews(topic: String): PlatformHit? {
        val body = httpGet("https://hn.algolia.com/api/v1/search?query=${enc(topic)}&hitsPerPage=3") ?: return null
        val hits = json.parseToJsonElement(body).jsonObject["hits"]?.jsonArray ?: return null
        val sources = mutableListOf<BriefSource>()
        val lines = mutableListOf<String>()
        for (el in hits) {
            val h = el.jsonObject
            val title = h["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val url = h["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (title.isNotBlank() && url.startsWith("https://")) {
                lines.add("HN: $title")
                sources.add(BriefSource(title, url, "Hacker News"))
            }
        }
        if (lines.isEmpty()) return null
        return PlatformHit(platform = "Hacker News", lines = lines, sources = sources, priority = 40)
    }

    private fun fetchOpenLibrary(topic: String): PlatformHit? {
        val body = httpGet("https://openlibrary.org/search.json?q=${enc(topic)}&limit=2") ?: return null
        val docs = json.parseToJsonElement(body).jsonObject["docs"]?.jsonArray ?: return null
        val sources = mutableListOf<BriefSource>()
        val lines = mutableListOf<String>()
        for (el in docs) {
            val d = el.jsonObject
            val title = d["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val author = d["author_name"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.contentOrNull.orEmpty()
            val key = d["key"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (title.isNotBlank()) {
                lines.add(if (author.isNotBlank()) "Book: $title — $author" else "Book: $title")
                if (key.startsWith("/works/")) {
                    sources.add(BriefSource(title, "https://openlibrary.org$key", "OpenLibrary"))
                }
            }
        }
        if (lines.isEmpty()) return null
        return PlatformHit(platform = "OpenLibrary", lines = lines, sources = sources, priority = 35)
    }

    private fun fetchArxiv(topic: String): PlatformHit? {
        val xml = httpGet("https://export.arxiv.org/api/query?search_query=all:${enc(topic)}&max_results=2", "application/atom+xml,text/xml")
            ?: return null
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        val doc = factory.newDocumentBuilder().parse(xml.byteInputStream(StandardCharsets.UTF_8))
        val entries = doc.getElementsByTagName("entry")
        val lines = mutableListOf<String>()
        val sources = mutableListOf<BriefSource>()
        for (i in 0 until minOf(entries.length, 2)) {
            val children = entries.item(i).childNodes
            var title = ""
            var id = ""
            for (j in 0 until children.length) {
                when (children.item(j).nodeName) {
                    "title" -> title = children.item(j).textContent.orEmpty().replace(Regex("""\s+"""), " ").trim()
                    "id" -> id = children.item(j).textContent.orEmpty().trim()
                }
            }
            if (title.isNotBlank()) {
                lines.add("Paper: $title")
                if (id.startsWith("http")) sources.add(BriefSource(title, id, "arXiv"))
            }
        }
        if (lines.isEmpty()) return null
        return PlatformHit(platform = "arXiv", lines = lines, sources = sources, priority = 45)
    }
}
