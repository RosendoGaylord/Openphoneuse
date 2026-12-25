package com.phoneuse.bridge

import java.util.Locale

enum class HybridBackendKind(val displayName: String) {
    NATIVE_API("Native Android API"),
    ACCESSIBILITY("Accessibility Service"),
    SHIZUKU_SHELL("Shizuku Shell"),
    TERMUX_OPTIONAL("Termux (Optional)"),
    AI_PLANNING("AI Planning"),
}

data class HybridCapabilityEntry(
    val id: String,
    val preferredBackend: HybridBackendKind,
    val fallbackBackend: HybridBackendKind?,
    val requiresAi: Boolean,
    val description: String,
)

sealed interface LocalRoutePlan {
    data class DeviceInfo(val capability: String) : LocalRoutePlan
    data class OpenApp(val packageName: String, val label: String) : LocalRoutePlan
    data class Calculate(val expression: String, val expectedResult: String, val calculatorPackage: String?) : LocalRoutePlan
    data class ChromeSearch(val query: String, val browserPackage: String?) : LocalRoutePlan
    data class BatterySettingsWithInfo(val settingsPackage: String = BridgeConstants.SETTINGS_PACKAGE) : LocalRoutePlan
    data class SimpleAction(val action: BridgeAction, val command: BridgeCommand) : LocalRoutePlan
}

/**
 * Phase 2.4 Hybrid Execution Capability Registry & Intelligent Local Router.
 * Selects the safest, fastest, deterministic backend before escalating to any external AI provider.
 * Uses a safe recursive-descent arithmetic parser (NO eval, NO shell execution).
 */
object HybridExecutionRouter {
    val capabilities: List<HybridCapabilityEntry> = listOf(
        HybridCapabilityEntry("get_battery_info", HybridBackendKind.NATIVE_API, HybridBackendKind.SHIZUKU_SHELL, false, "Battery %, charging, temp, health"),
        HybridCapabilityEntry("get_memory_info", HybridBackendKind.NATIVE_API, HybridBackendKind.SHIZUKU_SHELL, false, "Total/available RAM"),
        HybridCapabilityEntry("get_storage_info", HybridBackendKind.NATIVE_API, HybridBackendKind.SHIZUKU_SHELL, false, "Internal storage total/free"),
        HybridCapabilityEntry("get_device_info", HybridBackendKind.NATIVE_API, HybridBackendKind.SHIZUKU_SHELL, false, "Model, manufacturer, Android version"),
        HybridCapabilityEntry("get_network_info", HybridBackendKind.NATIVE_API, HybridBackendKind.SHIZUKU_SHELL, false, "Connectivity & transport"),
        HybridCapabilityEntry("resolve_installed_app", HybridBackendKind.NATIVE_API, null, false, "Resolve app label to package name"),
        HybridCapabilityEntry("get_foreground_activity", HybridBackendKind.ACCESSIBILITY, HybridBackendKind.SHIZUKU_SHELL, false, "Current foreground package/component"),
        HybridCapabilityEntry("open_app", HybridBackendKind.ACCESSIBILITY, HybridBackendKind.SHIZUKU_SHELL, false, "Launch app by package name"),
        HybridCapabilityEntry("read_screen", HybridBackendKind.ACCESSIBILITY, HybridBackendKind.SHIZUKU_SHELL, false, "Read visible UI hierarchy"),
        HybridCapabilityEntry("enter_keypad_sequence", HybridBackendKind.ACCESSIBILITY, HybridBackendKind.SHIZUKU_SHELL, false, "Press native Calculator keypad"),
        HybridCapabilityEntry("search_web", HybridBackendKind.ACCESSIBILITY, null, false, "Dispatch browser search intent & verify"),
        HybridCapabilityEntry("complex_multi_step", HybridBackendKind.AI_PLANNING, HybridBackendKind.ACCESSIBILITY, true, "Escalate ambiguous/multi-step UI tasks to AI"),
    )

    private val batterySettingsAndInfoRegex = Regex(
        """open\s+battery(?:\s+settings)?\s+(?:and|&)\s+(?:tell|show|read|give)\s+me\s+(?:my\s+)?battery(?:\s+percentage|\s+level|\s+status)?""",
        RegexOption.IGNORE_CASE,
    )
    private val calculateRegex = Regex(
        """(?:open\s+calculator\s+(?:and|&)\s+)?(?:calculate|compute|what\s+is)\s+(.+)""",
        RegexOption.IGNORE_CASE,
    )
    private val chromeSearchRegex = Regex(
        """(?:open\s+(?:chrome|browser)\s+(?:and|&)\s+)?search(?:\s+for|\s+google\s+for)?\s+(.+)""",
        RegexOption.IGNORE_CASE,
    )

