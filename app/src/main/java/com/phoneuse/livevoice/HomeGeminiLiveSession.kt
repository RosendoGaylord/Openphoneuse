package com.phoneuse.livevoice

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Process-scoped holder for the 1-tap in-place Home Screen **Gemini Live (`gemini-3.8-live`)**
 * call so tapping `Start voice` starts listening right on the Home Screen (no separate screen,
 * no second `Start Live Call` tap) and survives switching to Settings or another screen.
 */
object HomeGeminiLiveSession {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(GeminiLiveUiState())
    val state: StateFlow<GeminiLiveUiState> = _state.asStateFlow()

    @Volatile private var engine: GeminiLiveDuplexEngine? = null
    private var collector: Job? = null

    fun isActiveState(s: GeminiLiveUiState): Boolean =
        s.connectionState in setOf(
            LiveConnectionState.CONNECTING,
            LiveConnectionState.CONNECTED,
            LiveConnectionState.RECONNECTING,
        )

    val isActive: Boolean
        get() = isActiveState(_state.value)

    fun start(context: Context, geminiKeyOverride: String? = null) {
        val app = context.applicationContext
        val eng = engine ?: GeminiLiveDuplexEngine(app).also { created ->
            engine = created
            collector?.cancel()
            collector = scope.launch {
                created.state.collect { _state.value = it }
            }
        }
        eng.start(geminiKeyOverride)
    }

    fun stop() {
        engine?.stop()
    }

    fun setMuted(muted: Boolean) {
        engine?.setMuted(muted)
    }

    fun interruptPlayback() {
        engine?.interruptPlayback()
    }

    fun sendText(text: String): Boolean {
        val eng = engine ?: return false
        if (!isActive) return false
        eng.sendTextMessage(text)
        return true
    }
}
