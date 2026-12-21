package com.phoneuse.agent

/** Use field metadata only, never the draft itself. Shared by the agent and local voice edits. */
internal object TextEntryPolicy {
    private val password = Regex(
        """비밀\s*번호|암호(?!화)|패스워드|পাসওয়ার্ড|ওটিপি|পিন কোড|पासवर्ड|ओटीपी|पिन कोड|(?<![a-z])(password|passcode|passwd|pwd|pin|otp|one[ _-]?time[ _-]?(password|code|pin)|verification[ _-]?code|2fa|mfa)(?![a-z])""",
        RegexOption.IGNORE_CASE,
    )
    private val sensitive = Regex(
        """카드\s*번호|주민\s*(등록)?\s*번호|보안\s*코드|외국인\s*등록\s*번호|(?<![a-z])(cvc|cvv|card[\s_-]*(number|no)|security[\s_-]*code|ssn)(?![a-z])""",
        RegexOption.IGNORE_CASE,
    )
    private val manualTyping = Regex(
        """\b(typ(e|ing)|enter|paste|write|input|fill in|keyboard)\b|টাইপ|লিখুন|লিখে|কিবোর্ড|পেস্ট|टाइप|लिखें|कीबोर्ड|पेस्ट""",
        RegexOption.IGNORE_CASE,
    )
    private val privateStep = Regex(
        """captcha|payment|login|log in|sign[ -]?in|secret|private|authenticat|verif|unlock|passkey|credential|bank|security|card|code|কোড|গোপন|লগইন|ক্যাপচা|कोड|गुप्त|लॉगिन|कैप्चा""",
        RegexOption.IGNORE_CASE,
    )

    fun password(label: String) = password.containsMatchIn(label)
    fun sensitive(label: String) = sensitive.containsMatchIn(label)
    fun isProtected(label: String) = password(label) || sensitive(label)

    /** Ordinary typing is a device action. A rejected handoff never performs a write on its own. */
    fun ordinaryTyping(reason: String): Boolean =
        manualTyping.containsMatchIn(reason) && !isProtected(reason) && !privateStep.containsMatchIn(reason)
}
