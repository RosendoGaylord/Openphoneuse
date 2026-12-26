package com.phoneuse.bridge

import java.util.Locale

/**
 * Typed Settings destination descriptor using standard Android Settings intents.
 * Supports OEM cross-package delegation (e.g. `com.android.settings` -> `com.oplus.battery`).
 */
data class SettingsDestination(
    val key: String,
    val label: String,
    val intentActions: List<String>,
    val expectedKeywords: List<String>,
    val searchQuery: String = label,
)

/**
 * Typed local intent produced by [MultiIntentPlanner] instead of fragile first-match `when` checks.
 */
sealed interface SubIntent {
    val label: String
    val isReadOnlyNative: Boolean get() = false

    data class DeviceInfoQuery(val capability: String, override val label: String) : SubIntent {
        override val isReadOnlyNative: Boolean = true
    }

    data class OpenSettings(val destination: SettingsDestination) : SubIntent {
        override val label: String = "Open ${destination.label} settings"
    }

    data class OpenApp(val appKey: String, val resolvedPackage: String?) : SubIntent {
        override val label: String = "Open $appKey"
    }

    data class Calculate(
        val expression: String,
        val expectedResult: String,
        val openCalculatorApp: Boolean,
        val calculatorPackage: String?,
    ) : SubIntent {
        override val label: String = if (openCalculatorApp) "Calculate $expression in Calculator" else "Calculate $expression"
    }

    data class WebSearch(val query: String, val browserPackage: String?) : SubIntent {
        override val label: String = "Search web for '$query'"
    }

    data class SimpleControl(val action: BridgeAction, val command: BridgeCommand, override val label: String) : SubIntent

    data class Unresolved(val rawText: String) : SubIntent {
        override val label: String = rawText
    }
}

data class MultiIntentPlan(
    val rawGoal: String,
    val intents: List<SubIntent>,
) {
    val supportedIntents: List<SubIntent> get() = intents.filterNot { it is SubIntent.Unresolved }
    val unresolvedIntents: List<SubIntent.Unresolved> get() = intents.filterIsInstance<SubIntent.Unresolved>()
    val isFullyLocal: Boolean get() = supportedIntents.isNotEmpty() && unresolvedIntents.isEmpty()
    val hasPartialLocal: Boolean get() = supportedIntents.isNotEmpty() && unresolvedIntents.isNotEmpty()
    val readOnlyNativeQueries: List<SubIntent.DeviceInfoQuery> get() = intents.filterIsInstance<SubIntent.DeviceInfoQuery>()
}

/**
 * Phase 3.2 structured multi-intent planner & multilingual safe arithmetic parser.
 *
 * Fixes:
 * - Multi-query prompts like "Tell me my current battery percentage, available RAM, free storage space,
 *   and Android version." now extract ALL 4 typed intents instead of returning on battery alone.
 * - Natural arithmetic in English, Bengali, and Hindi (plus Bengali ০-৯ and Devanagari ०-९ digits).
 * - Distinguishes answer-only math ("Calculate 256 multiplied by 48 and tell me the answer") from
 *   explicit Calculator UI requests ("Open Calculator and calculate 256 * 48").
 * - Never silently drops unmatched clauses — emits [SubIntent.Unresolved] so honest completion works.
 */
object MultiIntentPlanner {

