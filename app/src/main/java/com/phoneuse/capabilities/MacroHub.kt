package com.phoneuse.capabilities

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale

@Serializable
data class MacroStep(
    val tool: String,
    val arg1: String = "",
    val arg2: String = "",
    val label: String = "",
)

@Serializable
data class LuimasMacro(
    val id: String,
    val name: String,
    val description: String,
    val triggers: List<String> = emptyList(),
    val steps: List<MacroStep>,
    val builtIn: Boolean = false,
)

/**
 * On-device multi-step voice macro & routine engine ($0 latency, zero cloud LLM needed).
 * Built-in presets + custom user macros persisted locally.
 */
object MacroHub {
    private const val PREFS_NAME = "luimas_macros_prefs"
    private const val KEY_CUSTOM = "custom_macros_json"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    val BUILT_INS: List<LuimasMacro> = listOf(
        LuimasMacro(
            id = "builtin_focus",
            name = "Focus Mode",
            description = "DND ON · Volume 15% · Brightness 45% · Home",
            triggers = listOf("focus mode", "study mode", "deep work", "ফোকাস মোড"),
            steps = listOf(
                MacroStep("dnd", "on", label = "DND ON"),
                MacroStep("volume", "15", "media", "Volume 15%"),
                MacroStep("brightness", "45", label = "Brightness 45%"),
                MacroStep("window", "home", label = "Home"),
            ),
            builtIn = true,
        ),
        LuimasMacro(
            id = "builtin_cinema",
            name = "Cinema Mode",
            description = "Volume 75% · Brightness 85% · Media play",
            triggers = listOf("cinema mode", "movie mode", "সিনেমা মোড"),
            steps = listOf(
                MacroStep("volume", "75", "media", "Volume 75%"),
                MacroStep("brightness", "85", label = "Brightness 85%"),
                MacroStep("media", "play", label = "Play media"),
            ),
            builtIn = true,
        ),
        LuimasMacro(
            id = "builtin_night",
            name = "Night Wind-Down",
            description = "Flashlight OFF · Volume 10% · Brightness 12% · DND ON",
            triggers = listOf("night mode", "sleep mode", "bedtime", "নাইট মোড"),
            steps = listOf(
                MacroStep("flashlight", "off", label = "Flashlight OFF"),
                MacroStep("volume", "10", "media", "Volume 10%"),
                MacroStep("brightness", "12", label = "Brightness 12%"),
                MacroStep("dnd", "on", label = "DND ON"),
            ),
            builtIn = true,
        ),
        LuimasMacro(
            id = "builtin_morning",
            name = "Morning Commute",
            description = "DND OFF · Brightness 80% · Volume 70%",
            triggers = listOf("morning mode", "commute mode", "মর্নিং মোড"),
            steps = listOf(
                MacroStep("dnd", "off", label = "DND OFF"),
                MacroStep("brightness", "80", label = "Brightness 80%"),
                MacroStep("volume", "70", "media", "Volume 70%"),
            ),
            builtIn = true,
        ),
        LuimasMacro(
            id = "builtin_clean_desk",
            name = "Clean Desk",
            description = "Flashlight OFF · Clear cursor/badges · Home",
            triggers = listOf("clean desk", "clear screen", "home clean"),
            steps = listOf(
                MacroStep("flashlight", "off", label = "Flashlight OFF"),
                MacroStep("window", "home", label = "Home"),
            ),
            builtIn = true,
        ),
    )

    fun listAll(context: Context): List<LuimasMacro> {
        val raw = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CUSTOM, null).orEmpty()
        val custom = if (raw.isBlank()) emptyList() else runCatching {
            json.decodeFromString<List<LuimasMacro>>(raw)
        }.getOrDefault(emptyList())
        return BUILT_INS + custom
    }

    fun matchByQuery(query: String, macros: List<LuimasMacro> = BUILT_INS): LuimasMacro? {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return null
        return macros.firstOrNull { m ->
            m.id.equals(q, ignoreCase = true) ||
                m.name.equals(q, ignoreCase = true) ||
                m.triggers.any { q.contains(it.lowercase(Locale.ROOT)) }
        }
    }

    fun saveCustom(context: Context, macro: LuimasMacro) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_CUSTOM, null).orEmpty()
        val custom = if (raw.isBlank()) emptyList() else runCatching {
            json.decodeFromString<List<LuimasMacro>>(raw)
        }.getOrDefault(emptyList())
        val next = custom.filterNot { it.id == macro.id } + macro.copy(builtIn = false)
        prefs.edit().putString(KEY_CUSTOM, json.encodeToString(next)).apply()
    }

    fun run(context: Context, query: String): Pair<Boolean, String> {
        val macro = matchByQuery(query, listAll(context))
            ?: return false to "Macro '$query' not found. Available: ${BUILT_INS.joinToString { it.name }}"
        val results = mutableListOf<String>()
        var okCount = 0
        for (step in macro.steps) {
            val res = when (step.tool) {
                "window" -> {
                    val w = WindowControlHub.perform(step.arg1)
                    w.ok to w.detail
                }
                else -> {
                    val s = SystemSettingsHub.dispatchUnified(context, step.tool, step.arg1, step.arg2)
                    s.ok to s.detail
                }
            }
            if (res.first) okCount++
            results.add(step.label.ifBlank { res.second })
        }
        return (okCount > 0) to "Ran ${macro.name} ($okCount/${macro.steps.size}): ${results.joinToString(" · ")}"
    }
}
