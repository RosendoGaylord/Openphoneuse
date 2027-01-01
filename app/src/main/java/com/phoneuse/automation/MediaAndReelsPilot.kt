package com.phoneuse.automation

import android.content.Context
import com.phoneuse.capabilities.SystemSettingsHub
import com.phoneuse.screenintel.AdaptiveScreenPilot
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.vision.OnDeviceVisionTools
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * Unified voice pilot for short-video Reels/Shorts, Media playback, and PDF/Document paging.
 * Combines DeepX Jarvis `InstagramVoice.kt`, `PlaybackControl.kt`, and `DocumentVoice.kt`.
 */
object MediaAndReelsPilot {

    suspend fun perform(context: Context, rawAction: String): Pair<Boolean, String> {
        val action = rawAction.trim().lowercase(Locale.ROOT)
        val svc = PhoneUseAccessibilityService.instance
        return when (action) {
            "next_reel", "next_short", "scroll_next" -> {
                if (svc == null) return false to "Accessibility service is off."
                val ok = svc.controller.scroll(null, "down")
                ok to if (ok) "Scrolled to next reel." else "Could not scroll."
            }
            "prev_reel", "previous_reel", "prev_short" -> {
                if (svc == null) return false to "Accessibility service is off."
                val ok = svc.controller.scroll(null, "up")
                ok to if (ok) "Scrolled to previous reel." else "Could not scroll."
            }
            "like_reel", "double_tap_like" -> {
                if (svc == null) return false to "Accessibility service is off."
                val b = svc.getSystemService(android.view.WindowManager::class.java).currentWindowMetrics.bounds
                val cx = b.width() / 2
                val cy = b.height() / 2
                val ok1 = svc.controller.tap(cx, cy)
                delay(90L)
                val ok2 = svc.controller.tap(cx, cy)
                (ok1 && ok2) to if (ok1 && ok2) "Double-tapped to like." else "Could not double-tap."
            }
            "open_reels" -> {
                val res = AdaptiveScreenPilot.smartTap("Reels")
                res.ok to res.detail
            }
            "open_messages", "open_dm" -> {
                val res = AdaptiveScreenPilot.smartTap("Messages")
                res.ok to res.detail
            }
            "open_profile" -> {
                val res = AdaptiveScreenPilot.smartTap("Profile")
                res.ok to res.detail
            }
            "next_page", "page_down" -> {
                if (svc == null) return false to "Accessibility service is off."
                val ok = svc.controller.scroll(null, "down")
                ok to if (ok) "Moved to next page." else "Could not turn page."
            }
            "prev_page", "page_up" -> {
                if (svc == null) return false to "Accessibility service is off."
                val ok = svc.controller.scroll(null, "up")
                ok to if (ok) "Moved to previous page." else "Could not turn page."
            }
            "read_page", "read_document" -> {
                val res = OnDeviceVisionTools.extractScreenText("auto")
                res.fold(
                    onSuccess = { txt -> (txt.isNotBlank()) to txt.ifBlank { "No readable text found on page." }.take(2_500) },
                    onFailure = { e -> false to (e.message ?: "OCR failed.") },
                )
            }
            "play", "pause", "toggle", "next", "prev", "stop" -> {
                val res = SystemSettingsHub.mediaControl(context, action)
                res.ok to res.detail
            }
            else -> false to "Unknown media/reel action '$rawAction'."
        }
    }
}
