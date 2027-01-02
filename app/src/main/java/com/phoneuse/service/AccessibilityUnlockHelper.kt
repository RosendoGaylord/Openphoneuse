package com.phoneuse.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings

/**
 * Android 13-16 Restricted Settings 3-step unlock helper adapted from DeepX Jarvis `PermissionChecker`.
 * Hides any active overlay before opening system Settings so tapjacking protection never blocks
 * the Accessibility toggle, and uses FLAG_ACTIVITY_CLEAR_TASK so switching between Accessibility
 * and App Info never gets stuck on a stale Settings page.
 */
object AccessibilityUnlockHelper {

    private const val EXTRA_FRAGMENT_ARG_KEY = ":settings:fragment_args_key"
    private const val EXTRA_SHOW_FRAGMENT_ARGS = ":settings:show_fragment_args"

    val THREE_STEP_GUIDE_EN = listOf(
        "1. Open Accessibility → tap Luimas once (triggers Android's Restricted setting / Access denied notice).",
        "2. Open App Info → tap ⋮ (top right) → Allow restricted settings → confirm PIN/fingerprint.",
        "3. Return to Accessibility → Luimas → switch ON. (If ⋮ is hidden on Android 15/16, reinstall via SAI / APKMirror Installer / ADB.)",
    )

    fun isAccessibilityEnabled(context: Context): Boolean {
        if (PhoneUseAccessibilityService.instance != null) return true
        val cn = ComponentName(context, PhoneUseAccessibilityService::class.java)
        val expectedFull = cn.flattenToString()
        val expectedShort = cn.flattenToShortString()
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty()
        return enabled.split(':').any { raw ->
            val entry = raw.trim()
            entry.equals(expectedFull, ignoreCase = true) ||
                entry.equals(expectedShort, ignoreCase = true) ||
                (entry.startsWith("${context.packageName}/", ignoreCase = true) &&
                    entry.endsWith("PhoneUseAccessibilityService", ignoreCase = true))
        }
    }

    fun hideOverlayForSettings() {
        PhoneUseAccessibilityService.instance?.overlay?.hide()
    }

    fun buildAccessibilitySettingsIntent(context: Context): Intent {
        val componentKey = ComponentName(context, PhoneUseAccessibilityService::class.java).flattenToString()
        val args = Bundle().apply {
            putString(EXTRA_FRAGMENT_ARG_KEY, componentKey)
        }
        return Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            putExtra(EXTRA_FRAGMENT_ARG_KEY, componentKey)
            putExtra(EXTRA_SHOW_FRAGMENT_ARGS, args)
        }
    }

    fun openAccessibilitySettings(context: Context) {
        if (!isAccessibilityEnabled(context)) {
            hideOverlayForSettings()
        }
        val ok = runCatching {
            context.startActivity(buildAccessibilitySettingsIntent(context))
            true
        }.getOrDefault(false)
        if (!ok) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                )
            }
        }
    }

    fun openAppInfoSettings(context: Context) {
        if (!isAccessibilityEnabled(context)) {
            hideOverlayForSettings()
        }
        runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            )
        }
    }
}
