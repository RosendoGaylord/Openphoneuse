package com.phoneuse.capabilities

import android.content.Context
import com.phoneuse.screenintel.CrossScriptMatcher
import com.phoneuse.screenintel.SpokenNumberNormalizer
import com.phoneuse.service.PhoneUseAccessibilityService
import java.util.Locale

data class InstantRouteResult(
    val handled: Boolean,
    val ok: Boolean = false,
    val reply: String = "",
    val stayedInApp: Boolean = true,
)

/**
 * 0ms zero-LLM local intent router for everyday EN / HI / BN / Banglish / Hinglish commands:
 * flashlight, volume, brightness, DND, media controls, quick settings panels, window actions,
 * and instant app launching.
 */
object InstantIntentRouter {
    private val torchOn = Regex("""(?i).*(?:flashlight|torch|ফ্ল্যাশলাইট|টর্চ|টর্চলাইট|टॉर्च|फ्लैशलाइट).*(?:on|enable|start|চালু|অন|জ্বালাও|जलाओ|चालू).*|.*(?:turn on|switch on)\s+(?:the\s+)?(?:flashlight|torch).*""")
    private val torchOff = Regex("""(?i).*(?:flashlight|torch|ফ্ল্যাশলাইট|টর্চ|টর্চলাইট|टॉर्च|फ्लैशलाइट).*(?:off|disable|stop|বন্ধ|অফ|নেভাও|बंद|बुझाओ).*|.*(?:turn off|switch off)\s+(?:the\s+)?(?:flashlight|torch).*""")
    private val dndOn = Regex("""(?i).*(?:dnd|do not disturb|ডিএনডি|ডু নট ডিস্টার্ব).*(?:on|enable|চালু|অন|करो).*|.*(?:turn on|enable)\s+(?:dnd|do not disturb).*""")
    private val dndOff = Regex("""(?i).*(?:dnd|do not disturb|ডিএনডি|ডু নট ডিস্টার্ব).*(?:off|disable|বন্ধ|অফ|बंद).*|.*(?:turn off|disable)\s+(?:dnd|do not disturb).*""")
    private val volumeSet = Regex("""(?i).*(?:volume|ভলিউম|आवाज|वॉल्यूम)\D{0,14}(\d{1,3}).*""")
    private val brightnessSet = Regex("""(?i).*(?:brightness|ব্রাইটনেস|आलो|रोशनी|ब्राइटनेस)\D{0,14}(\d{1,3}).*""")
    private val mediaPause = Regex("""(?i)^(?:pause|stop)(?: (?:music|song|video|media|playback))?$|(?:গান|মিউজিক|ভিডিও)\s*(?:থামাও|বন্ধ করো|পজ করো)""")
    private val mediaPlay = Regex("""(?i)^(?:play|resume)(?: (?:music|song|video|media|playback))?$|(?:গান|মিউজিক)\s*(?:চালাও|প্লে করো)""")
    private val mediaNext = Regex("""(?i)^(?:next|skip)(?: (?:song|track|music|video))?$|(?:পরের|নেক্সট)\s*(?:গান|ট্র্যাক)""")
    private val mediaPrev = Regex("""(?i)^(?:previous|prev|last)(?: (?:song|track|music|video))?$|(?:আগের)\s*(?:গান|ট্র্যাক)""")
    private val splitScreen = Regex("""(?i).*(?:split screen|স্প্লিট স্ক্রিন|स्प्लिट स्क्रीन).*""")
    private val lockScreen = Regex("""(?i)^(?:lock screen|lock phone|ফোন লক করো|স্ক্রিন লক করো|फोन लॉक करो)$""")
    private val takeShot = Regex("""(?i)^(?:take (?:a )?screenshot|screenshot|স্ক্রিনশট নাও|স্ক্রিনশট|स्क्रीनशॉट लो)$""")
    private val openRecents = Regex("""(?i)^(?:open recents|recents|recent apps|রিসেন্ট অ্যাপ)$""")
    private val openNotifs = Regex("""(?i)^(?:open notifications|show notifications|notifications|নোটিফিকেশন দেখাও)$""")
    private val countApps = Regex("""(?i).*(?:how many|total|count|koto\s*gula|kotogulo|কতগুলো|কতটা|কয়টা|कितने).*(?:apps?|অ্যাপ).*""")
    private val youtubeSearch = Regex("""(?i)^(?:youtube\s+(?:khule|open\s+kore|khole|pe|par)\s+(.+?)\s*(?:search\s*koro|search\s*karo|chalao|play\s*koro|bajao)?|(?:play|search)\s+(.+?)\s+on\s+youtube)$""")
    private val openApp = Regex("""(?i)^(?:open|launch|খোলো|খুলে দাও|खोलो)\s+(.{2,32})$""")
    private val openAppSuffix = Regex("""(?i)^(.{2,32}?)\s+(?:open করো|open koro|open karo|খোলো|খুলে দাও|खोलो|खोल दो)$""")

