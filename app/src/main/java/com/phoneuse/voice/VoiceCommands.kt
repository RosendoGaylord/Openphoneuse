package com.phoneuse.voice

internal fun isEndVoice(words: String): Boolean =
    words.trim().trimEnd('.', '!', '?', '।').trim().lowercase() in setOf(
        "stop", "end voice", "stop listening", "থামো", "থাম", "ভয়েস বন্ধ করো", "শোনা বন্ধ করো",
        "রুকো", "रुको", "बंद करो", "그만", "종료",
    )
