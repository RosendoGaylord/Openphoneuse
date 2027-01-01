package com.phoneuse.holo

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import com.phoneuse.knowledge.VisualBrief
import com.phoneuse.service.PhoneUseAccessibilityService

/**
 * Displays a transparent glassmorphic WebView HUD over any app using `TYPE_ACCESSIBILITY_OVERLAY`
 * (works on non-root OnePlus 12R without requiring `SYSTEM_ALERT_WINDOW`).
 */
object JarvisHoloOverlayManager {
    private val main = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var windowManager: WindowManager? = null

    val isVisible: Boolean
        get() = webView != null

    fun showLesson(lesson: VisualLesson): Boolean {
        VisualLessonState.show(lesson)
        return showHtml(HoloHudTemplate.buildLessonDocument(lesson))
    }

    fun showBrief(brief: VisualBrief): Boolean {
        val label = brief.platforms.take(2).joinToString(" · ")
        return showHtml(HoloHudTemplate.buildBriefDocument(brief.title, brief.subtitle, brief.bullets, label))
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun showHtml(html: String): Boolean {
        val svc = PhoneUseAccessibilityService.instance ?: return false
        main.post {
            runCatching {
                val wv = webView ?: createWebView(svc).also { view ->
                    val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    val density = svc.resources.displayMetrics.density
                    val params = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        (280f * density).toInt(),
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT,
                    ).apply {
                        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                        y = (48f * density).toInt()
                    }
                    wm.addView(view, params)
                    webView = view
                    windowManager = wm
                }
                wv.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
            }.onFailure { e ->
                android.util.Log.e("JarvisHoloOverlay", "Holo HUD overlay failed: ${e.message}", e)
            }
        }
        return true
    }

    fun dismiss() {
        VisualLessonState.dismiss()
        main.post {
            val view = webView ?: return@post
            val wm = windowManager
            webView = null
            windowManager = null
            runCatching { wm?.removeViewImmediate(view) }
            runCatching { view.destroy() }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context): WebView = WebView(context).apply {
        setBackgroundColor(Color.TRANSPARENT)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.cacheMode = WebSettings.LOAD_NO_CACHE
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        addJavascriptInterface(HoloJsBridge(), "HoloBridge")
    }

    private class HoloJsBridge {
        @JavascriptInterface
        fun dismiss() {
            JarvisHoloOverlayManager.dismiss()
        }

        @JavascriptInterface
        fun step(delta: Int) {
            val next = VisualLessonState.step(delta) ?: return
            showHtml(HoloHudTemplate.buildLessonDocument(next))
        }
    }
}