    /** Pure-JVM parser preview for unit tests. Returns action tag or null. */
    fun matchIntentTag(raw: String): String? {
        val s = SpokenNumberNormalizer.normalizeDigits(raw).trim().trimEnd('.', '!', '?', '।')
        if (s.isEmpty() || s.split(Regex("""\s+""")).size > 8) return null
        return when {
            torchOn.matches(s) -> "torch_on"
            torchOff.matches(s) -> "torch_off"
            dndOn.matches(s) -> "dnd_on"
            dndOff.matches(s) -> "dnd_off"
            volumeSet.matches(s) -> "volume"
            brightnessSet.matches(s) -> "brightness"
            mediaPause.matches(s) -> "media_pause"
            mediaPlay.matches(s) -> "media_play"
            mediaNext.matches(s) -> "media_next"
            mediaPrev.matches(s) -> "media_prev"
            splitScreen.matches(s) -> "split_screen"
            lockScreen.matches(s) -> "lock_screen"
            takeShot.matches(s) -> "screenshot"
            openRecents.matches(s) -> "recents"
            openNotifs.matches(s) -> "notifications"
            countApps.matches(s) -> "count_apps"
            youtubeSearch.matches(s) -> "youtube_play"
            openApp.matches(s) || openAppSuffix.matches(s) -> "open_app"
            else -> null
        }
    }

    suspend fun tryHandle(context: Context, raw: String): InstantRouteResult {
        val s = SpokenNumberNormalizer.normalizeDigits(raw).trim().trimEnd('.', '!', '?', '।')
        val tag = matchIntentTag(s) ?: return InstantRouteResult(handled = false)
        return when (tag) {
            "torch_on" -> SystemSettingsHub.setFlashlight(context, true).let { InstantRouteResult(true, it.ok, it.detail) }
            "torch_off" -> SystemSettingsHub.setFlashlight(context, false).let { InstantRouteResult(true, it.ok, it.detail) }
            "dnd_on" -> SystemSettingsHub.setDnd(context, true).let { InstantRouteResult(true, it.ok, it.detail) }
            "dnd_off" -> SystemSettingsHub.setDnd(context, false).let { InstantRouteResult(true, it.ok, it.detail) }
            "volume" -> {
                val pct = volumeSet.matchEntire(s)?.groupValues?.get(1)?.toIntOrNull() ?: return InstantRouteResult(false)
                val stream = if (s.lowercase(Locale.ROOT).contains("ring")) "ring" else "media"
                SystemSettingsHub.setVolume(context, stream, pct).let { InstantRouteResult(true, it.ok, it.detail) }
            }
            "brightness" -> {
                val pct = brightnessSet.matchEntire(s)?.groupValues?.get(1)?.toIntOrNull() ?: return InstantRouteResult(false)
                SystemSettingsHub.setBrightness(context, pct).let { InstantRouteResult(true, it.ok, it.detail) }
            }
            "media_pause" -> SystemSettingsHub.mediaControl(context, "pause").let { InstantRouteResult(true, it.ok, it.detail) }
            "media_play" -> SystemSettingsHub.mediaControl(context, "play").let { InstantRouteResult(true, it.ok, it.detail) }
            "media_next" -> SystemSettingsHub.mediaControl(context, "next").let { InstantRouteResult(true, it.ok, it.detail) }
            "media_prev" -> SystemSettingsHub.mediaControl(context, "prev").let { InstantRouteResult(true, it.ok, it.detail) }
            "split_screen" -> WindowControlHub.perform("split_screen").let { InstantRouteResult(true, it.ok, it.detail, stayedInApp = false) }
            "lock_screen" -> WindowControlHub.perform("lock_screen").let { InstantRouteResult(true, it.ok, it.detail, stayedInApp = false) }
            "screenshot" -> WindowControlHub.perform("screenshot").let { InstantRouteResult(true, it.ok, it.detail) }
            "recents" -> WindowControlHub.perform("recents").let { InstantRouteResult(true, it.ok, it.detail, stayedInApp = false) }
            "notifications" -> WindowControlHub.perform("notifications").let { InstantRouteResult(true, it.ok, it.detail) }
            "count_apps" -> {
                val svc = PhoneUseAccessibilityService.instance ?: return InstantRouteResult(false)
                val all = svc.controller.installedApps()
                InstantRouteResult(true, true, "There are ${all.size} installed apps on your phone.")
            }
            "youtube_play" -> {
                val m = youtubeSearch.matchEntire(s) ?: return InstantRouteResult(false)
                val q = m.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.trim() ?: return InstantRouteResult(false)
                val svc = PhoneUseAccessibilityService.instance ?: return InstantRouteResult(false)
                val ok = svc.controller.openUri("https://www.youtube.com/results?search_query=${java.net.URLEncoder.encode(q, "UTF-8")}")
                InstantRouteResult(true, ok, if (ok) "Opened YouTube search for '$q'." else "Could not open YouTube.", stayedInApp = !ok)
            }
            "open_app" -> {
                val appQuery = (openApp.matchEntire(s) ?: openAppSuffix.matchEntire(s))?.groupValues?.get(1)?.trim()
                    ?: return InstantRouteResult(false)
                // Let complex multi-word instructions (e.g. "open YouTube and search ...") go to AgentLoop
                if (appQuery.lowercase(Locale.ROOT).let { " and " in it || " then " in it || " kore " in it || " করে " in it }) {
                    return InstantRouteResult(handled = false)
                }
                val svc = PhoneUseAccessibilityService.instance ?: return InstantRouteResult(false)
                val apps = svc.controller.installedApps()
                val match = CrossScriptMatcher.rankCandidates(appQuery, apps.map { it.packageName to it.label }, minScore = 0.78f).firstOrNull()
                    ?: return InstantRouteResult(handled = false)
                val ok = svc.controller.launchApp(match.id)
                InstantRouteResult(true, ok, if (ok) "Opened ${match.label}." else "Could not open ${match.label}.", stayedInApp = !ok)
            }
            else -> InstantRouteResult(handled = false)
        }
    }
}
