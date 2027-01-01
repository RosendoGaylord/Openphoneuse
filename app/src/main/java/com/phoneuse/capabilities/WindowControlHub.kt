package com.phoneuse.capabilities

import android.accessibilityservice.AccessibilityService
import android.os.Build
import com.phoneuse.service.PhoneUseAccessibilityService
import java.util.Locale

data class WindowActionResult(val ok: Boolean, val action: String, val detail: String)

/**
 * Native Android window & system navigation hub using Accessibility global actions
 * (non-root friendly). Ported from DeepX Jarvis `WindowControlHub.kt`.
 */
object WindowControlHub {
    fun perform(action: String): WindowActionResult {
        val svc = PhoneUseAccessibilityService.instance
            ?: return WindowActionResult(false, action, "Accessibility service is off.")
        val norm = action.trim().lowercase(Locale.ROOT)
        val ok = when (norm) {
            "home", "minimize", "minimize_window" ->
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            "back" ->
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            "recents", "overview" ->
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            "switch", "switch_app", "last_app", "previous_app" -> {
                val first = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                if (first) {
                    runCatching { Thread.sleep(160L) }
                    svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                } else {
                    false
                }
            }
            "split", "split_screen", "snap_left", "snap_right" ->
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
            "notifications", "shade" ->
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            "quick_settings", "qs" ->
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
            "power", "power_dialog" ->
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG)
            "lock", "lock_screen" ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
                } else {
                    false
                }
            "screenshot" ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)
                } else {
                    false
                }
            else -> return WindowActionResult(false, norm, "Unknown window action '$action'.")
        }
        return WindowActionResult(ok, norm, if (ok) "Performed $norm." else "Could not perform $norm.")
    }
}
