package com.phoneuse.voice

internal object PageSpeech {
    private val notePrefix = Regex("""^(?:save (?:a )?text note|নোট সেভ করো|টেক্সট নোট সেভ করো|नोट सेव करो)[ ,:।]+(.+)$""", RegexOption.IGNORE_CASE)
    fun note(raw: String): String? = notePrefix.matchEntire(raw.trim())?.groupValues?.get(1)?.trim()?.takeIf {
        it.isNotBlank() && it.length <= 8000
    }

    fun newLabels(before: List<String>, after: List<String>) =
        after.distinct().filterNot { it in before }.take(6)

    fun describe(app: String, headings: List<String>, buttons: List<String>, scrollable: Boolean,
                 controlsOnly: Boolean, language: String): String {
        fun compact(values: List<String>) = values.map { it.trim().take(80) }.filter(String::isNotBlank).distinct()
        val controls = compact(buttons)
        val content = compact(headings).filterNot { it in controls }.take(4)
        val titles = when (language.substringBefore('-')) {
            "bn" -> listOf("বাটন", "স্ক্রল করা যায়", "পড়ার মতো লেবেল নেই")
            "hi" -> listOf("बटन", "स्क्रॉल कर सकते हैं", "कोई लेबल नहीं मिला")
            else -> listOf("Controls", "Scrollable", "No readable labels")
        }
        return buildList {
            add(app.take(60))
            if (!controlsOnly) addAll(content)
            if (controls.isNotEmpty()) add(titles[0] + " · " + controls.take(if (controlsOnly) 10 else 5).joinToString(", "))
            if (size == 1) add(titles[2])
            if (scrollable) add(titles[1])
        }.joinToString(". ")
    }
}
