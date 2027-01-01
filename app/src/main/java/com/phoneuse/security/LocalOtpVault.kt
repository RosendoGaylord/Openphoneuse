package com.phoneuse.security

/**
 * RAM-only, zero-server vault for one-time verification codes (OTP).
 *
 * - Never writes OTP digits to disk, SQLite, SharedPreferences, or logs.
 * - Never returns OTP digits in metadata responses sent to cloud LLMs.
 * - Auto-expires after [TTL_MS] (5 minutes) and clears after successful local injection.
 */
object LocalOtpVault {
    const val TTL_MS: Long = 5L * 60L * 1000L

    data class OtpEntry(
        val code: String,
        val sourcePackage: String,
        val capturedAtMs: Long,
        val sourceKind: String,
    )

    data class OtpMetadata(
        val available: Boolean,
        val digits: Int,
        val sourcePackage: String,
        val sourceKind: String,
        val ageSeconds: Long,
    )

    private val OTP_CONTEXT = Regex(
        """(?i)\b(otp|one[ _-]?time[ _-]?(?:password|passcode|code|pin)|verification[ _-]?code|security[ _-]?code|auth(?:entication)?[ _-]?code|login[ _-]?code|2fa|mfa|passcode)\b|ওটিপি|ভেরিফিকেশন\s*কোড|কোড|ओटीपी|सत्यापन\s*कोड|कोड|인증\s*번호|인증\s*코드|확인\s*번호""",
    )

    private val OTP_FIELD = Regex(
        """(?i)(?<![a-z])(otp|one[ _-]?time[ _-]?(?:password|code|pin)|verification[ _-]?code|verify[ _-]?code|auth[ _-]?code|2fa|mfa|sms[ _-]?code|enter[ _-]?code)(?![a-z])|ওটিপি|ভেরিফিকেশন|ओटीपी|सत्यापन|인증\s*번호""",
    )

    private val PASSWORD_FIELD = Regex(
        """(?i)(?<![a-z])(password|passcode|passwd|pwd|pin|login[ _-]?pin|mpin|upi[ _-]?pin|atm[ _-]?pin)(?![a-z])|পাসওয়ার্ড|পাসওয়ার্ড|পিন|पासवर्ड|पिन|비밀\s*번호|패스워드""",
    )

    // Matches 4-8 digit numeric codes not glued to commas, currency, or decimals (allows trailing sentence period).
    private val DIGIT_CODE = Regex("""(?<![\d,₹$€£])(?<!\d\.)(\d{4,8})(?![\d,원])(?!\.\d)""")

    // Years like 2024..2035 are skipped when another candidate exists.
    private val LIKELY_YEAR = Regex("""^20[2-3]\d$""")

    // Amounts/reference numbers preceded by currency symbols or "rs"/"inr"/"ref"/"txn"/"a/c".
    private val NON_OTP_PREFIX = Regex("""(?i)(?:rs\.?|inr|usd|bdt|amt|amount|ref|txn|utr|a/c|acct|account|order|id|bal|balance|ending|xx+|x{2,})\s*[:\-]?\s*$""")

    // Keyword right before/after a candidate earns high confidence.
    private val NEAR_KEYWORD = Regex(
        """(?i)\b(otp|code|pin|passcode|verification)\b|ওটিপি|কোড|ओटीपी|कोड|인증""",
    )

    @Volatile
    private var current: OtpEntry? = null

