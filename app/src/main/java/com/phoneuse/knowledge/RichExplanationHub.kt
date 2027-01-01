package com.phoneuse.knowledge

import java.text.Normalizer
import java.util.Locale

/**
 * Pure-JVM topic normalization, relevance filtering, and brief formatting helpers
 * shared by [ParallelKnowledgeMatrix] and [SourceIllustration].
 */
object RichExplanationHub {
    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "that", "this", "from", "into", "about", "what", "who", "when",
        "where", "why", "how", "tell", "explain", "show", "give", "please", "file", "image", "photo",
        "jpg", "jpeg", "png", "webp", "svg", "gif", "of", "in", "on", "at", "to", "a", "an", "is",
        "are", "was", "were", "by", "as", "or",
    )

    fun normalizeTopic(raw: String): String {
        val cleaned = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)
            .replace(Regex("""\s+"""), " ")
            .trim()
        return cleaned.removeSuffix("?").removeSuffix("।").trim()
    }

    fun tokenize(text: String): Set<String> =
        Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFKC)
            .split(Regex("""[^\p{L}\p{N}\u0980-\u09FF\u0900-\u097F]+"""))
            .map { it.trim() }
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .toSet()

    fun isTitleRelevantToTopic(topic: String, candidateTitle: String): Boolean {
        val topicTokens = tokenize(topic)
        if (topicTokens.isEmpty()) return false
        val titleLower = candidateTitle.lowercase(Locale.ROOT)
        if (titleLower.endsWith(".svg") || "logo" in titleLower || "icon" in titleLower || "flag_of_" in titleLower) {
            return false
        }
        val titleTokens = tokenize(candidateTitle)
        if (titleTokens.isEmpty()) return false
        val overlap = topicTokens.intersect(titleTokens).size
        return overlap >= 1 && (topicTokens.size <= 2 || overlap * 2 >= topicTokens.size)
    }

    fun mergeHits(topic: String, hits: List<PlatformHit>): VisualBrief {
        val sorted = hits.sortedByDescending { it.priority }
        val primary = sorted.firstOrNull { it.lines.isNotEmpty() || it.subtitle.isNotBlank() }
        val title = primary?.title?.ifBlank { topic } ?: topic
        val subtitle = primary?.subtitle.orEmpty()
        val bullets = sorted
            .flatMap { it.lines }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(8)
        val summary = bullets.take(2).joinToString(" ").ifBlank { subtitle }
        val imageUrl = sorted.firstOrNull { it.imageUrl.isNotBlank() }?.imageUrl.orEmpty()
        val stats = sorted.flatMap { it.stats }.distinctBy { it.label }.take(6)
        val sources = sorted.flatMap { it.sources }.distinctBy { it.url }.take(12)
        val platforms = sorted.map { it.platform }.distinct()
        return VisualBrief(
            topic = topic,
            title = title,
            subtitle = subtitle,
            summary = summary,
            bullets = bullets,
            imageUrl = imageUrl,
            stats = stats,
            sources = sources,
            platforms = platforms,
        )
    }
}
