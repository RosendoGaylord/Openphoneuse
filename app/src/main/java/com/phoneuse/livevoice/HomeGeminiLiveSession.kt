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

data class LiveTurn(
    val id: Long,
    val isUser: Boolean,
    val text: String,
)

/**
 * Process-scoped holder for the 1-tap in-place Home Screen **Gemini Live (`gemini-3.8-live`)**
 * call so tapping `Start voice` starts listening right on the Home Screen (no separate screen,
 * no second `Start Live Call` tap) and keeps full live transcript history for in-place `Full view`.
 */
object HomeGeminiLiveSession {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(GeminiLiveUiState())
    val state: StateFlow<GeminiLiveUiState> = _state.asStateFlow()

    private val _turns = MutableStateFlow<List<LiveTurn>>(emptyList())
    val turns: StateFlow<List<LiveTurn>> = _turns.asStateFlow()

    @Volatile private var engine: GeminiLiveDuplexEngine? = null
    private var collector: Job? = null
    private var nextId = 1L
    private var lastUser = ""
    private var lastAssistant = ""

    fun isActiveState(s: GeminiLiveUiState): Boolean =
        s.connectionState in setOf(
            LiveConnectionState.CONNECTING,
            LiveConnectionState.CONNECTED,
            LiveConnectionState.RECONNECTING,
        )

    val isActive: Boolean
        get() = isActiveState(_state.value)

    private fun recordTurns(u: String, a: String) {
        val cu = u.trim()
        val ca = a.trim()
        val current = _turns.value.toMutableList()
        var changed = false

        if (cu.isNotEmpty() && cu != lastUser) {
            if (lastUser.isNotEmpty() && cu.startsWith(lastUser) && current.lastOrNull()?.isUser == true) {
                current[current.size - 1] = current.last().copy(text = cu)
            } else {
                current.add(LiveTurn(nextId++, isUser = true, text = cu))
            }
            lastUser = cu
            changed = true
        }
        if (ca.isNotEmpty() && ca != lastAssistant) {
            if (lastAssistant.isNotEmpty() && ca.startsWith(lastAssistant) && current.lastOrNull()?.isUser == false) {
                current[current.size - 1] = current.last().copy(text = ca)
            } else {
                current.add(LiveTurn(nextId++, isUser = false, text = ca))
            }
            lastAssistant = ca
            changed = true
        }
        if (changed) {
            while (current.size > 60) current.removeAt(0)
            _turns.value = current
        }
    }

    fun start(context: Context, geminiKeyOverride: String? = null) {
        _turns.value = emptyList()
        lastUser = ""
        lastAssistant = ""
        val app = context.applicationContext
        val eng = engine ?: GeminiLiveDuplexEngine(app).also { created ->
            engine = created
            collector?.cancel()
            collector = scope.launch {
                created.state.collect { st ->
                    _state.value = st
                    recordTurns(st.userTranscript, st.assistantTranscript)
                }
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
