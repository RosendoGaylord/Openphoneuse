package com.phoneuse.voice

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Bound to one native operation. Free-form screen actions cannot issue a voice ticket. */
class AlarmTicket internal constructor(val summary: String, val kind: Kind = Kind.ALARM) : AbstractCoroutineContextElement(Key) {
    enum class Kind { ALARM, MAIL, HELP }
    fun phrase(language: String): String? = when (kind) {
        Kind.ALARM -> when (language) { "ko" -> "알람 승인"; "en" -> "approve alarm"; else -> null }
        Kind.MAIL -> when (language) { "bn" -> "ইমেইল পাঠাও"; "hi" -> "ईमेल भेजो"; "en" -> "confirm email"; else -> null }
        Kind.HELP -> when (language) { "bn" -> "সাহায্য নাও"; "hi" -> "मदद लो"; "en" -> "approve help"; else -> null }
    }

    companion object Key : CoroutineContext.Key<AlarmTicket> {
        private val sensitive = Regex(
            """(?i)\b(?:otp|pin|passcode|password|cvv|verification code|one.time code)\b|ওটিপি|পাসওয়ার্ড|ओटीपी|पासवर्ड|\p{Nd}{4,}"""
        )
        internal fun canReadMail(to: String, subject: String, body: String): Boolean {
            if (body.length > 600 || to.length > 120 ||
                !to.matches(Regex("""[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+[.][a-zA-Z]{2,}"""))) return false
            val message = "$subject $body"
            return message.none { it.category == CharCategory.FORMAT } && !sensitive.containsMatchIn(message)
        }

        private val generation = AtomicLong()
        fun interrupt() { generation.incrementAndGet() }
    }

    private val original = generation.get()
    private val started = AtomicBoolean()
    private val answered = AtomicBoolean()
    internal fun current() = generation.get() == original
    internal fun disable() { answered.set(true); started.set(true) }
    internal fun begin() = current() && started.compareAndSet(false, true)
    internal fun decide(text: String?, language: String): Boolean? {
        if (!started.get() || !current() || !answered.compareAndSet(false, true)) return null
        val words = text?.trim()?.lowercase() ?: return null
        val expected = phrase(language) ?: return null
        if (words in setOf("cancel", "취소", "বাতিল", "বাতিল করো", "না", "नहीं", "रद्द करो")) return false
        return if (words == expected) true else null
    }
}
