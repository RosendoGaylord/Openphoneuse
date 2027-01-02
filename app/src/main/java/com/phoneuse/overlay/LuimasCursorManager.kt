package com.phoneuse.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import com.phoneuse.livevoice.LiveVoicePrefs
import com.phoneuse.service.PhoneUseAccessibilityService

/**
 * Manages the system-wide AI Mouse Pointer ([LuimasCursorView]) and Numbered Badges / Highlight
 * overlay ([NumberBadgesView]) on `TYPE_ACCESSIBILITY_OVERLAY` (zero `SYSTEM_ALERT_WINDOW` or root).
 */
object LuimasCursorManager {
    private const val TAG = "LuimasCursorManager"
    private val main = Handler(Looper.getMainLooper())
    private var cursorView: LuimasCursorView? = null
    private var badgesView: NumberBadgesView? = null
    private var wm: WindowManager? = null
    @Volatile
    private var enabledCache: Boolean = true
    private val autoClearBadges = Runnable { badgesView?.clearAll() }

    fun setEnabled(context: Context, enabled: Boolean) {
        enabledCache = enabled
        LiveVoicePrefs(context).showAiMouseCursor = enabled
        if (!enabled) hideNow()
    }

    fun isEnabled(context: Context? = null): Boolean {
        if (context != null) enabledCache = LiveVoicePrefs(context).showAiMouseCursor
        return enabledCache
    }

    fun attach(svc: PhoneUseAccessibilityService) {
        enabledCache = LiveVoicePrefs(svc).showAiMouseCursor
        main.post {
            if (cursorView?.isAttachedToWindow == true) return@post
            detachInternal()
            runCatching {
                val windowManager = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                }
                val bView = NumberBadgesView(svc).apply { visibility = android.view.View.GONE }
                val cView = LuimasCursorView(svc)
                windowManager.addView(bView, params)
                windowManager.addView(cView, params)
                badgesView = bView
                cursorView = cView
                wm = windowManager
            }.onFailure { e ->
                Log.e(TAG, "Failed to attach AI cursor overlay: ${e.message}", e)
            }
        }
    }

    fun detach() {
        main.post { detachInternal() }
    }

    private fun detachInternal() {
        main.removeCallbacks(autoClearBadges)
        val manager = wm
        val c = cursorView
        val b = badgesView
        cursorView = null
        badgesView = null
        wm = null
        if (c != null) runCatching { manager?.removeViewImmediate(c) }
        if (b != null) runCatching { manager?.removeViewImmediate(b) }
    }

    fun moveAndPress(x: Float, y: Float, label: String = "", longPress: Boolean = false) {
        if (!enabledCache) return
        val svc = PhoneUseAccessibilityService.instance ?: return
        main.post {
            if (cursorView?.isAttachedToWindow != true) attach(svc)
            cursorView?.point(x, y, press = true, travelMs = 95L, label = label, longPress = longPress)
        }
    }

    fun moveOnly(x: Float, y: Float, label: String = "") {
        if (!enabledCache) return
        val svc = PhoneUseAccessibilityService.instance ?: return
        main.post {
            if (cursorView?.isAttachedToWindow != true) attach(svc)
            cursorView?.point(x, y, press = false, travelMs = 110L, label = label)
        }
    }

    fun showSwipe(x1: Float, y1: Float, x2: Float, y2: Float, label: String = "") {
        if (!enabledCache) return
        val svc = PhoneUseAccessibilityService.instance ?: return
        main.post {
            if (cursorView?.isAttachedToWindow != true) attach(svc)
            cursorView?.point(x1, y1, press = true, travelMs = 55L, label = label)
            main.postDelayed({ cursorView?.point(x2, y2, press = false, travelMs = 130L, label = label) }, 90L)
        }
    }

    fun showBadges(items: List<NumberBadgeItem>, autoClearMs: Long = 30_000L) {
        val svc = PhoneUseAccessibilityService.instance ?: return
        main.post {
            if (badgesView?.isAttachedToWindow != true) attach(svc)
            main.removeCallbacks(autoClearBadges)
            badgesView?.setBadges(items)
            if (items.isNotEmpty() && autoClearMs > 0) {
                main.postDelayed(autoClearBadges, autoClearMs)
            }
        }
    }

    fun showHighlight(left: Float, top: Float, right: Float, bottom: Float, label: String = "", autoClearMs: Long = 10_000L) {
        val svc = PhoneUseAccessibilityService.instance ?: return
        main.post {
            if (badgesView?.isAttachedToWindow != true) attach(svc)
            main.removeCallbacks(autoClearBadges)
            badgesView?.setHighlight(left, top, right, bottom, label)
            if (autoClearMs > 0) main.postDelayed(autoClearBadges, autoClearMs)
        }
    }

    fun clearBadges() {
        main.post {
            main.removeCallbacks(autoClearBadges)
            badgesView?.clearAll()
        }
    }

    fun hideNow() {
        main.post {
            main.removeCallbacks(autoClearBadges)
            cursorView?.hideNow()
            badgesView?.clearAll()
        }
    }
}
