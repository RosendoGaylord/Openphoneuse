package com.phoneuse.voice

/** Display-only, transient speech preview. Never used as a command or persisted. */
internal data class VoiceCaption(val text: String = "", val reply: Boolean = false) {
    companion object {
        fun command(words: String) = VoiceCaption(short(words))
        fun result(words: String) = VoiceCaption(short(words), reply = true)

        private val whitespace = Regex("""\s+""")

        private fun short(words: String): String {
            val clean = words.trim().replace(whitespace, " ")
            if (clean.length <= 180) return clean
            val end = if (clean[179].isHighSurrogate()) 179 else 180
            return clean.substring(0, end).trimEnd() + "…"
        }
    }

    fun live(phase: String): String? = when {
        phase.isEmpty() || phase == "Paused" || phase.startsWith("Standby") -> null
        // A result replaces the command only when actual reply text was provided.
        phase == "Speaking" || (phase == "Working" && reply) ->
            if (reply && text.isNotEmpty()) text else "Speaking…"
        phase == "Listening" -> if (!reply && text.isNotEmpty()) text else "Listening…"
        phase == "Thinking" || phase == "Working" ->
            "$phase…" + if (!reply && text.isNotEmpty()) " · $text" else ""
        else -> "$phase…"
    }
}

/** Both overlay windows use TOP | CENTER_HORIZONTAL; prefer below, flip above near the bottom. */
internal fun captionPosition(
    screenWidth: Int, screenHeight: Int, robotX: Int, robotY: Int, robotHeight: Int,
    width: Int, height: Int, gap: Int,
): Pair<Int, Int> {
    val horizontal = ((screenWidth - width) / 2).coerceAtLeast(0)
    val bottom = (screenHeight - height).coerceAtLeast(0)
    val below = robotY + robotHeight + gap
    val top = if (below <= bottom) below else robotY - gap - height
    return robotX.coerceIn(-horizontal, horizontal) to top.coerceIn(0, bottom)
}
