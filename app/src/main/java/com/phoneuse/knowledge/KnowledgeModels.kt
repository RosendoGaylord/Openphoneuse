package com.phoneuse.knowledge

data class BriefSource(
    val title: String,
    val url: String,
    val platform: String = "",
)

data class BriefMetric(
    val label: String,
    val value: String,
)

data class PlatformHit(
    val platform: String,
    val title: String = "",
    val subtitle: String = "",
    val lines: List<String> = emptyList(),
    val imageUrl: String = "",
    val sources: List<BriefSource> = emptyList(),
    val stats: List<BriefMetric> = emptyList(),
    val priority: Int = 50,
    val wikibaseId: String = "",
)

data class VisualBrief(
    val topic: String,
    val title: String,
    val subtitle: String,
    val summary: String,
    val bullets: List<String>,
    val imageUrl: String = "",
    val imageDataUri: String = "",
    val stats: List<BriefMetric> = emptyList(),
    val sources: List<BriefSource> = emptyList(),
    val platforms: List<String> = emptyList(),
    val generatedAtMs: Long = System.currentTimeMillis(),
)