    val settingsDestinations: List<SettingsDestination> = listOf(
        SettingsDestination(
            key = "battery",
            label = "Battery",
            intentActions = listOf("android.intent.action.POWER_USAGE_SUMMARY", "android.settings.BATTERY_SAVER_SETTINGS"),
            expectedKeywords = listOf("battery", "power", "charging", "saver"),
        ),
        SettingsDestination(
            key = "wifi",
            label = "Wi-Fi",
            intentActions = listOf("android.settings.WIFI_SETTINGS"),
            expectedKeywords = listOf("wi-fi", "wifi", "wlan", "network"),
        ),
        SettingsDestination(
            key = "bluetooth",
            label = "Bluetooth",
            intentActions = listOf("android.settings.BLUETOOTH_SETTINGS"),
            expectedKeywords = listOf("bluetooth", "paired"),
        ),
        SettingsDestination(
            key = "display",
            label = "Display",
            intentActions = listOf("android.settings.DISPLAY_SETTINGS"),
            expectedKeywords = listOf("display", "brightness", "screen"),
        ),
        SettingsDestination(
            key = "sound",
            label = "Sound",
            intentActions = listOf("android.settings.SOUND_SETTINGS"),
            expectedKeywords = listOf("sound", "volume", "vibration", "ringtone"),
        ),
        SettingsDestination(
            key = "storage",
            label = "Storage",
            intentActions = listOf("android.settings.INTERNAL_STORAGE_SETTINGS"),
            expectedKeywords = listOf("storage", "space", "free"),
        ),
        SettingsDestination(
            key = "apps",
            label = "Apps",
            intentActions = listOf("android.settings.APPLICATION_SETTINGS"),
            expectedKeywords = listOf("apps", "applications"),
        ),
        SettingsDestination(
            key = "location",
            label = "Location",
            intentActions = listOf("android.settings.LOCATION_SOURCE_SETTINGS"),
            expectedKeywords = listOf("location", "gps"),
        ),
        SettingsDestination(
            key = "accessibility",
            label = "Accessibility",
            intentActions = listOf("android.settings.ACCESSIBILITY_SETTINGS"),
            expectedKeywords = listOf("accessibility"),
        ),
        SettingsDestination(
            key = "notifications",
            label = "Notifications",
            intentActions = listOf("android.settings.ALL_APPS_NOTIFICATION_SETTINGS", "android.settings.NOTIFICATION_ASSISTANT_SETTINGS"),
            expectedKeywords = listOf("notification"),
        ),
        SettingsDestination(
            key = "about",
            label = "About device",
            intentActions = listOf("android.settings.DEVICE_INFO_SETTINGS"),
            expectedKeywords = listOf("about", "version", "model", "build"),
        ),
        SettingsDestination(
            key = "root",
            label = "Settings",
            intentActions = listOf("android.settings.SETTINGS"),
            expectedKeywords = listOf("settings", "wi-fi", "network", "sound", "display"),
        ),
    )

    private val trailingAnswerSuffixRegex = Regex(
        """\s*(?:,?\s*(?:and|&|then|এবং|আর|और)\s+)?(?:please\s+)?(?:tell\s+me\s+(?:the\s+)?(?:answer|result)|give\s+me\s+(?:the\s+)?(?:answer|result)|say\s+(?:the\s+)?(?:answer|result)|speak\s+(?:the\s+)?(?:answer|result|it)|show\s+(?:me\s+)?(?:the\s+)?(?:answer|result)|read\s+(?:it\s+)?aloud|उत्तर\s*बताओ|जवाब\s*बताओ|উত্তর\s*বলো|ফলাফল\s*বলো)\s*$""",
        RegexOption.IGNORE_CASE,
    )

