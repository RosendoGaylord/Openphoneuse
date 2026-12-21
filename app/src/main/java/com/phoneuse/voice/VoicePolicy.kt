package com.phoneuse.voice

/** Rules for short, local follow-ups. Never guess a target and execute in one step. */
internal object VoicePolicy {
    private val spaces = Regex("\\s+")
    fun clean(raw: String) = raw.trim().trimEnd('.', '!', '?', '।').lowercase().replace(spaces, " ")
    fun action(raw: String): String = when (val word = clean(raw)) {
        "what is on this page", "what's on this page", "what is on my screen", "describe screen",
        "what's on my screen", "what's on the screen", "এই পেজে কি আছে", "এই পেজে কী আছে", "পেজে কি কি আছে",
        "স্ক্রিনে কি আছে", "স্ক্রিনে কী আছে", "স্ক্রিনে কি কি আছে", "স্ক্রিনে কী কী আছে", "स्क्रीन पर क्या है" -> "screen overview"
        "read buttons", "list buttons", "কোন কোন বাটন আছে", "বাটনগুলো বলো", "बटन बताओ" -> "read controls"
        "scroll down and read", "next page and read", "নিচে গিয়ে পড়ো", "নিচে স্ক্রল করে পড়ো", "नीचे स्क्रॉल करके पढ़ो" -> "scroll and read"
        "scroll up and read", "উপরে স্ক্রল করে পড়ো", "ऊपर स्क्रॉल करके पढ़ो" -> "scroll back and read"
        "read this screen", "এই পেজটা পড়ো", "স্ক্রিনটা পড়ে শোনাও", "পড়ে শোনাও", "यह पेज पढ़ो" -> "read screen"
        "read next", "বাকি পড়ো", "বাকিটা পড়ো", "आगे पढ़ो" -> "read more"
        "নম্বর দেখাও","नंबर दिखाओ" -> "show numbers"
        "গ্রিড দেখাও","ग्रिड दिखाओ" -> "show grid"
        "স্ক্রিন পড়ো","स्क्रीन पढ़ो","read this page" -> "read screen"
        "সার্চ দাও","सर्च करो","search that","search for it" -> "search now"
        "ব্রাউজার খোলো","ब्राउज़र खोलो" -> "open browser"
        "ফিরে যাও","পিছিয়ে যাও","वापस","go back please" -> "back"
        "নিচে যাও","নিচে স্ক্রল করো","नीचे स्क्रॉल करो","scroll further","page down" -> "scroll down"
        "উপরে যাও","উপরে স্ক্রল করো","ऊपर स्क्रॉल करो","page up" -> "scroll up"
        "সার্চ বারে যাও","सर्च बार खोलो","select search","click search bar","focus the search bar" -> "focus search"
        "সাহায্য করো","मदद करो","sos","help me call my helper" -> "call my helper"
        "নিশ্চিত করো","हेल्पर कन्फर्म करो" -> "confirm helper"
        "বাতিল","रद्द करो","never mind" -> "cancel"
        "আবার পড়ো","फिर से पढ़ो" -> "read it back"
        "শেষ শব্দ মুছো","आखिरी शब्द हटाओ" -> "delete last word"
        "মুছে দাও সব লেখা","टेक्स्ट साफ करो" -> "clear field"
        "what app is this","where am i on my phone","কোন অ্যাপ খোলা","कौन सा ऐप खुला है" -> "current app"
        "do the same","same again","আবার করো","फिर से करो" -> "again"
        "search now please","search করো","search करो" -> "search now"
        "scroll নিচে","scroll नीचे" -> "scroll down"
        "scroll উপরে","scroll ऊपर" -> "scroll up"
        "সার্চ বার দেখতে পাচ্ছ","सर्च बार दिख रहा है","do you see the search bar" -> "can you see the search bar"
        "open the previous app","go to the previous app","previous app","আগের অ্যাপ খোলো","पिछला ऐप खोलो" -> "the previous app"
        "cancel task","stop task","কাজ বাতিল করো","काम रद्द करो" -> "cancel"
        "confirm tap","চাপ নিশ্চিত করো","टैप पक्का करो" -> "confirm tap"
        "সেটা","ওটাই","वही वाला","वही" -> "that one"
        "আবার","दोबारा","repeat that" -> "again"
        "search bar দেখতে পাচ্ছ","search bar दिख रहा है","can you see a search bar" -> "can you see the search bar"
        "search bar খোলো","search bar खोलो","সার্চ বার খোলো" -> "focus search"
        "numbers দেখাও","numbers दिखाओ","নাম্বার দেখাও" -> "show numbers"
        "গ্রিড সরাও","नंबर हटाओ","নম্বর সরাও" -> "hide numbers"
        "আরও পড়ো","और पढ़ो" -> "read more"
        "ডিক্টেশন বন্ধ করো","डिक्टेशन बंद करो" -> "stop dictation"
        "ডিক্টেশন শুরু করো","डिक्टेशन शुरू करो" -> "start dictation"
        "stop the task","cancel the task","বাতিল করো","रद्द कर दो" -> "cancel"
        else -> localPick.matchEntire(word)?.let { "click number " + it.groupValues[1] } ?: word
    }

