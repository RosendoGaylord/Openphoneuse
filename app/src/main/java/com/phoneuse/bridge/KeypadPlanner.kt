package com.phoneuse.bridge

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

enum class KeypadToken(val display: String, val matchLabels: List<String>, val viewIdSuffixes: List<String>) {
    D0("0", listOf("0", "zero"), listOf("digit_0", "btn_0", "num_0", "key_0")),
    D1("1", listOf("1", "one"), listOf("digit_1", "btn_1", "num_1", "key_1")),
    D2("2", listOf("2", "two"), listOf("digit_2", "btn_2", "num_2", "key_2")),
    D3("3", listOf("3", "three"), listOf("digit_3", "btn_3", "num_3", "key_3")),
    D4("4", listOf("4", "four"), listOf("digit_4", "btn_4", "num_4", "key_4")),
    D5("5", listOf("5", "five"), listOf("digit_5", "btn_5", "num_5", "key_5")),
    D6("6", listOf("6", "six"), listOf("digit_6", "btn_6", "num_6", "key_6")),
    D7("7", listOf("7", "seven"), listOf("digit_7", "btn_7", "num_7", "key_7")),
    D8("8", listOf("8", "eight"), listOf("digit_8", "btn_8", "num_8", "key_8")),
    D9("9", listOf("9", "nine"), listOf("digit_9", "btn_9", "num_9", "key_9")),
    DOT(".", listOf(".", "point", "decimal", "dot"), listOf("dec_point", "dot", "point")),
    PLUS("+", listOf("+", "plus", "add"), listOf("op_add", "add", "plus")),
    MINUS("-", listOf("-", "−", "minus", "subtract"), listOf("op_sub", "sub", "minus")),
    MULTIPLY("×", listOf("×", "*", "x", "multiply", "times"), listOf("op_mul", "mul", "multiply")),
    DIVIDE("÷", listOf("÷", "/", "divide", "divided by"), listOf("op_div", "div", "divide")),
    PERCENT("%", listOf("%", "percent"), listOf("op_pct", "pct", "percent")),
    LPAREN("(", listOf("(", "left parenthesis", "open parenthesis"), listOf("lparen")),
    RPAREN(")", listOf(")", "right parenthesis", "close parenthesis"), listOf("rparen")),
    CLEAR("AC", listOf("ac", "c", "clear", "all clear", "clear all"), listOf("clr", "clear", "all_clear", "btn_clear")),
    EQUALS("=", listOf("=", "equals", "equal"), listOf("eq", "equal", "equals", "btn_eq")),
}

/**
 * Pure JVM-testable keypad sequence planner and safe arithmetic verifier.
 * Handles custom numeric/formula UIs (like OnePlus Calculator) where Accessibility `ACTION_SET_TEXT`
 * does not reliably persist to the underlying calculation engine.
 * Never uses shell, JS, or reflection-based eval.
 */
object KeypadPlanner {
    private val allowedExprRegex = Regex("""^[0-9+\-×÷*/−.%() ]{1,64}$""")

    fun isValidExpression(expression: String): Boolean =
        expression.isNotBlank() && allowedExprRegex.matches(expression.trim())

    fun normalizeExpression(raw: String): String = raw
        .replace('×', '*')
        .replace('x', '*')
        .replace('X', '*')
        .replace('÷', '/')
        .replace('−', '-')
        .replace(" ", "")
        .trim()

    fun planSequence(
        expression: String,
        clearFirst: Boolean = true,
        pressEquals: Boolean = true,
    ): List<KeypadToken>? {
        val clean = expression.trim()
        if (!isValidExpression(clean)) return null
        val out = ArrayList<KeypadToken>()
        if (clearFirst) out.add(KeypadToken.CLEAR)
        for (ch in clean) {
            if (ch == ' ') continue
            val tok = when (ch) {
                '0' -> KeypadToken.D0
                '1' -> KeypadToken.D1
                '2' -> KeypadToken.D2
                '3' -> KeypadToken.D3
                '4' -> KeypadToken.D4
                '5' -> KeypadToken.D5
                '6' -> KeypadToken.D6
                '7' -> KeypadToken.D7
                '8' -> KeypadToken.D8
                '9' -> KeypadToken.D9
                '.' -> KeypadToken.DOT
                '+' -> KeypadToken.PLUS
                '-', '−' -> KeypadToken.MINUS
                '*', '×' -> KeypadToken.MULTIPLY
                '/', '÷' -> KeypadToken.DIVIDE
                '%' -> KeypadToken.PERCENT
                '(' -> KeypadToken.LPAREN
                ')' -> KeypadToken.RPAREN
                else -> return null
            }
            out.add(tok)
        }
        if (pressEquals && out.isNotEmpty()) out.add(KeypadToken.EQUALS)
        return out
    }