    private val openCalcAndCalcRegex = Regex(
        """^open\s+calculator\s+(?:and|&|then)\s+(?:calculate|compute|solve|evaluate)\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val openCalcOnlyRegex = Regex("""^open\s+calculator$""", RegexOption.IGNORE_CASE)
    private val calcAnswerOnlyRegex = Regex(
        """^(?:please\s+)?(?:calculate|compute|solve|evaluate|what\s+is|find|হিসাব\s+করো|গণনা\s+করো|हिसाब\s+करो|गणना\s+करो)\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val chromeSearchRegex = Regex(
        """^(?:open\s+(?:chrome|browser)\s+(?:and|&|then)\s+)?search(?:\s+google)?(?:\s+for)?\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val openSettingsDestRegex = Regex(
        """^open\s+(?:android\s+|phone\s+|system\s+)?([a-z0-9\-\s]{2,24}?)(?:\s+settings)?$""",
        RegexOption.IGNORE_CASE,
    )
    private val repeatedScrollRegex = Regex(
        """^scroll\s+(down|up|left|right)(?:\s+(\d{1,2})(?:\s+times?)?)?(?:\s+(slowly|slow))?$""",
        RegexOption.IGNORE_CASE,
    )
    private val harmlessNoClickConstraintRegex = Regex(
        """(?:[.,;]\s*|\s+)(?:do\s+not|don't)\s+click(?:\s+on)?\s+(?:anything|any\s+item|any\s+element)\s*[.?!।]*$""",
        RegexOption.IGNORE_CASE,
    )

    fun forbidsClicks(rawGoal: String): Boolean = harmlessNoClickConstraintRegex.containsMatchIn(rawGoal.trim())

    fun plan(
        rawGoal: String,
        resolveCalculator: () -> String? = { null },
        resolveChrome: () -> String? = { "com.android.chrome" },
        nextId: () -> String = { "local_${System.nanoTime()}" },
        resolveApp: (String) -> String? = { null },
    ): MultiIntentPlan {
        val withoutNoClick = harmlessNoClickConstraintRegex.replace(rawGoal.trim(), "").trim()
        val cleanedGoal = withoutNoClick.trimEnd('.', '?', '!', '।')
        if (cleanedGoal.isEmpty()) return MultiIntentPlan(rawGoal, emptyList())

        // 1. Check whole-goal compound patterns that shouldn't be split awkwardly.
        openCalcAndCalcRegex.matchEntire(cleanedGoal)?.groupValues?.get(1)?.let { exprPart ->
            val stripped = stripTrailingAnswerClause(exprPart)
            MultilingualArithmetic.evaluateSafe(stripped)?.let { (norm, formatted) ->
                return MultiIntentPlan(
                    rawGoal,
                    listOf(SubIntent.Calculate(norm, formatted, openCalculatorApp = true, calculatorPackage = resolveCalculator())),
                )
            }
        }

        // Answer-only math (e.g. "Calculate 256 multiplied by 48 and tell me the answer")
        calcAnswerOnlyRegex.matchEntire(cleanedGoal)?.groupValues?.get(1)?.let { exprPart ->
            val stripped = stripTrailingAnswerClause(exprPart)
            MultilingualArithmetic.evaluateSafe(stripped)?.let { (norm, formatted) ->
                return MultiIntentPlan(
                    rawGoal,
                    listOf(SubIntent.Calculate(norm, formatted, openCalculatorApp = false, calculatorPackage = null)),
                )
            }
        }

        // Bare multilingual math expression (e.g. "২৫৬ গুণ ৪৮", "२५६ गुणा ४८", "256 * 48")
        run {
            val stripped = stripTrailingAnswerClause(cleanedGoal)
            if (stripped.any { it.isDigit() || it in '০'..'৯' || it in '०'..'९' }) {
                MultilingualArithmetic.evaluateSafe(stripped)?.let { (norm, formatted) ->
                    if (norm.any { it == '+' || it == '-' || it == '*' || it == '/' }) {
                        return MultiIntentPlan(
                            rawGoal,
                            listOf(SubIntent.Calculate(norm, formatted, openCalculatorApp = false, calculatorPackage = null)),
                        )
                    }
                }
            }
        }

        // Whole-goal Chrome search (e.g. "Open Chrome and search for the population of India")
        val lowWhole = cleanedGoal.lowercase(Locale.ROOT)
        if (lowWhole.startsWith("open chrome and search") ||
            lowWhole.startsWith("open browser and search") ||
            lowWhole.startsWith("search google for ") ||
            lowWhole.startsWith("search for ")
        ) {
            chromeSearchRegex.matchEntire(cleanedGoal)?.groupValues?.get(1)?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= 200 }
                ?.let { q ->
                    if (!SecurityManager().looksLikeSensitiveSecret(q)) {
                        return MultiIntentPlan(rawGoal, listOf(SubIntent.WebSearch(q, resolveChrome())))
                    }
                }
        }

        // 2. Split into ordered clauses for multi-intent planning (comma, semicolon, conjunctions).
        val clauses = splitClauses(cleanedGoal)
        val intents = ArrayList<SubIntent>()
        val seenCapabilities = HashSet<String>()

        for (rawClause in clauses) {
            val clause = rawClause.trim().trimEnd('.', '?', '!', '।')
            if (clause.isEmpty()) continue
            val low = clause.lowercase(Locale.ROOT)
            val parsed = parseSingleClause(clause, low, resolveCalculator, resolveChrome, nextId, resolveApp)
            if (parsed != null) {
                if (parsed is SubIntent.DeviceInfoQuery) {
                    if (seenCapabilities.add(parsed.capability)) intents.add(parsed)
                } else {
                    intents.add(parsed)
                }
            } else {
                // Do NOT silently drop unmatched clauses!
                intents.add(SubIntent.Unresolved(clause))
            }
        }

        // Secondary sweep: if there is a single large clause like "tell me my battery percentage and available RAM"
        // that didn't split cleanly (unlikely), preserve ordering above.
        return MultiIntentPlan(rawGoal, intents)
    }

    private fun parseSingleClause(
        clause: String,
        low: String,
        resolveCalculator: () -> String?,
        resolveChrome: () -> String?,
        nextId: () -> String,
        resolveApp: (String) -> String?,
    ): SubIntent? {
        // Explicit calculator / math clauses
        if (openCalcOnlyRegex.matches(low)) {
            return SubIntent.OpenApp("Calculator", resolveCalculator())
        }
        calcAnswerOnlyRegex.matchEntire(clause)?.groupValues?.get(1)?.let { exprPart ->
            val stripped = stripTrailingAnswerClause(exprPart)
            MultilingualArithmetic.evaluateSafe(stripped)?.let { (norm, formatted) ->
                return SubIntent.Calculate(norm, formatted, openCalculatorApp = false, calculatorPackage = null)
            }
        }

        // Check Settings destination open ("open battery settings", "open wifi settings", "open settings")
        if (low.startsWith("open ") && !low.contains("search")) {
            val dest = matchSettingsDestination(low)
            if (dest != null) return SubIntent.OpenSettings(dest)
            val label = clause.substringAfter(' ').trim().replace(Regex("(?i)^my\\s+"), "")
                .replace(Regex("(?i)\\s+app$"), "").trim()
            if (label.isNotEmpty() && label.length <= 50) {
                resolveApp(label)?.let { return SubIntent.OpenApp(label, it) }
            }
        }

        // Check DeviceInfo native read-only queries (order-independent, handles short noun phrases after split!)
        matchDeviceInfoCapability(low)?.let { (cap, label) ->
            return SubIntent.DeviceInfoQuery(cap, label)
        }

        // Chrome / browser search clause
        if (low.startsWith("search ")) {
            chromeSearchRegex.matchEntire(clause)?.groupValues?.get(1)?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= 200 }
                ?.let { q ->
                    if (!SecurityManager().looksLikeSensitiveSecret(q)) {
                        return SubIntent.WebSearch(q, resolveChrome())
                    }
                }
        }

        // Simple navigation/screen controls
        repeatedScrollRegex.matchEntire(low)?.let { m ->
            val dir = m.groupValues[1].lowercase(Locale.ROOT)
            val amount = m.groupValues[2].toIntOrNull()?.coerceIn(1, 10) ?: 1
            val slow = m.groupValues[3].isNotBlank()
            val label = buildString {
                append("Scroll ").append(dir)
                if (amount > 1) append(' ').append(amount).append(" times")
                if (slow) append(" slowly")
            }
            return SubIntent.SimpleControl(
                BridgeAction.SCROLL,
                BridgeCommand("LUIMAS_V1", nextId(), "scroll", kotlinx.serialization.json.buildJsonObject {
                    put("direction", kotlinx.serialization.json.JsonPrimitive(dir))
                    if (amount > 1) put("amount", kotlinx.serialization.json.JsonPrimitive(amount))
                    if (slow) put("slow", kotlinx.serialization.json.JsonPrimitive(true))
                }),
                label,
            )
        }
        return when (low) {
            "go back", "back" ->
                SubIntent.SimpleControl(BridgeAction.GO_BACK, BridgeCommand("LUIMAS_V1", nextId(), "go_back"), "Go back")
            "go home", "home" ->
                SubIntent.SimpleControl(BridgeAction.GO_HOME, BridgeCommand("LUIMAS_V1", nextId(), "go_home"), "Go home")
            "read screen", "read this screen", "tell me what you see", "what is on screen" ->
                SubIntent.SimpleControl(BridgeAction.READ_SCREEN, BridgeCommand("LUIMAS_V1", nextId(), "read_screen"), "Read screen")
            else -> null
        }
    }