    private val localPick = Regex("""(?:নম্বর |নাম্বার |नंबर |number )?([\p{Nd}]{1,2}|এক|দুই|তিন|চার|পাঁচ|ছয়|সাত|আট|নয়|एक|दो|तीन|चार|पाँच|छह|सात|आठ|नौ)(?: নম্বর| नंबर)? (?:ক্লিক করো|চাপো|टैप करो|क्लिक करो|दबाओ|click করো|click करो)""")
    fun stop(text: String) = clean(text) in setOf("stop", "stop the task", "cancel the task", "বাতিল করো", "रद्द कर दो", "stop task", "cancel task", "কাজ বাতিল করো", "काम रद्द करो", "থামো", "কাজ বন্ধ করো", "रुको", "काम रोको")
    fun interrupt(text: String) = stop(text) || clean(text) in setOf("interrupt","stop speaking","চুপ করো","चुप रहो")
    fun yes(s: String) = s in setOf("yes","yes please","হ্যাঁ","হ্যা","हाँ","हां")
    fun no(s: String) = s in setOf("no","না","नहीं","cancel")
    fun fresh(age: Long) = age in 0L..45000L

    private val there = Regex("^(?:type (?:there|in it)|write there|ওখানে type করো|वहाँ type करो|ওখানে টাইপ করো|वहाँ टाइप करो|ওখানে লেখো|সেখানে লিখো|वहाँ लिखो|वहां लिखो)(?: +(.+))?$", RegexOption.IGNORE_CASE)
    private val typing = Regex("^(?:type (?:here )?|লেখো |লিখো |लिखो )(.+)$", RegexOption.IGNORE_CASE)
    fun typed(raw: String): String? {
        val text = raw.trim().replaceFirst(dictationComma, "$1 ")
        val match = there.matchEntire(text) ?: typing.matchEntire(text)
        return match?.groups?.get(1)?.value
    }
    private val dictationComma = Regex("(?i)^(type there|write there|type in it), +")
    fun contextualTyping(raw: String) = there.matches(raw.trim().replaceFirst(dictationComma, "$1 "))

    private val replaceLast = Regex("^(?:replace last word with|change the last word to|শেষ শব্দ বদলে লেখো|आखिरी शब्द बदलो) +(.+)$", RegexOption.IGNORE_CASE)
    fun correction(raw: String) = replaceLast.matchEntire(raw.trim())?.groupValues?.get(1)
    fun correct(old: String, replacement: String): String? {
        val end = old.trimEnd()
        if (end.isEmpty() || replacement.isBlank()) return null
        return end.take(end.indexOfLast { it.isWhitespace() } + 1) + replacement + old.drop(end.length)
    }

    private val sensitive = Regex(
        """(?:^|[^\p{L}\p{M}])(?:send|pay|purchase|buy|delete|remove account|place order|transfer|পাঠান|পাঠাও|মুছুন|কিনুন|পেমেন্ট|भेजें|भेजो|हटाएं|खरीदें|भुगतान)(?:$|[^\p{L}\p{M}])""",
        RegexOption.IGNORE_CASE
    )
    fun needsTapConfirmation(label: String) = sensitive.containsMatchIn(label)
    fun chromeName(key: String) = when (key) {
        "ক্রোম", "क्रोम" -> "chrome"
        else -> key
    }

    fun <T> choose(items: List<T>, number: Int?, key: String, label: (T) -> String): T? {
        if (number != null) return items.getOrNull(number - 1)
        if (key.isBlank()) return null
        return items.singleOrNull { label(it) == key }
    }

    fun repeatDirection(request: String, direction: String, age: Long): String? =
        direction.takeIf { request in setOf("again","scroll again","আরও","फिर से") &&
            fresh(age) && it in setOf("scroll up","scroll down") }

    // Score normalized labels only. Dissimilar labels never become a generic fallback.
    fun distance(key: String, candidate: String): Int {
        if (key == candidate) return 0
        if (key.length !in 4..32 || candidate.length !in 3..34 || kotlin.math.abs(key.length-candidate.length)>2) return 99
        // A voice transcription like Senator and a label like CineTor share this sound pattern.
        if (key.length >= 6 && candidate.length >= 6 && key.all { it in 'a'..'z' } && candidate.all { it in 'a'..'z' }) {
            fun sounds(s: String) = (if (s.startsWith("ci") || s.startsWith("ce")) "s"+s.drop(1) else s)
                .filterNot { it in "aeiou" }
            val pattern = sounds(key)
            if (pattern.length >= 4 && pattern == sounds(candidate)) return 2
        }
        val row = IntArray(candidate.length+1) { it }
        for (i in key.indices) {
            var diagonal = row[0]
            row[0] = i+1
            for (j in candidate.indices) {
                val old = row[j+1]
                row[j+1] = minOf(row[j]+1, old+1, diagonal + if (key[i]==candidate[j]) 0 else 1)
                diagonal = old
            }
        }
        return row.last().takeIf { it <= if (key.length >= 6) 2 else 1 } ?: 99
    }
    fun speechTag(text: String, default: String): String {
        val bn = text.count { it in '\u0980'..'\u09ff' }
        val hi = text.count { it in '\u0900'..'\u097f' }
        return when {
            bn >= 2 && bn > hi -> "bn-IN"
            hi >= 2 && hi > bn -> "hi-IN"
            text.count { it in 'a'..'z' || it in 'A'..'Z' } >= 3 -> "en-IN"
            else -> default
        }
    }
}
