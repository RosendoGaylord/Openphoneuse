package com.phoneuse.livevoice

import android.os.SystemClock

/**
 * Matches spoken requests to stop the current answer without ending the call.
 * Includes English, Hindi, Hinglish, Bengali, and Banglish silence phrases.
 */
object SpeechSilence {
    private val separators = Regex("""[\s,.!।?]+""")
    private val wakePrefix = Regex("""^(?:(?:hey|hi|ok|okay|hello|হে|हे)\s+)?(?:luimas|jarvis|deepx|লুইমাস|জারভিস|जार्विस)\s+""")
    private val command = Regex(
        """(?:(?:please|now|ab|ekhon|बस|अब|प्लीज|प्लीज़|প্লিজ|এখন) )*""" +
            """(?:stop (?:speaking|talking|answering)|be (?:quiet|silent)|stay (?:quiet|silent)|quiet|silence|silent|shh+|""" +
            """(?:chup|silent|चुप|साइलेंट|साइलेंट्) (?:ho ?jao|ho ?ja|हो जाओ|हो जा|रहो|raho)|""" +
            """bolna band karo|बोलना बंद करो|""" +
            """chup (?:koro|thako)|চুপ (?:করো|কর|থাকো|থাক)|kotha bondho koro|কথা বন্ধ করো)(?: please)?""",
    )

    fun matches(raw: String): Boolean {
        if (raw.length > 100) return false
        val clean = raw.lowercase().replace(separators, " ").trim().replace(wakePrefix, "")
        return command.matches(clean)
    }
}

/** Keeps local TTS echo out of the live mic barge-in path. */
object LiveFeedbackAcoustics {
    @Volatile
    private var until = 0L

    fun start() { until = Long.MAX_VALUE }

    fun stop(now: Long = SystemClock.elapsedRealtime()) {
        if (until == Long.MAX_VALUE) until = now + 150L
    }

    fun audible(now: Long = SystemClock.elapsedRealtime()): Boolean = now < until
}
