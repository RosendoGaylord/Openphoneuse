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
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.Locale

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
 * - Borderless seamless presentation in both compact Home orb and expanded full-width voice stage.
 * - Live CORE CONTROLS customization synced from Settings -> Display via `window.AETHER_BRIDGE.applyConfig`.
 * - Strictly blocks external network requests (local assets only).
 * - Auto-pauses WebGL rendering on `ON_PAUSE` and destroys the WebView cleanly on dispose.
 */
@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
fun AetherOrbView(
    model: AetherModel,
    orbState: String,
    rms: Float,
    config: AetherCoreConfig = AetherCoreConfig(model = model.id, spectralPreset = model.defaultPreset),
    bgHex: String = "050912",
    compact: Boolean = true,
    expanded: Boolean = false,
    blurDp: Float = 0f,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var pageReady by remember { mutableStateOf(false) }
    var lastPushMs by remember { mutableLongStateOf(0L) }
    var lastModeSent by remember { mutableStateOf("") }

    val cleanBgHex = remember(bgHex) { bgHex.removePrefix("#").take(6).ifBlank { "050912" } }
    // Keep URL stable across smooth Home idle <-> expanded morphing so WebGL2 NEVER reloads!
    val targetUrl = remember(model, compact) {
        val sp = String.format(Locale.US, "%.2f", config.rotationSpeed)
        val bl = String.format(Locale.US, "%.2f", config.bloomIntensity)
        val pt = String.format(Locale.US, "%.2f", config.particleIntensity)
        val se = String.format(Locale.US, "%.2f", config.micSensitivity)
        "${model.assetPath}?embed=1&compact=${if (compact) 1 else 0}&expanded=0" +
            "&bg=$cleanBgHex&preset=${config.spectralPreset}&speed=$sp&bloom=$bl&intensity=$pt&sensitivity=$se"
    }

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

    // Live-apply Core Controls & theme background without reloading WebGL!
    LaunchedEffect(pageReady, config, cleanBgHex) {
        val wv = webViewRef ?: return@LaunchedEffect
        if (!pageReady) return@LaunchedEffect
        val js = String.format(
            Locale.US,
            "window.AETHER_BRIDGE&&window.AETHER_BRIDGE.applyConfig({speed:%.2f,bloom:%.2f,intensity:%.2f,sensitivity:%.2f,preset:%d,bg:'%s'});",
            config.rotationSpeed,
            config.bloomIntensity,
            config.particleIntensity,
            config.micSensitivity,
            config.spectralPreset,
            cleanBgHex,
        )
        wv.evaluateJavascript(js, null)
        wv.setBackgroundColor(AndroidColor.parseColor("#$cleanBgHex"))
    }

    // Push voice state & RMS into WebGL2 core (throttled ~18 Hz for silky motion).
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

    // Compact idle orb uses a clean borderless circle; expanded active voice stage is pure edge-to-edge!
    val shape = if (compact && !expanded) CircleShape else RectangleShape
    val bgColor = remember(cleanBgHex) { Color(AndroidColor.parseColor("#$cleanBgHex")) }

    Box(
        modifier = modifier
            .then(if (blurDp > 0.5f) Modifier.blur(blurDp.dp) else Modifier)
            .clip(shape)
            .background(bgColor),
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

        if (compact && !expanded) {
            // Smooth radial feather vignette so the energy core dissolves seamlessly into the screen background.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.radialGradient(
                            0.0f to Color.Transparent,
                            0.46f to Color.Transparent,
                            0.74f to bgColor.copy(alpha = 0.52f),
                            0.92f to bgColor.copy(alpha = 0.92f),
                            1.0f to bgColor,
                        ),
                    ),
            )
        } else if (expanded) {
            // Subtle vertical feather top/bottom so the large active core melts into the stage background.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to bgColor,
                            0.12f to Color.Transparent,
                            0.88f to Color.Transparent,
                            1.0f to bgColor,
                        ),
                    ),
            )
        }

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