    fun matchSettingsDestination(rawLow: String): SettingsDestination? {
        val low = rawLow.trim().lowercase(Locale.ROOT)
        if (low == "open settings" || low == "open android settings" || low == "open phone settings") {
            return settingsDestinations.first { it.key == "root" }
        }
        val m = openSettingsDestRegex.matchEntire(low) ?: return null
        val target = m.groupValues[1].trim()
        if (target == "settings" || target == "android") return settingsDestinations.first { it.key == "root" }
        return settingsDestinations.firstOrNull { d ->
            d.key != "root" && (target == d.key || target == d.label.lowercase(Locale.ROOT) ||
                (d.key == "wifi" && target == "wi-fi") ||
                (d.key == "about" && target in setOf("about", "about phone", "about device")))
        }
    }

    private fun matchDeviceInfoCapability(low: String): Pair<String, String>? {
        val s = low.removePrefix("tell me ").removePrefix("show me ").removePrefix("give me ")
            .removePrefix("what is ").removePrefix("what's ").removePrefix("check ")
            .removePrefix("my ").removePrefix("the ").removePrefix("current ")
            .trim()
        return when {
            s.contains("battery") || s.contains("is my phone charging") || s.contains("am i charging") ||
                s == "charging" || s.contains("charging status") || s.contains("ব্যাটারি") || s.contains("बैटरी") ->
                "get_battery_info" to "Battery info"

            s.contains("ram") || s.contains("memory") || s.contains("র‍্যাম") || s.contains("रैम") ->
                "get_memory_info" to "RAM info"

            s.contains("storage") || s.contains("disk space") || s.contains("free space") || s.contains("স্টোরেজ") || s.contains("स्टोरेज") ->
                "get_storage_info" to "Storage info"

            s.contains("android version") || s.contains("which android") ||
                s.contains("device model") || s.contains("phone model") ||
                s.contains("os version") || s.contains("অ্যান্ড্রয়েড ভার্সন") || s.contains("एंड्रॉयड वर्जन") ->
                "get_device_info" to "Device/Android info"

            s.contains("network") || s.contains("wifi status") || s.contains("wi-fi status") ||
                s.contains("am i online") || s.contains("internet connection") ->
                "get_network_info" to "Network info"

            else -> null
        }
    }

