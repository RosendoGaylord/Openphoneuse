package com.phoneuse.livevoice

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

enum class AetherModel(val id: String, val assetPath: String, val label: String, val defaultPreset: Int) {
    PRISM("prism", "file:///android_asset/aether/prism.html", "Aether Prism", 1),
    EMBER("ember", "file:///android_asset/aether/ember.html", "Aether Ember", 0),
    ;

    companion object {
        fun fromId(raw: String?): AetherModel = when (raw?.trim()?.lowercase()) {
            "ember", "aether_ember" -> EMBER
            else -> PRISM
        }
    }
}

/**
 * Sandboxed, offline-only hardware-accelerated WebGL2 renderer for the user's custom
 * Three.js **Aether Prism** and **Aether Ember** energy core models.
 *
 * - Strictly blocks network requests (local assets only).
 * - Syncs Android voice state (`idle` / `connecting` / `listening` / `thinking` / `speaking`)
 *   and live RMS audio levels into `window.AETHER_BRIDGE.setState(...)`.
 * - In `compact = true` mode (Home Screen `Start voice`), disables WebView touch capture and
 *   places a Compose click layer on top so 1-tap `Start voice` is always instant.
 * - In `compact = false` mode (`GeminiLiveScreen`), enables full orbit drag, pinch zoom, and
 *   double-tap energy surge!
 * - Auto-pauses WebGL rendering on `ON_PAUSE` and destroys the WebView cleanly on dispose.
 */
@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
fun AetherOrbView(
    model: AetherModel,
    orbState: String,
    rms: Float,
    bgHex: String = "0b0e19",
    compact: Boolean = true,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var pageReady by remember { mutableStateOf(false) }
    var lastPushMs by remember { mutableLongStateOf(0L) }
    var lastModeSent by remember { mutableStateOf("") }

    val cleanBgHex = remember(bgHex) { bgHex.removePrefix("#").take(6).ifBlank { "0b0e19" } }
    val targetUrl = remember(model, compact, cleanBgHex) {
        "${model.assetPath}?embed=1&compact=${if (compact) 1 else 0}&bg=$cleanBgHex&preset=${model.defaultPreset}"
    }

    val rimColor = remember(orbState, model) {
        when (orbState.lowercase()) {
            "speaking" -> if (model == AetherModel.EMBER) Color(0xFFFFB454) else Color(0xFF39E8FF)
            "thinking", "connecting", "reconnecting" -> Color(0xFFFF9E64)
            "listening" -> Color(0xFF28E0F0)
            else -> if (model == AetherModel.EMBER) Color(0x66FF9F38) else Color(0x551BD8EF)
        }
    }

    // Lifecycle pause / resume to avoid wasting GPU/battery when backgrounded.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            val wv = webViewRef ?: return@LifecycleEventObserver
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    wv.evaluateJavascript("window.AETHER_BRIDGE&&window.AETHER_BRIDGE.setPaused(true);", null)
                    wv.onPause()
                }
                Lifecycle.Event.ON_RESUME -> {
                    wv.onResume()
                    wv.evaluateJavascript("window.AETHER_BRIDGE&&window.AETHER_BRIDGE.setPaused(false);", null)
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            webViewRef?.apply {
                stopLoading()
                destroy()
            }
            webViewRef = null
        }
    }

    // Push voice state & RMS into WebGL2 core (throttled ~20 Hz so animation stays silky).
    LaunchedEffect(pageReady, orbState, rms, model) {
        val wv = webViewRef ?: return@LaunchedEffect
        if (!pageReady) return@LaunchedEffect
        val mode = orbState.trim().lowercase().ifBlank { "idle" }
        val now = SystemClock.uptimeMillis()
        if (mode == lastModeSent && (now - lastPushMs) < 55L) return@LaunchedEffect
        lastPushMs = now
        lastModeSent = mode
        val safeRms = rms.coerceIn(0f, 1f)
        wv.evaluateJavascript(
            "window.AETHER_BRIDGE&&window.AETHER_BRIDGE.setState('$mode',$safeRms);",
            null,
        )
    }

    val shape = if (compact) CircleShape else androidx.compose.foundation.shape.RoundedCornerShape(18.dp)

    Box(
        modifier = modifier
            .clip(shape)
            .background(Color(android.graphics.Color.parseColor("#$cleanBgHex")))
            .border(
                width = if (compact) 1.dp else 0.dp,
                brush = Brush.radialGradient(listOf(rimColor.copy(alpha = 0.72f), rimColor.copy(alpha = 0.14f))),
                shape = shape,
            ),
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    setBackgroundColor(AndroidColor.parseColor("#$cleanBgHex"))
                    setLayerType(View.LAYER_TYPE_HARDWARE, null)
                    isVerticalScrollBarEnabled = false
                    isHorizontalScrollBarEnabled = false
                    overScrollMode = View.OVER_SCROLL_NEVER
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
                    if (compact) {
                        isClickable = false
                        isFocusable = false
                        setOnTouchListener { _, _: MotionEvent -> false }
                    }
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                            val url = request?.url?.toString().orEmpty()
                            return !url.startsWith("file:///android_asset/aether/")
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            pageReady = true
                            lastModeSent = ""
                        }
                    }
                    tag = targetUrl
                    loadUrl(targetUrl)
                    webViewRef = this
                }
            },
            update = { wv ->
                if (wv.tag != targetUrl) {
                    wv.tag = targetUrl
                    pageReady = false
                    lastModeSent = ""
                    wv.loadUrl(targetUrl)
                }
            },
        )

        if (compact && onClick != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onClick,
                    ),
            )
        }
    }
}
