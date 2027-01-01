package com.phoneuse.screenintel

/**
 * Pure-JVM spoken number normalizer supporting English, Hindi (Devanagari/Hinglish),
 * and Bengali (বাংলা/Banglish) digits and words.
 */
object SpokenNumberNormalizer {
    private val bnDigits = mapOf(
        '০' to '0', '১' to '1', '২' to '2', '৩' to '3', '৪' to '4',
        '৫' to '5', '৬' to '6', '৭' to '7', '৮' to '8', '৯' to '9',
    )
    private val hiDigits = mapOf(
        '०' to '0', '१' to '1', '२' to '2', '३' to '3', '४' to '4',
        '५' to '5', '६' to '6', '७' to '7', '८' to '8', '९' to '9',
    )

    private val words = buildMap<String, Int> {
        fun series(start: Int, names: String) {
            names.split(" ").forEachIndexed { idx, name -> put(name, start + idx) }
        }
        series(0, "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen")
        series(0, "shunya ek do teen char panch chhe saat aath nau das gyarah barah terah chaudah pandrah solah satrah atharah unnis bees")
        series(0, "शून्य एक दो तीन चार पाँच छह सात आठ नौ दस ग्यारह बारह तेरह चौदह पंद्रह सोलह सत्रह अठारह उन्नीस बीस")
        series(0, "শূন্য এক দুই তিন চার পাঁচ ছয় সাত আট নয় দশ এগারো বারো তেরো চৌদ্দ পনেরো ষোল সতেরো আঠারো উনিশ বিশ")
        series(0, "shunno ek dui tin char panch chhoy saat aat noy dos egaro baro tero choddo ponero sholo sotero atharo unish bish")
        putAll(
            mapOf(
                "oh" to 0, "o" to 0, "dui" to 2, "tin" to 3, "chaar" to 4, "paanch" to 5, "पांच" to 5,
                "ছয়" to 6, "নয়" to 9, "chha" to 6, "sat" to 7, "ath" to 8, "noi" to 9, "dash" to 10,
                "bis" to 20, "tees" to 30, "chalis" to 40, "pachas" to 50,
                "saath" to 60, "sattar" to 70, "assi" to 80, "nabbe" to 90,
            ),
        )
    }

    private val tens = listOf("twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")

    fun normalizeDigits(raw: String): String = buildString(raw.length) {
        for (ch in raw) append(bnDigits[ch] ?: hiDigits[ch] ?: ch)
    }

    fun parseSingleInt(raw: String): Int? {
        val clean = normalizeDigits(raw).trim().lowercase()
        clean.toIntOrNull()?.let { return it }
        words[clean]?.let { return it }
        val parts = clean.split(Regex("""[\s-]+""")).filter { it.isNotBlank() }
        if (parts.size == 2) {
            val t = tens.indexOf(parts[0])
            val u = words[parts[1]]
            if (t >= 0 && u != null && u in 1..9) return (t + 2) * 10 + u
        }
        return null
    }

    fun extractPhoneDigits(rawInput: String): String {
        val normalized = normalizeDigits(rawInput)
        val tokens = normalized.lowercase().replace("+", " + ").trim()
            .split(Regex("""[\s,().-]+"""))
            .filter { it.isNotBlank() }
        val out = StringBuilder()
        var i = 0
        while (i < tokens.size) {
            val token = tokens[i++]
            if (token in listOf("+", "plus", "प्लस", "প্লাস") && out.isEmpty()) {
                out.append('+')
                continue
            }
            val multiplier = when (token) {
                "double", "डबल", "ডাবল" -> 2
                "triple", "ट्रिपल", "ট্রিপল" -> 3
                else -> 1
            }
            val word = if (multiplier == 1) token else tokens.getOrNull(i++) ?: return ""
            val ten = tens.indexOf(word)
            val digits = when {
                ten >= 0 -> {
                    val unit = tokens.getOrNull(i)?.let(words::get)?.takeIf { it in 1..9 }
                    if (unit != null) i++
                    ((ten + 2) * 10 + (unit ?: 0)).toString()
                }
                word.all { it.isDigit() } -> word
                else -> words[word]?.toString() ?: return ""
            }
            if (multiplier > 1 && digits.length != 1) return ""
            repeat(multiplier) { out.append(digits) }
        }
        return out.toString().takeIf { it.count(Char::isDigit) in 1..15 }.orEmpty()
    }
}