    internal fun splitClauses(text: String): List<String> {
        val normalized = text
            .replace(Regex("""\s*;\s*"""), " || ")
            .replace(Regex("""\s*,\s*(?:and|&|then|also|এবং|আর|ও|और|तथा)\s+""", RegexOption.IGNORE_CASE), " || ")
            .replace(Regex("""\s*,\s*"""), " || ")
            .replace(Regex("""\s+(?:and then|and also|and|&|then|also|এবং|আর|और|तथा)\s+""", RegexOption.IGNORE_CASE), " || ")
        return normalized.split("||").map { it.trim() }.filter { it.isNotEmpty() }
    }

    internal fun stripTrailingAnswerClause(raw: String): String =
        trailingAnswerSuffixRegex.replace(raw.trim(), "").trim().trimEnd('.', '?', '!', '।')
}

/**
 * Safe bounded multilingual arithmetic parser supporting:
 * - English (`plus`, `minus`, `multiplied by`, `times`, `into`, `divided by`, `over`)
 * - Bengali (`যোগ`, `বিয়োগ`, `বিয়োগ`, `গুণ`, `ভাগ`, digits `০-৯`)
 * - Hindi (`जोड़`, `जोड़`, `घटा`, `गुणा`, `भाग`, digits `०-९`)
 * - Standard symbols (`+`, `-`, `*`, `×`, `/`, `÷`, `(`, `)`, `.`, unary minus, precedence)
 * - Unambiguous spoken English number words (e.g. "twenty five", "two hundred").
 *
 * Strictly safe: recursive-descent evaluation only, NO `eval`, NO shell execution.
 */
