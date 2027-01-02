package com.phoneuse.livevoice

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color as AndroidColor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.util.Locale

/**
 * Lightweight, sandboxed, offline-only **true-transparent WebGL2 Aether Core** host for
 * `TYPE_ACCESSIBILITY_OVERLAY` windows (floating bubble & Holo HUD crown core) where there is
 * no Compose `LifecycleOwner`.
 */
class AetherCoreOverlayWebView(
    context: Context,
    initialModel: AetherModel,
    initialConfig: AetherCoreConfig,
) {
    private var pageReady = false
    private var lastPushMs = 0L
    private var lastMode = ""
    private var currentModel: AetherModel = initialModel
    private var pendingConfig: AetherCoreConfig = initialConfig
    private var pendingMode: String = "idle"
    private var pendingRms: Float = 0f

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    val webView: WebView = WebView(context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        setBackgroundColor(AndroidColor.TRANSPARENT)
        setLayerType(View.LAYER_TYPE_HARDWARE, null)
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        isClickable = false
        isFocusable = false
        setOnTouchListener { _, _: MotionEvent -> false }
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            mediaPlaybackRequiresUserGesture = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                return !url.startsWith("file:///android_asset/aether/")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageReady = true
                lastMode = ""
                pushConfig(pendingConfig)
                pushState(pendingMode, pendingRms, force = true)
            }
        }
        loadUrl(buildUrl(initialModel, initialConfig))
    }

    fun updateModelAndConfig(model: AetherModel, config: AetherCoreConfig) {
        pendingConfig = config
        if (model != currentModel) {
            currentModel = model
            pageReady = false
            lastMode = ""
            webView.loadUrl(buildUrl(model, config))
        } else if (pageReady) {
            pushConfig(config)
        }
    }

    fun setState(mode: String, rms: Float) {
        val cleanMode = mode.trim().lowercase(Locale.US).ifBlank { "idle" }
        val safeRms = rms.coerceIn(0f, 1f)
        pendingMode = cleanMode
        pendingRms = safeRms
        if (pageReady) pushState(cleanMode, safeRms, force = false)
    }

    fun pause() {
        runCatching {
            webView.evaluateJavascript("window.AETHER_BRIDGE&&window.AETHER_BRIDGE.setPaused(true);", null)
            webView.onPause()
        }
    }

    fun resume() {
        runCatching {
            webView.onResume()
            webView.evaluateJavascript("window.AETHER_BRIDGE&&window.AETHER_BRIDGE.setPaused(false);", null)
        }
    }

    fun destroy() {
        runCatching {
            webView.stopLoading()
            webView.destroy()
        }
    }

    private fun pushConfig(cfg: AetherCoreConfig) {
        val js = String.format(
            Locale.US,
            "window.AETHER_BRIDGE&&window.AETHER_BRIDGE.applyConfig({speed:%.2f,bloom:%.2f,intensity:%.2f,sensitivity:%.2f,preset:%d,bg:'%s'});",
            cfg.rotationSpeed,
            cfg.bloomIntensity,
            cfg.particleIntensity,
            cfg.micSensitivity,
            cfg.spectralPreset,
            cfg.stageBgHex,
        )
        runCatching { webView.evaluateJavascript(js, null) }
    }

    private fun pushState(mode: String, rms: Float, force: Boolean) {
        val now = SystemClock.uptimeMillis()
        if (!force && mode == lastMode && (now - lastPushMs) < 55L) return
        lastPushMs = now
        lastMode = mode
        runCatching {
            webView.evaluateJavascript(
                "window.AETHER_BRIDGE&&window.AETHER_BRIDGE.setState('$mode',$rms);",
                null,
            )
        }
    }

    companion object {
        /** Resolves the Aether core model for floating/HUD overlays (defaults to Ember if a legacy robot pack is selected). */
        fun overlayModel(config: AetherCoreConfig, companionId: String): AetherModel = when {
            companionId == "aether_prism" -> AetherModel.PRISM
            companionId == "aether_ember" -> AetherModel.EMBER
            config.model.lowercase(Locale.US).contains("prism") && config.spectralPreset == 1 -> AetherModel.PRISM
            else -> AetherModel.EMBER
        }

        private fun buildUrl(model: AetherModel, cfg: AetherCoreConfig): String {
            val sp = String.format(Locale.US, "%.2f", cfg.rotationSpeed)
            val bl = String.format(Locale.US, "%.2f", cfg.bloomIntensity)
            val pt = String.format(Locale.US, "%.2f", cfg.particleIntensity)
            val se = String.format(Locale.US, "%.2f", cfg.micSensitivity)
            return "${model.assetPath}?embed=1&transparent=1&compact=1&expanded=0" +
                "&bg=${cfg.stageBgHex}&preset=${cfg.spectralPreset}&speed=$sp&bloom=$bl&intensity=$pt&sensitivity=$se"
        }
    }
}
