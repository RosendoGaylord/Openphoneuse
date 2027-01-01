package com.phoneuse.localbrain

import com.phoneuse.knowledge.VisualBrief

/**
 * Pure-JVM prompt builder grounding on-device LiteRT-LM models (`Qwen 3`, `Qwen 2.5`, `Gemma 4`)
 * with keyless live web context from `ParallelKnowledgeMatrix` ($0 Perplexity-style local RAG).
 */
object OfflineRagPrompt {
    fun build(question: String, brief: VisualBrief?): String {
        val q = question.trim()
        val bullets = brief?.bullets?.take(5).orEmpty()
        if (brief == null || bullets.isEmpty()) return q
        val sourceLine = brief.platforms.take(5).joinToString(", ").ifBlank { "Public web sources" }
        val contextBlock = bullets.joinToString("\n") { "- ${it.take(260)}" }
        return buildString {
            append("Use the live web facts below (from ").append(sourceLine).append(") to answer clearly and concisely in the same language as the user's question.\n\n")
            append("Live facts for ").append(brief.title.ifBlank { brief.topic }).append(":\n")
            append(contextBlock).append("\n\n")
            append("User question: ").append(q)
        }
    }
}
