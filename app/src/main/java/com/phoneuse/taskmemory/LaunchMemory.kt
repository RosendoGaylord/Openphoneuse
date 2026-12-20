package com.phoneuse.taskmemory

import com.phoneuse.voice.RobotAction
import com.phoneuse.voice.RobotMotion
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

internal object OpenCommand {
    private val english = Regex("(?:(?:can|could|would|will) you )?(?:please )?(?:open|launch|start|go to) (?:the )?(.+?)(?: please)?")
    private val southAsian = Regex("(.+?) (?:खोलो|खोल दो|खोलिये|खोलें|ओपन करो|খোলো|খুলে দাও|ওপেন করো)")
    private val settings = setOf("setting", "settings", "phone setting", "phone settings", "system settings",
        "device settings", "सेटिंग", "सेटिंग्स", "সেটিং", "সেটিংস")
    private val compound = Regex("(^| )(and|then|or|with|from|on|in|to|after|before|और|फिर|আর|তারপর)( |$)")
    fun normalize(s: String) = s.lowercase().filter { it.isLetterOrDigit() || it.category == CharCategory.NON_SPACING_MARK || it.category == CharCategory.COMBINING_SPACING_MARK }
    /** Only interpret a bare spelling as a correction to a recent unresolved launch. */
    fun spelling(raw: String): String? {
        val s = raw.trim().lowercase().trimEnd('.', '?', '!')
        if (!Regex("[a-z](?:[ .-]+[a-z]){2,23}").matches(s)) return null
        return s.filter { it in 'a'..'z' }
    }

    fun parse(raw: String): String? {
        if (raw.length > 100) return null
        val s = raw.trim().lowercase().trimEnd('.', '?', '!', '।').replace(Regex("\\s+"), " ")
        val target = (english.matchEntire(s) ?: southAsian.matchEntire(s))?.groupValues?.get(1)
            ?.removeSuffix(" app")?.removeSuffix(" ऐप")?.removeSuffix(" অ্যাপ") ?: return null
        if (target in settings) return "settings"
        spelling(target)?.let { return it }
        if (target.length !in 2..48 || target.count { it == ' ' } > 4 ||
            compound.containsMatchIn(target) || !Regex("[\\p{L}\\p{M}\\p{N} ]+").matches(target)) return null
        return normalize(target).takeIf { it.length >= 2 }
    }
}

internal class LaunchMemory(private val context: Context) {
    private val prefs by lazy { context.getSharedPreferences("local_task_memory_v1", Context.MODE_PRIVATE) }
    data class Target(val pkg: String, val label: String, val intent: Intent)

    private fun settings(): Target? {
        val intent = Intent(Settings.ACTION_SETTINGS)
        val pkg = intent.resolveActivity(context.packageManager)?.packageName ?: return null
        return Target(pkg, "Settings", intent.setPackage(pkg))
    }

    private fun installed(pkg: String): Target? {
        val pm = context.packageManager
        val intent = pm.getLaunchIntentForPackage(pkg) ?: return null
        val info = intent.resolveActivityInfo(pm, 0) ?: return null
        if (info.packageName != pkg || !info.exported || !info.enabled) return null
        return Target(pkg, info.loadLabel(pm).toString(), intent)
    }

    fun resolve(key: String, memoryOn: Boolean): Target? {
        RobotMotion.show(RobotAction.FIND)
        if (key == "settings") return settings()
        val index = PhoneIndex.scan(context) ?: return null
        val matches = index.matches(key)
        if (matches.size > 1) return null
        matches.singleOrNull()?.let { return installed(it) }
        PhoneIndex.customTarget(context, key, index)?.let { return installed(it) }
        if (!memoryOn) return null
        val saved = prefs.getString("open:$key", null) ?: return null
        val target = installed(saved) ?: return null
        return target.takeIf { prefs.getString("label:$key", null) == OpenCommand.normalize(it.label) }
    }

    // Save only verified launch targets, never arbitrary intents, extras or the full request.
    fun learn(key: String, pkg: String) {
        val target = if (key == "settings") settings() else installed(pkg)
        if (target == null || target.pkg != pkg) return
        val label = if (key == "settings") key else OpenCommand.normalize(target.label)
        val initials = target.label.filter { it.isUpperCase() }.lowercase()
        if (key != label && !(key.length >= 3 && (label.startsWith(key) || label.endsWith(key))) &&
            !(key.length >= 2 && key == initials)) return
        prefs.edit().putInt("count:$key", prefs.getInt("count:$key", 0) + 1).putString("open:$key", pkg).putString("label:$key", label).apply()
    }

    suspend fun launch(target: Target, key: String, save: Boolean, language: String?, scope: CoroutineScope, verified: kotlinx.coroutines.CompletableDeferred<Boolean>? = null): String {
        RobotMotion.show(RobotAction.FIND)
        val service = PhoneUseAccessibilityService.instance
        val app = target.label
        return try {
            (service ?: context).startActivity(target.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            if (service == null) verified?.complete(false)
            if (service != null && (save || verified != null || com.phoneuse.voice.LiveVoiceService.phase.value.isNotEmpty())) scope.launch(Dispatchers.IO) verify@{
                try {
                    repeat(12) { attempt ->
                        delay(if (attempt < 4) 65L else 170L)
                        if (service.rootInActiveWindow?.packageName?.toString() == target.pkg) {
                            delay(85)
                            if (service.rootInActiveWindow?.packageName?.toString() != target.pkg) return@repeat
                            if (save) learn(key, target.pkg)
                            RobotMotion.show(RobotAction.DONE)
                            verified?.complete(true)
                            return@verify
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* No confirmation, no entry. */ }
                verified?.complete(false)
                RobotMotion.show(RobotAction.ERROR)
            }
            when (language?.substringBefore('-')) {
                "bn" -> "$app খুলছি।"
                "hi" -> "$app खोल रहा हूँ।"
                else -> "Opening $app."
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            verified?.complete(false)
            "Couldn't open $app."
        }
    }
}