    fun routeLocal(
        rawGoal: String,
        resolveCalculator: () -> String? = { null },
        resolveChrome: () -> String? = { "com.android.chrome" },
        nextId: () -> String = { "local_${System.nanoTime()}" },
    ): LocalRoutePlan? {
        val text = rawGoal.trim().trimEnd('.', '?', '!')
        val low = text.lowercase(Locale.ROOT)
        if (low.isEmpty()) return null

        // 1. Compound local fast-path: "open battery settings and tell me my battery percentage"
        if (batterySettingsAndInfoRegex.containsMatchIn(low)) {
            return LocalRoutePlan.BatterySettingsWithInfo()
        }

        // 2. Native device info queries (0 AI cycles, 0 UI dumps!)
        when {
            low.contains("battery percentage") || low.contains("battery level") ||
                low == "battery" || low == "what is my battery" ||
                low.contains("is my phone charging") || low.contains("am i charging") ||
                low.contains("battery temp") || low.contains("battery health") ->
                return LocalRoutePlan.DeviceInfo("get_battery_info")

            (low.contains("ram") || low.contains("memory")) &&
                (low.contains("how much") || low.contains("available") || low.contains("free") || low.contains("what") || low.contains("status")) ->
                return LocalRoutePlan.DeviceInfo("get_memory_info")

            low.contains("storage") &&
                (low.contains("how much") || low.contains("available") || low.contains("free") || low.contains("what") || low.contains("status")) ->
                return LocalRoutePlan.DeviceInfo("get_storage_info")

            low.contains("android version") || low.contains("which android") ||
                low.contains("device model") || low.contains("phone model") ->
                return LocalRoutePlan.DeviceInfo("get_device_info")

            low.contains("network status") || low.contains("am i online") ||
                low.contains("wifi connected") || low.contains("internet connection") ->
                return LocalRoutePlan.DeviceInfo("get_network_info")
        }

        // 3. Safe local Calculator fast-path: "open calculator and calculate 256 multiplied by 48"
        calculateRegex.matchEntire(text)?.groupValues?.get(1)?.let { rawExpr ->
            normalizeSpokenArithmetic(rawExpr)?.let { normalized ->
                val evaluated = evalArithmetic(normalized)
                if (evaluated != null) {
                    return LocalRoutePlan.Calculate(
                        expression = normalized,
                        expectedResult = formatNumber(evaluated),
                        calculatorPackage = resolveCalculator(),
                    )
                }
            }
        }

        // 4. Local Chrome search fast-path: "open chrome and search for the population of India"
        if (low.startsWith("open chrome and search") || low.startsWith("open browser and search") || low.startsWith("search google for ")) {
            chromeSearchRegex.matchEntire(text)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 }?.let { query ->
                val cleaned = query.removePrefix("the ").takeIf { query.length > 4 }?.let { query } ?: query
                if (!SecurityManager().looksLikeSensitiveSecret(cleaned)) {
                    return LocalRoutePlan.ChromeSearch(cleaned, resolveChrome())
                }
            }
        }

        // 5. Simple direct commands
        return when (low) {
            "open settings", "open android settings" ->
                LocalRoutePlan.OpenApp(BridgeConstants.SETTINGS_PACKAGE, "Settings")
            "open calculator" ->
                resolveCalculator()?.let { LocalRoutePlan.OpenApp(it, "Calculator") }
            else -> null
        }
    }

    /** Converts spoken math ("256 multiplied by 48", "10 plus 5") into strict ASCII math chars. */
    fun normalizeSpokenArithmetic(raw: String): String? {
        var s = raw.trim().lowercase(Locale.ROOT)
        s = s.replace("multiplied by", "*")
            .replace("times", "*")
            .replace("divided by", "/")
            .replace("over", "/")
            .replace("plus", "+")
            .replace("minus", "-")
            .replace("×", "*")
            .replace("÷", "/")
            .replace("x", "*")
            .replace(" ", "")
        if (s.isEmpty() || s.length > 64) return null
        if (!Regex("""^[0-9+\-*/().]+$""").matches(s)) return null
        return s
    }

    /** Safe recursive-descent arithmetic evaluator (+, -, *, /, parentheses, decimals). NO eval! */
    fun evalArithmetic(expr: String): Double? {
        val clean = expr.replace(" ", "").replace("×", "*").replace("÷", "/")
        if (clean.isEmpty() || clean.length > 64) return null
        val parser = object {
            var pos = 0
            fun peek(): Char? = clean.getOrNull(pos)
            fun parse(): Double? {
                val v = parseExpr() ?: return null
                return if (pos == clean.length && v.isFinite()) v else null
            }
            fun parseExpr(): Double? {
                var left = parseTerm() ?: return null
                while (true) {
                    when (peek()) {
                        '+' -> { pos++; left += parseTerm() ?: return null }
                        '-' -> { pos++; left -= parseTerm() ?: return null }
                        else -> return left
                    }
                }
            }
            fun parseTerm(): Double? {
                var left = parseFactor() ?: return null
                while (true) {
                    when (peek()) {
                        '*' -> { pos++; left *= parseFactor() ?: return null }
                        '/' -> {
                            pos++
                            val r = parseFactor() ?: return null
                            if (r == 0.0) return null
                            left /= r
                        }
                        else -> return left
                    }
                }
            }
            fun parseFactor(): Double? {
                return when (peek()) {
                    '+' -> { pos++; parseFactor() }
                    '-' -> { pos++; parseFactor()?.let { -it } }
                    '(' -> {
                        pos++
                        val v = parseExpr() ?: return null
                        if (peek() != ')') return null
                        pos++
                        v
                    }
                    else -> {
                        val start = pos
                        var seenDot = false
                        while (pos < clean.length) {
                            val ch = clean[pos]
                            if (ch.isDigit()) pos++
                            else if (ch == '.' && !seenDot) { seenDot = true; pos++ }
                            else break
                        }
                        if (pos == start) null else clean.substring(start, pos).toDoubleOrNull()
                    }
                }
            }
        }
        return parser.parse()
    }

    fun formatNumber(value: Double): String {
        val longVal = value.toLong()
        return if (value == longVal.toDouble()) longVal.toString()
        else String.format(Locale.ROOT, "%.4f", value).trimEnd('0').trimEnd('.')
    }
}
