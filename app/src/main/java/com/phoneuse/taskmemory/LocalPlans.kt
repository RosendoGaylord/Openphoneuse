package com.phoneuse.taskmemory

import android.content.Context
import android.os.SystemClock
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

internal object PlanWords {
    private val separator = Regex("\\s*[,;]\\s*(?:(?:and then|and|then|और|फिर|আর|তারপর)\\s+)?|\\s+(?:and then|and|then|और फिर|और|फिर|আর|তারপর)\\s+")
    fun parts(raw: String): List<String>? {
        if (raw.length > 500) return null
        val s = raw.trim().lowercase().trimEnd('.', '!', '?', '।').replace(Regex("\\s+"), " ")
            .replace(Regex("^(?:i'm fine|please|can you|could you), "), "")
        return separator.split(s).takeIf { it.size in 1..6 && it.none { part -> part.isBlank() } }
    }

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

internal class LocalPlans(private val context: Context, private val scope: CoroutineScope) {
    private val commands = LocalCommands(context, scope)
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

    fun prepare(chat: Long, raw: String, enabled: Boolean): List<Step>? {
        val last = recent?.takeIf { it.chat == chat && SystemClock.elapsedRealtime() - it.time < 90_000 }
        recent = null
        var previous = last?.intent
        var pkg = last?.pkg
        val request = raw.trim().lowercase().trimEnd('.', '!', '?', '।')
        val saved = when {
            !enabled -> null
            request in setOf("repeat last routine", "repeat last sequence") -> prefs.getString("lastPlan", null)
            request.startsWith("run ") -> prefs.getString("alias:" + request.drop(4), null)
            else -> null
        }
        if (saved != null && !prefs.contains("plan:$saved")) return null
        val parts = PlanWords.parts(saved ?: raw) ?: return null
        return parts.mapIndexed { index, part ->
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
    }

    suspend fun run(chat: Long, steps: List<Step>, save: Boolean, language: String?): String {
        val answers = mutableListOf<String>()
        val multi = steps.size > 1
        val name = steps.joinToString(" then ") { it.description() }
        for (step in steps) {
            currentCoroutineContext().ensureActive()
            val verified = if (multi) CompletableDeferred<Boolean>() else null
            val answer = if (step.app != null) {
                apps.launch(step.app, requireNotNull(step.key), save, language, scope, verified)
            } else commands.execute(requireNotNull(step.task), save, language, verified)
            val confirmed = verified?.let { withTimeoutOrNull(2400L) { it.await() } }
            if (multi && confirmed != true) {
                recent = null
                if (save && prefs.contains("plan:$name")) {
                    prefs.edit().putInt("failed:$name", prefs.getInt("failed:$name", 0) + 1).apply()
                }
                return "Stopped at step ${answers.size + 1} of ${steps.size}. " +
                    if (confirmed == false) answer else "Couldn't verify ${step.description()}."
            }
            answers.add(answer)
            recent = Recent(chat, SystemClock.elapsedRealtime(), step.intent, step.app?.pkg)
        }
        if (!multi) return answers.first()
        if (save) {
            val key = "plan:$name"
            prefs.edit().putInt(key, prefs.getInt(key, 0) + 1).putString("lastPlan", name).apply()
        }
        return when (language?.substringBefore('-')) {
            "bn" -> "${steps.size}টি কাজ হয়েছে।"
            "hi" -> "${steps.size} काम हो गए।"
            else -> "Completed ${steps.size} steps."
        } + if (steps.any { it.intent == "brightness_read" || it.intent == "flashlight_status" }) " " + answers.joinToString(" ") else ""
    }
}
