package com.phoneuse.taskmemory

import android.content.Context
import android.os.SystemClock
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal object PlanWords {
    private val separator = Regex("\\s*[,;]\\s*(?:(?:and then|and|then|और|फिर|আর|তারপর)\\s+)?|\\s+(?:and then|and|then|और फिर|और|फिर|আর|তারপর)\\s+")
    fun parts(raw: String): List<String>? {
        if (raw.length > 500) return null
        val s = raw.trim().lowercase().trimEnd('.', '!', '?', '।').replace(Regex("\\s+"), " ")
            .replace(Regex("^(?:i'm fine|please|can you|could you), "), "")
        return separator.split(s).takeIf { it.size in 1..6 && it.none { part -> part.isBlank() } }
    }

    // Keep package order and repetitions. Renaming an alias must not silently retarget a routine.
    fun sameTargets(saved: String?, current: List<String>): Boolean =
        saved.orEmpty() == current.joinToString("|")

    fun expand(part: String, previous: String?): String {
        val s = part.replace(Regex("^(?:reduce|lower|raise|increase) (?:the )?((?:media )?volume|brightness) to "), "set $1 to ")
        return when {
            previous?.startsWith("flashlight_") == true && s in listOf("turn it off", "switch it off", "इसे बंद करो", "ওটা বন্ধ করো", "বন্ধ করো") -> "flashlight off"
            previous?.startsWith("flashlight_") == true && s in listOf("turn it on", "switch it on", "इसे चालू करो", "ওটা চালু করো", "চালু করো") -> "flashlight on"
            s.startsWith("set it to ") && previous == "volume_set" -> s.replaceFirst("it", "volume")
            s.startsWith("set it to ") && previous?.startsWith("brightness_") == true -> s.replaceFirst("it", "brightness")
            else -> s
        }
    }
}

internal class LocalPlans(context: Context) {
    private val memory = LocalTaskMemory(context)
    private val commands = LocalCommands(context)
    private val apps = LaunchMemory(context)
    private val prefs = context.getSharedPreferences("local_task_memory_v1", Context.MODE_PRIVATE)
    private data class Recent(val chat: Long, val time: Long, val intent: String, val pkg: String?)
    @Volatile private var recent: Recent? = null
    data class Step(val task: OfflineTaskResolver.Match?, val key: String?, val app: LaunchMemory.Target?) {
        val intent: String get() = task?.intent ?: "open"
        fun description(): String = when (intent) {
            "open" -> "open $key"
            "brightness_read" -> "check brightness"
            "brightness_set" -> "set brightness to ${task?.argument}%"
            "volume_set" -> "set volume to ${task?.argument}%"
            else -> intent.replace('_', ' ')
        }
    }

    private fun savedName(raw: String): String? {
        val request = raw.trim().lowercase().trimEnd('.', '!', '?', '।')
        return when {
            request in setOf("repeat last routine", "repeat last sequence") -> prefs.getString("lastPlan", null)
            request.startsWith("run ") -> prefs.getString("alias:" + request.drop(4), null)
            else -> null
        }
    }

    fun isSavedRequest(raw: String) = savedName(raw) != null

    fun prepare(chat: Long, raw: String, enabled: Boolean): List<Step>? {
        val last = recent?.takeIf { it.chat == chat && SystemClock.elapsedRealtime() - it.time < 90_000 }
        recent = null
        var previous = last?.intent
        var pkg = last?.pkg
        val saved = if (enabled) savedName(raw) else null
        if (saved != null && !prefs.contains("plan:$saved")) return null
        val parts = PlanWords.parts(saved ?: raw) ?: return null
        val steps = parts.mapIndexed { index, part ->
            var command = PlanWords.expand(part, previous)
            if (command in setOf("close it", "exit it", "leave it")) {
                if (previous != "open" || pkg == null) return null
                if (index == 0 && PhoneUseAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString() != pkg) return null
                command = "back"
            }
            val task = OfflineTaskResolver.resolve(command)
            val step = if (task != null) Step(task, null, null) else {
                val key = OpenCommand.parse(command) ?: return null
                val app = apps.resolve(key, enabled) ?: return null
                Step(null, key, app)
            }
            previous = step.intent
            pkg = step.app?.pkg
            step
        }
        if (saved != null) {
            val targets = steps.mapNotNull { it.app?.pkg }
            // Older plans did not store a package list. Reuse only existing verified launch entries.
            val stored = prefs.getString("targets:$saved", null) ?: steps.mapNotNull { step ->
                step.key?.let { prefs.getString("open:$it", null) }
            }.joinToString("|")
            if (!PlanWords.sameTargets(stored, targets)) return null
        }
        return steps
    }

    suspend fun run(chat: Long, steps: List<Step>, save: Boolean, language: String?): LocalResult {
        val answers = mutableListOf<String>()
        val multi = steps.size > 1
        val name = steps.joinToString(" then ") { it.description() }
        for (step in steps) {
            currentCoroutineContext().ensureActive()
            val result = if (step.app != null) {
                apps.launch(step.app, requireNotNull(step.key), save, language)
            } else commands.execute(requireNotNull(step.task), save, language)
            currentCoroutineContext().ensureActive()
            if (!result.verified) {
                recent = null
                if (save) memory.recordUnverified(step.intent, step.key)
                if (!multi) return result
                if (save && prefs.contains("plan:$name")) {
                    prefs.edit().putInt("failed:$name", prefs.getInt("failed:$name", 0) + 1).apply()
                }
                return LocalResult("Stopped at step ${answers.size + 1} of ${steps.size}. " + result.message, false)
            }
            answers.add(result.message)
        }
        val last = steps.last()
        recent = Recent(chat, SystemClock.elapsedRealtime(), last.intent, last.app?.pkg)
        if (!multi) return LocalResult(answers.first(), true)
        if (save) {
            val key = "plan:$name"
            val targets = steps.mapNotNull { it.app?.pkg }.joinToString("|")
            val previous = prefs.getString("targets:$name", null)
            if (previous != null && previous != targets) {
                return LocalResult("Steps completed. The saved app changed, so I left the old routine unchanged.", true)
            }
            prefs.edit().putInt(key, prefs.getInt(key, 0) + 1).putString("lastPlan", name)
                .putString("targets:$name", targets).apply()
        }
        val summary = when (language?.substringBefore('-')) {
            "bn" -> "${steps.size}টি কাজ হয়েছে।"
            "hi" -> "${steps.size} काम हो गए।"
            else -> "Completed ${steps.size} steps."
        } + if (steps.any { it.intent == "brightness_read" || it.intent == "flashlight_status" }) " " + answers.joinToString(" ") else ""
        return LocalResult(summary, true)
    }
}