    /**
     * Pure OTP extractor safe for JVM unit tests.
     * Prefers the 4-8 digit sequence closest to an OTP keyword and ignores amounts/years/account numbers.
     */
    fun extractOtp(text: String): String? {
        if (text.isBlank()) return null
        val normalized = normalizeDigits(text)
        val ctxMatch = OTP_CONTEXT.find(normalized) ?: return null
        val candidates = DIGIT_CODE.findAll(normalized).mapNotNull { m ->
            val value = m.groupValues[1]
            val before = normalized.substring(maxOf(0, m.range.first - 20), m.range.first)
            if (NON_OTP_PREFIX.containsMatchIn(before)) return@mapNotNull null

            val after = normalized.substring(m.range.last + 1, minOf(normalized.length, m.range.last + 20))
            val distance = kotlin.math.abs(m.range.first - ctxMatch.range.first)
            var score = 100 - minOf(distance, 90)
            if (value.length == 6) score += 20
            else if (value.length == 4) score += 15
            else if (value.length == 5 || value.length == 8) score += 5
            if (NEAR_KEYWORD.containsMatchIn(before) || NEAR_KEYWORD.containsMatchIn(after)) score += 25
            if (LIKELY_YEAR.matches(value)) score -= 40
            Triple(value, score, m.range.first)
        }.toList()

        return candidates.maxByOrNull { it.second }?.takeIf { it.second > 0 }?.first
    }

    /** Converts Bengali/Devanagari numerals to ASCII 0-9 for consistent matching. */
    fun normalizeDigits(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                in '০'..'৯' -> sb.append(('0' + (ch - '০')))
                in '०'..'९' -> sb.append(('0' + (ch - '०')))
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /** Store an OTP in RAM from notification text. Returns true only if a code was extracted (never returns the code). */
    fun storeFromNotification(
        text: String,
        packageName: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val code = extractOtp(text) ?: return false
        current = OtpEntry(
            code = code,
            sourcePackage = packageName,
            capturedAtMs = nowMs,
            sourceKind = "notification",
        )
        return true
    }

    /** Store an OTP in RAM extracted locally from the Messages app via Accessibility. */
    fun storeFromLocalSms(
        text: String,
        packageName: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val code = extractOtp(text) ?: return false
        current = OtpEntry(
            code = code,
            sourcePackage = packageName,
            capturedAtMs = nowMs,
            sourceKind = "sms_screen",
        )
        return true
    }

    /** Returns safe non-secret metadata for AI decision-making (ZERO digits exposed). */
    fun peekMetadata(nowMs: Long = System.currentTimeMillis()): OtpMetadata? {
        val e = current ?: return null
        val ageMs = (nowMs - e.capturedAtMs).coerceAtLeast(0L)
        if (ageMs > TTL_MS) {
            current = null
            return null
        }
        return OtpMetadata(
            available = true,
            digits = e.code.length,
            sourcePackage = e.sourcePackage,
            sourceKind = e.sourceKind,
            ageSeconds = ageMs / 1000L,
        )
    }

    /** Internal on-device read (never pass this value to cloud APIs or logs). */
    internal fun peekCode(nowMs: Long = System.currentTimeMillis()): String? {
        val e = current ?: return null
        if ((nowMs - e.capturedAtMs) > TTL_MS) {
            current = null
            return null
        }
        return e.code
    }

    /** Wipes the OTP from RAM after successful injection (or cancel). */
    fun clear() {
        current = null
    }

    fun isOtpField(label: String): Boolean = OTP_FIELD.containsMatchIn(label)

    fun isPasswordOnlyField(isPasswordFlag: Boolean, label: String): Boolean {
        if (isOtpField(label)) return false
        return isPasswordFlag || PASSWORD_FIELD.containsMatchIn(label)
    }

    /** Localized prompt telling the user the keyboard is open for their password. */
    fun passwordKeyboardPrompt(languageHint: String = "auto"): String {
        val l = languageHint.trim().lowercase()
        return when {
            l.startsWith("bn") || l.contains("bang") || l.contains("beng") ->
                "আপনার পাসওয়ার্ড লিখুন, আমি কীবোর্ড বের করে দিয়েছি।"
            l.startsWith("hi") || l.contains("hind") ->
                "अपना पासवर्ड डालें, मैंने कीबोर्ड खोल दिया है।"
            else ->
                "Please enter your password — I've brought up the keyboard."
        }
    }
}
