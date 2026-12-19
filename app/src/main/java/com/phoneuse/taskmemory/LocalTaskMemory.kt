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
        prefs.edit().putString("entries", arr.toString()).apply()
    }

    fun clear() { prefs.edit().clear().apply() }

    companion object {
        val ALLOWED_INTENTS = setOf("flashlight_on", "flashlight_off", "flashlight_status", "volume_set", "brightness_set", "brightness_read")
        val ALLOWED_EXECUTORS = setOf("native_flashlight", "native_audio", "native_brightness")
    }
}

/**
 * Conservative offline recognition; caller must still check permissions and
 * execute through existing Android native tools, then verify the result.
 */
object OfflineTaskResolver {
    data class Match(val intent: String, val argument: Int? = null)
    fun resolve(raw: String): Match? {
        val text = raw.trim().lowercase().replace(Regex("\\s+"), " ")
        val flashlight = listOf("flashlight", "torch", "ফ্ল্যাশলাইট", "টর্চ", "टॉर्च", "फ्लैशलाइट")
        if (flashlight.any { it in text }) {
            val on = listOf("on", "চালু", "জ্বালাও", "জ্বালিয়ে", "ऑन", "चालू", "जलाओ")
            val off = listOf("off", "বন্ধ", "নিভাও", "बंद", "बुझाओ")
            return when {
                off.any { it in text } -> Match("flashlight_off")
                on.any { it in text } -> Match("flashlight_on")
                else -> null
            }
        }
        val brightness = listOf("brightness", "ব্রাইটনেস", "উজ্জ্বলতা", "ब्राइटनेस")
        val volume = listOf("volume", "ভলিউম", "आवाज़", "वॉल्यूम")
        val number = Regex("(?<!\\d)(\\d{1,3})(?!\\d)").find(text)?.groupValues?.get(1)?.toIntOrNull()
        if (brightness.any { it in text }) {
            if (number != null && number in 0..100) return Match("brightness_set", number)
            return Match("brightness_read")
        }
        if (volume.any { it in text } && number != null && number in 0..100) return Match("volume_set", number)
        return null
    }
}
