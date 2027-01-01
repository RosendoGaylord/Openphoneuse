package com.phoneuse.vision

/**
 * Lightweight ring buffer of the last 12 visited screen snapshots (text labels only, zero bitmaps
 * retained in memory) so Luimas can answer follow-ups like "what was on the previous screen?".
 */
data class ScreenMemoryEntry(
    val timestampMs: Long,
    val packageName: String,
    val textSnippet: String,
    val ocrUsed: Boolean = false,
)

object LiveScreenMemoryEngine {
    private const val MAX_ENTRIES = 12
    private val history = ArrayList<ScreenMemoryEntry>(MAX_ENTRIES)

    @Synchronized
    fun record(packageName: String, textSnippet: String, ocrUsed: Boolean = false) {
        val clean = textSnippet.trim().take(1_200)
        if (clean.isEmpty()) return
        val last = history.lastOrNull()
        if (last != null && last.packageName == packageName && last.textSnippet == clean) return
        if (history.size >= MAX_ENTRIES) history.removeAt(0)
        history.add(ScreenMemoryEntry(System.currentTimeMillis(), packageName, clean, ocrUsed))
    }

    @Synchronized
    fun recent(limit: Int = 5): List<ScreenMemoryEntry> =
        history.takeLast(limit.coerceIn(1, MAX_ENTRIES)).reversed()

    @Synchronized
    fun previous(): ScreenMemoryEntry? =
        if (history.size >= 2) history[history.size - 2] else history.lastOrNull()

    @Synchronized
    fun search(query: String): List<ScreenMemoryEntry> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return recent(5)
        return history.filter { it.packageName.lowercase().contains(q) || it.textSnippet.lowercase().contains(q) }.reversed()
    }

    @Synchronized
    fun clear() {
        history.clear()
    }
}