    /**
     * Pure recursive-descent arithmetic evaluator (+, -, *, /, parentheses, decimals).
     * Returns formatted canonical result string (e.g., `256*48` -> `"12288"`) or `null` if invalid/div0.
     */
    fun evaluateArithmetic(raw: String): String? {
        val s = normalizeExpression(raw)
        if (s.isEmpty() || s.length > 64) return null
        var pos = 0

        fun peek(): Char? = if (pos < s.length) s[pos] else null

        var parseExpr: () -> BigDecimal? = { null }
        fun parseNumber(): BigDecimal? {
            val start = pos
            while (peek()?.isDigit() == true || peek() == '.') pos++
            if (pos == start) return null
            return runCatching { BigDecimal(s.substring(start, pos)) }.getOrNull()
        }

        fun parseFactor(): BigDecimal? {
            val c = peek() ?: return null
            return when (c) {
                '+' -> { pos++; parseFactor() }
                '-' -> { pos++; parseFactor()?.negate() }
                '(' -> {
                    pos++
                    val v = parseExpr() ?: return null
                    if (peek() != ')') return null
                    pos++
                    v
                }
                else -> parseNumber()
            }
        }

        fun parseTerm(): BigDecimal? {
            var left = parseFactor() ?: return null
            while (peek() == '*' || peek() == '/') {
                val op = s[pos++]
                val right = parseFactor() ?: return null
                left = if (op == '*') {
                    left.multiply(right)
                } else {
                    if (right.compareTo(BigDecimal.ZERO) == 0) return null
                    left.divide(right, 8, RoundingMode.HALF_UP)
                }
            }
            return left
        }

        parseExpr = expr@{
            var left = parseTerm() ?: return@expr null
            while (peek() == '+' || peek() == '-') {
                val op = s[pos++]
                val right = parseTerm() ?: return@expr null
                left = if (op == '+') left.add(right) else left.subtract(right)
            }
            left
        }

        val value = parseExpr() ?: return null
        if (pos != s.length) return null
        val stripped = value.stripTrailingZeros()
        return stripped.toPlainString()
    }

    /** Matches a numeric result string inside screen text, ignoring commas/spaces (e.g. "12,288" matches "12288"). */
    fun screenContainsNumericResult(screenText: String, expectedResult: String): Boolean {
        val normExpected = expectedResult.replace(",", "").trim()
        if (normExpected.isEmpty()) return false
        val digitsOnly = screenText.replace(",", "").replace("\u00A0", " ")
        return Regex("""(?<![0-9.])${Regex.escape(normExpected)}(?![0-9.])""").containsMatchIn(digitsOnly)
    }

    /**
     * Checks if the visible Calculator screen ALREADY displays both the exact requested expression
     * (normalized across `×`/`*`, `÷`/`/`, whitespace) and its verified numeric result.
     */
    fun screenMatchesExpressionAndResult(screenText: String, expression: String, expectedResult: String): Boolean {
        if (!screenContainsNumericResult(screenText, expectedResult)) return false
        val normScreen = screenText
            .replace('×', '*').replace('x', '*').replace('X', '*')
            .replace('÷', '/').replace('−', '-')
            .replace(",", "").replace(" ", "")
        val normExpr = normalizeExpression(expression)
        return normExpr.isNotEmpty() && normScreen.contains(normExpr)
    }

    /**
     * Resolves a keypad button inside [elements] by resourceId suffix, exact contentDescription,
     * exact label, or normalized case-insensitive match.
     */
    fun findKeypadElement(elements: List<SemanticElement>, token: KeypadToken): SemanticElement? {
        val clickable = elements.filter { it.enabled && (it.clickable || it.label.isNotBlank()) }
        for (suffix in token.viewIdSuffixes) {
            clickable.firstOrNull { e ->
                val id = e.shortViewId?.lowercase(Locale.ROOT) ?: return@firstOrNull false
                id == suffix || id.endsWith("_$suffix")
            }?.let { return it }
        }
        for (lbl in token.matchLabels) {
            val low = lbl.lowercase(Locale.ROOT)
            clickable.firstOrNull { it.label.trim().lowercase(Locale.ROOT) == low }?.let { return it }
            clickable.firstOrNull { it.contentDesc?.trim()?.lowercase(Locale.ROOT) == low }?.let { return it }
        }
        // Fallback: substring match on contentDesc for words like "equals button" or "multiply by".
        for (lbl in token.matchLabels) {
            if (lbl.length < 3) continue
            val low = lbl.lowercase(Locale.ROOT)
            clickable.firstOrNull {
                it.contentDesc?.lowercase(Locale.ROOT)?.contains(low) == true
            }?.let { return it }
        }
        return null
    }
}
