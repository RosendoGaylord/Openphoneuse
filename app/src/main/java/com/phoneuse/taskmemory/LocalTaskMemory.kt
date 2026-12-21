package com.phoneuse.taskmemory

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Device-only cache of successful, non-sensitive command templates.
 * Does not store spoken transcripts, passwords, OTPs, or screen contents.
 */
class LocalTaskMemory(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("local_task_memory_v1", Context.MODE_PRIVATE)

    data class Entry(val intent: String, val executor: String, val successes: Int)

    @Synchronized
    fun recordVerifiedSuccess(intent: String, executor: String) {
        if (intent !in ALLOWED_INTENTS || executor !in ALLOWED_EXECUTORS) return
        val existing = entries().associateBy { it.intent }
        val next = existing.toMutableMap()
        next[intent] = Entry(intent, executor, (existing[intent]?.successes ?: 0) + 1)
        val arr = JSONArray()
        next.values.sortedBy { it.intent }.forEach {
            arr.put(JSONObject().put("intent", it.intent).put("executor", it.executor).put("successes", it.successes))
        }
        prefs.edit().putString("entries", arr.toString()).apply()
    }

    @Synchronized
    fun entries(): List<Entry> = try {
        val arr = JSONArray(prefs.getString("entries", "[]"))
        (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i) ?: return@mapNotNull null
            val intent = obj.optString("intent")
            val executor = obj.optString("executor")
            if (intent !in ALLOWED_INTENTS || executor !in ALLOWED_EXECUTORS) null
            else Entry(intent, executor, obj.optInt("successes", 0))
        }
    } catch (_: Exception) { emptyList() }

    @Synchronized
    fun forget(intent: String) {
        val arr = JSONArray()
        entries().filterNot { it.intent == intent }.forEach {
            arr.put(JSONObject().put("intent", it.intent).put("executor", it.executor).put("successes", it.successes))
        }
        prefs.edit().remove("unverified:$intent").putString("entries", arr.toString()).apply()
    }

    data class Row(val id: String, val title: String, val count: Int, val alias: String? = null, val failures: Int = 0)

    /** Only count unsuccessful attempts against an already learned template. */
    fun recordUnverified(intent: String, key: String?) {
        val id = when {
            intent == "open" && key != null && prefs.contains("open:$key") -> "open:$key"
            intent in ALLOWED_INTENTS && entries().any { it.intent == intent } -> intent
            else -> return
        }
        val counter = "unverified:$id"
        prefs.edit().putInt(counter, prefs.getInt(counter, 0) + 1).apply()
    }

    fun rows(): List<Row> {
        val all = prefs.all
        val commands = entries().map { Row(it.intent, it.intent.replace('_', ' '), it.successes, failures = all["unverified:${it.intent}"] as? Int ?: 0) }
        val apps = all.keys.filter { it.startsWith("open:") }.map {
            val key = it.removePrefix("open:")
            Row(it, "open $key", all["count:$key"] as? Int ?: 1, failures = all["unverified:$it"] as? Int ?: 0)
        }
        val plans = all.keys.filter { it.startsWith("plan:") }.map {
            val name = it.removePrefix("plan:")
            val alias = all.entries.firstOrNull { e -> e.key.startsWith("alias:") && e.value == name }
            Row(it, name, all[it] as? Int ?: 0, alias?.key?.removePrefix("alias:"), all["failed:$name"] as? Int ?: 0)
        }
        return plans.sortedBy { it.title } + (commands + apps).sortedBy { it.title }
    }

    fun rename(row: Row, input: String): Boolean {
        val name = input.trim().lowercase()
        if (!row.id.startsWith("plan:") || !prefs.contains(row.id)) return false
        if (name.isNotEmpty() && (!Regex("[\\p{L}\\p{M}\\p{N} ]{2,36}").matches(name) ||
                (name != row.alias && prefs.contains("alias:$name")))) return false
        if (row.alias != null && prefs.getString("alias:${row.alias}", null) != row.title) return false
        val edit = prefs.edit()
        row.alias?.let { edit.remove("alias:$it") }
        if (name.isNotEmpty()) edit.putString("alias:$name", row.title)
        edit.apply()
        return true
    }

    /** Reassign only the shortcut. Both plans retain their own verification history. */
    @Synchronized fun useLastPlanInstead(row: Row): Boolean {
        val alias = row.alias ?: return false
        val target = prefs.getString("lastPlan", null) ?: return false
        if (prefs.getString("alias:$alias", null) != row.title || !prefs.contains(row.id) ||
            target == row.title || prefs.getInt("plan:$target", 0) <= 0 ||
            prefs.all.any { (key, value) -> key.startsWith("alias:") && value == target }) return false
        prefs.edit().putString("alias:$alias", target).apply()
        return true
    }

    @Synchronized fun remove(row: Row) {
        when {
            row.id.startsWith("plan:") -> {
                val edit = prefs.edit().remove(row.id).remove("failed:${row.title}").remove("targets:${row.title}")
                if (prefs.getString("lastPlan", null) == row.title) edit.remove("lastPlan")
                prefs.all.forEach { (key, value) ->
                    if (key.startsWith("alias:") && value == row.title) edit.remove(key)
                }
                edit.apply()
            }
            row.id.startsWith("open:") -> {
                val key = row.id.removePrefix("open:")
                prefs.edit().remove(row.id).remove("label:$key").remove("count:$key").remove("unverified:open:$key").apply()
            }
            else -> forget(row.id)
        }
    }

    fun observe(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.registerOnSharedPreferenceChangeListener(listener)

    fun stopObserving(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(listener)

    fun clear() { prefs.edit().clear().apply() }

    companion object {
        val ALLOWED_INTENTS = setOf("back", "flashlight_on", "flashlight_off", "flashlight_status", "volume_set", "brightness_set", "brightness_read")
        val ALLOWED_EXECUTORS = setOf("native_back", "native_flashlight", "native_audio", "native_brightness")
    }
}

/**
 * Conservative offline recognition; caller must still check permissions and
 * execute through existing Android native tools, then verify the result.
 */
object OfflineTaskResolver {
    data class Match(val intent: String, val argument: Int? = null)
    private val whitespace = Regex("\\s+")
    private val prefix = Regex("^(?:i'm fine )?(?:(?:can|could|would|will) you )?(?:please )?")
    private const val lamp = "(?:(?:the |my )?(?:flash ?light|torch|टॉर्च|टार्च|फ्लैशलाइट|ফ্ল্যাশলাইট|টর্চ)(?:টা)?)"
    private fun lampCommand(state: String) =
        Regex("(?:(?:turn|switch) $state $lamp|(?:(?:turn|switch) )?$lamp $state|$state $lamp)")
    private val turnOn = lampCommand("on")
    private val turnOff = lampCommand("off")
    private val localOn = Regex("$lamp (?:ऑन|चालू|जलाओ|जला|চালু|অন|জ্বালাও|জ্বালিয়ে)(?: कर दो| करो| दो| করো| দাও)?")
    private val localOff = Regex("$lamp (?:ऑफ|ऑफ़|बंद|बुझाओ|बुझा|বন্ধ|অফ|নিভাও|নিভিয়ে)(?: कर दो| करो| दो| করো| দাও)?")
    private val status = Regex("(?:is $lamp (?:on|off)|$lamp status|check $lamp)")
    private val readBrightness = Regex("(?:(?:check|show|read|what is|what's) )?(?:(?:the|my|current|screen) )*brightness")
    private val level = Regex("(?:(?:set|change) )?(?:(?:my|the) )?((?:media )?volume|(?:screen )?brightness|ब्राइटनेस|वॉल्यूम|आवाज़|ব্রাইটনেস|ভলিউম) (?:to |को )?([0-9]{1,3})(?: ?%| percent| प्रतिशत| परसेंट| পার্সেন্ট)?(?: कर दो| करो| করো)?")

    fun resolve(raw: String): Match? {
        if (raw.length > 180) return null
        val text = raw.lowercase().replace('’', '\'').replace(',', ' ').trim()
            .trimEnd('.', '!', '?', '।').trim().replace(whitespace, " ")
            .replaceFirst(prefix, "").removeSuffix(" please")
        return when {
            text in setOf("back", "go back", "press back", "go back one step", "পিছনে যাও", "পেছনে যাও", "ব্যাক", "वापस जाओ", "पीछे जाओ", "बैक") -> Match("back")
            status.matches(text) -> Match("flashlight_status")
            turnOn.matches(text) || localOn.matches(text) -> Match("flashlight_on")
            turnOff.matches(text) || localOff.matches(text) -> Match("flashlight_off")
            readBrightness.matches(text) -> Match("brightness_read")
            else -> {
                val m = level.matchEntire(text) ?: return null
                val percent = m.groupValues[2].toInt()
                if (percent !in 0..100) return null
                val brightness = m.groupValues[1] in setOf("brightness", "screen brightness", "ब्राइटनेस", "ব্রাইটনেস")
                Match(if (brightness) "brightness_set" else "volume_set", percent)
            }
        }
    }
}