object MultilingualArithmetic {
    private val bnDigits = mapOf(
        '০' to '0', '১' to '1', '২' to '2', '৩' to '3', '৪' to '4',
        '৫' to '5', '৬' to '6', '৭' to '7', '৮' to '8', '৯' to '9',
    )
    private val devDigits = mapOf(
        '०' to '0', '१' to '1', '२' to '2', '३' to '3', '४' to '4',
        '५' to '5', '६' to '6', '७' to '7', '८' to '8', '९' to '9',
    )

    private val smallWords = mapOf(
        "zero" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
        "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10,
        "eleven" to 11, "twelve" to 12, "thirteen" to 13, "fourteen" to 14, "fifteen" to 15,
        "sixteen" to 16, "seventeen" to 17, "eighteen" to 18, "nineteen" to 19,
        "twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50,
        "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90,
    )

    fun normalize(raw: String): String? {
        if (raw.isBlank() || raw.length > 160) return null
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            sb.append(bnDigits[ch] ?: devDigits[ch] ?: ch)
        }
        var s = sb.toString().trim().lowercase(Locale.ROOT)
        // Remove decorative thousands commas between digits (e.g. 1,000 -> 1000)
        s = Regex("""(\d),(\d{3})\b""").replace(s) { "${it.groupValues[1]}${it.groupValues[2]}" }
        // Multi-word / Unicode operators (longest phrases first!)
        s = s.replace("multiplied by", " * ")
            .replace("multiply by", " * ")
            .replace("divided by", " / ")
            .replace("divide by", " / ")
            .replace("times", " * ")
            .replace("into", " * ")
            .replace("over", " / ")
            .replace("plus", " + ")
            .replace("minus", " - ")
            .replace("যোগ", " + ")
            .replace("বিয়োগ", " - ")
            .replace("বিয়োগ", " - ")
            .replace("গুণ", " * ")
            .replace("ভাগ", " / ")
            .replace("जोड़", " + ")
            .replace("जोड़", " + ")
            .replace("जोड़ना", " + ")
            .replace("घटा", " - ")
            .replace("घटाना", " - ")
            .replace("गुणा", " * ")
            .replace("भाग", " / ")
            .replace("×", " * ")
            .replace("÷", " / ")
            .replace("−", " - ")
        // Replace standalone letter 'x' only when used as multiplication operator between values.
        s = Regex("""(?<=[\d)\s])x(?=[\d(\s])""").replace(s, "*")
        // Convert simple spoken English number words when unambiguous.
        s = replaceSpokenNumberWords(s)
        s = s.replace(Regex("""\s+"""), "")
        if (s.isEmpty() || s.length > 96) return null
        if (!Regex("""^[0-9+\-*/().]+$""").matches(s)) return null
        return s
    }

    /** Returns `normalizedExpr to formattedResult`, or `null` if invalid/unsafe/ambiguous. */
    fun evaluateSafe(raw: String): Pair<String, String>? {
        val norm = normalize(raw) ?: return null
        val value = HybridExecutionRouter.evalArithmetic(norm) ?: return null
        return norm to HybridExecutionRouter.formatNumber(value)
    }

    private fun replaceSpokenNumberWords(input: String): String {
        val tokens = input.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        val out = ArrayList<String>()
        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            if (tok in smallWords || tok == "hundred" || tok == "thousand") {
                var current = 0L
                var total = 0L
                var matchedAny = false
                while (i < tokens.size) {
                    val w = tokens[i]
                    val sw = smallWords[w]
                    when {
                        sw != null -> { current += sw; matchedAny = true; i++ }
                        w == "hundred" -> { current = (if (current == 0L) 1L else current) * 100L; matchedAny = true; i++ }
                        w == "thousand" -> { total += (if (current == 0L) 1L else current) * 1000L; current = 0L; matchedAny = true; i++ }
                        else -> break
                    }
                }
                if (matchedAny) out.add((total + current).toString())
            } else {
                out.add(tok)
                i++
            }
        }
        return out.joinToString(" ")
    }
}
