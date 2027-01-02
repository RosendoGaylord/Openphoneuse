package com.phoneuse.livevoice

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class LiveConnectionState(val label: String) {
    IDLE("Ready"),
    CONNECTING("Connecting…"),
    CONNECTED("Live"),
    RECONNECTING("Reconnecting…"),
    ERROR("Error"),
}

data class GeminiLiveUiState(
    val connectionState: LiveConnectionState = LiveConnectionState.IDLE,
    val orbState: LiveOrbState = LiveOrbState.IDLE,
    val activeModel: String = "",
    val activeVoiceLabel: String = "",
    val muted: Boolean = false,
    val userTranscript: String = "",
    val assistantTranscript: String = "",
    val micRms: Float = 0f,
    val speakerRms: Float = 0f,
    val lastError: String = "",
    val reconnectCount: Int = 0,
    val turnsCompleted: Int = 0,
)

/**
 * Self-contained full-duplex Gemini Live WebSocket engine (`16 kHz` PCM16 uplink, `24 kHz` PCM16
 * downlink) with hardware AEC/NS, adaptive barge-in, optional Cartesia Sonic 3.6 TTS streaming,
 * session resumption, `goAway` reconnect, and `16s` turn-stall watchdog.
 *
 * Kept strictly separate from Luimas's turn-based `LiveVoiceService`, `AgentLoop`, and
 * `com.phoneuse.bridge`. Phase C/D tools attach cleanly via [onToolCall].
 */
class GeminiLiveDuplexEngine(
    context: Context,
    private val prefs: LiveVoicePrefs = LiveVoicePrefs(context),
    private val onToolCall: (suspend (name: String, args: JsonObject) -> JsonObject)? = null,
) {
    companion object {
        const val MIC_SAMPLE_RATE = 16_000
        const val SPEAKER_SAMPLE_RATE = 24_000
        const val MIC_CHUNK_BYTES = 640 // 20ms @ 16kHz PCM16 mono

        private const val TAG = "GeminiLiveDuplex"
        private const val WS_BASE = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private const val PING_INTERVAL_MS = 7_500L
        private const val TURN_STALL_TIMEOUT_MS = 16_000L
        private const val HEARTBEAT_TIMEOUT_MS = 15_000L
        private const val MAX_NATIVE_BUFFER_BYTES = 2 * 1024 * 1024 // ~43s @ 24kHz PCM16 mono
        private const val MAX_RECONNECT_ATTEMPTS = 24
        private val FALLBACK_MODELS = listOf(
            "gemini-2.5-flash-native-audio-preview-12-2025",
            "gemini-3.1-flash-live-preview",
            "gemini-3.8-live",
        )
    }

    private val appCtx = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true }
    private val loudAudio = JarvisLoudAudioEngine(appCtx)
    private val replyGate = LiveReplyGate()
    private val voiceOwner = Any()

    private val _state = MutableStateFlow(GeminiLiveUiState())
    val state: StateFlow<GeminiLiveUiState> = _state.asStateFlow()

    @Volatile private var scope: CoroutineScope? = null
    @Volatile private var ws: LightweightTlsWebSocket? = null
    @Volatile private var pingJob: Job? = null
    @Volatile private var setupComplete = false
    @Volatile private var stopRequested = true
    @Volatile private var resumeHandle: String? = null
    @Volatile private var awaitingReplySinceMs = 0L
    @Volatile private var lastServerFrameAtMs = 0L
    @Volatile private var candidateModels: List<String> = emptyList()
    @Volatile private var modelIndex = 0
    @Volatile private var activeCartesiaSession: CartesiaWebSocketPool.TurnSession? = null
    private val cartesiaCancelFlag = AtomicBoolean(false)
    private val deepgramCancelFlag = AtomicBoolean(false)
    private val deepgramTurnText = StringBuilder()
    private val nativePcmLock = Any()
    private val pendingNativePcm = ArrayList<ByteArray>()
    private var pendingNativePcmBytes = 0
    @Volatile private var turnRoutedToNative = false
    @Volatile private var sawModelTextThisTurn = false
    private val userTranscriptBuf = StringBuilder()
    private val assistantTranscriptBuf = StringBuilder()
    private val lastPingAtMs = AtomicLong(0L)

    fun start(geminiKeyOverride: String? = null) {
        val apiKey = geminiKeyOverride?.trim()?.takeIf { it.isNotEmpty() } ?: prefs.geminiApiKey.trim()
        if (apiKey.isEmpty()) {
            _state.value = _state.value.copy(
                connectionState = LiveConnectionState.ERROR,
                lastError = "Add a Gemini API key in Settings → Gemini first.",
            )
            return
        }
        stop()
        stopRequested = false
        resumeHandle = null
        modelIndex = 0
        userTranscriptBuf.clear()
        assistantTranscriptBuf.clear()
        deepgramTurnText.clear()
        resetPendingNativePcm()
        sawModelTextThisTurn = false
        cloudVoices.claim(voiceOwner)
        LaunchAudioProtection.arm()
        replyGate.reset()

        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        _state.value = GeminiLiveUiState(connectionState = LiveConnectionState.CONNECTING)

        loudAudio.startAudioPipeline(
            onBase64MicFrame = { b64 -> sendRealtimeAudio(b64) },
            onLocalBargeInDetected = { handleLocalBargeIn() },
            onMicRms = { rms -> _state.value = _state.value.copy(micRms = rms) },
            onSpeakerRms = { rms ->
                val boosted = (rms * 1.75f).coerceIn(0f, 1f)
                val cur = _state.value
                _state.value = cur.copy(
                    speakerRms = boosted,
                    orbState = if (boosted > 0.03f) LiveOrbState.SPEAKING else cur.orbState,
                )
            },
            onAudioStreamEnd = { sendAudioStreamEnd() },
            onPlaybackDrained = {
                if (_state.value.orbState == LiveOrbState.SPEAKING) {
                    _state.value = _state.value.copy(orbState = LiveOrbState.LISTENING, speakerRms = 0f)
                }
            },
        )

        if (prefs.voiceMode == LiveVoiceMode.GEMINI_TEXT_WITH_CARTESIA && prefs.cartesiaApiKey.isNotBlank()) {
            s.launch { runCatching { CartesiaWebSocketPool.prewarm(prefs.cartesiaApiKey) } }
        }

        s.launch {
            candidateModels = resolveModels(apiKey)
            connectLoop(apiKey, attempt = 0)
        }
    }

    fun setMuted(muted: Boolean) {
        loudAudio.setMuted(muted)
        _state.value = _state.value.copy(muted = muted)
    }

    fun interruptPlayback() {
        handleLocalBargeIn()
    }

    fun sendTextMessage(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val socket = ws ?: return
        if (!setupComplete) return
        val payload = buildJsonObject {
            put(
                "clientContent",
                buildJsonObject {
                    put(
                        "turns",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("role", "user")
                                    put("parts", buildJsonArray { add(buildJsonObject { put("text", clean) }) })
                                },
                            )
                        },
                    )
                    put("turnComplete", true)
                },
            )
        }
        awaitingReplySinceMs = SystemClock.elapsedRealtime()
        userTranscriptBuf.clear()
        assistantTranscriptBuf.clear()
        deepgramTurnText.clear()
        resetPendingNativePcm()
        sawModelTextThisTurn = false
        _state.value = _state.value.copy(
            userTranscript = clean,
            assistantTranscript = "",
            orbState = LiveOrbState.THINKING,
        )
        // Dispatch socket write off the Main thread (prevents silent NetworkOnMainThreadException).
        val s = scope
        if (s != null) {
            s.launch { socket.sendText(payload.toString()) }
        } else {
            Log.w(TAG, "sendTextMessage ignored: engine scope inactive")
        }
    }

    fun stop() {
        stopRequested = true
        setupComplete = false
        awaitingReplySinceMs = 0L
        pingJob?.cancel()
        pingJob = null
        cancelCartesiaTurn()
        cancelDeepgramTurn()
        runCatching { ws?.abortNow() }
        ws = null
        loudAudio.stopAll()
        replyGate.reset()
        cloudVoices.release(voiceOwner)
        scope?.cancel()
        scope = null
        _state.value = GeminiLiveUiState(connectionState = LiveConnectionState.IDLE)
    }

    fun release() {
        stop()
        loudAudio.release()
    }

    private fun resolveModels(apiKey: String): List<String> {
        val preferred = prefs.preferredModel.trim().takeIf { it.isNotEmpty() }
        val discovered = runCatching { GeminiModelDiscovery.liveModels(apiKey) }.getOrNull().orEmpty()
        return buildList {
            if (preferred != null) add(preferred)
            addAll(discovered)
            addAll(FALLBACK_MODELS)
        }.distinct()
    }

    private suspend fun connectLoop(apiKey: String, attempt: Int) {
        if (stopRequested) return
        if (attempt > MAX_RECONNECT_ATTEMPTS) {
            _state.value = _state.value.copy(
                connectionState = LiveConnectionState.ERROR,
                orbState = LiveOrbState.IDLE,
                lastError = "Reconnect limit reached.",
            )
            return
        }
        val models = candidateModels.ifEmpty { FALLBACK_MODELS }
        val model = models[modelIndex.coerceIn(0, models.lastIndex)]
        val useCartesia = prefs.voiceMode == LiveVoiceMode.GEMINI_TEXT_WITH_CARTESIA &&
            prefs.cartesiaApiKey.isNotBlank() && prefs.cartesiaVoiceId.isNotBlank()
        val useDeepgram = prefs.voiceMode == LiveVoiceMode.GEMINI_TEXT_WITH_DEEPGRAM &&
            prefs.deepgramApiKey.isNotBlank()
        val useExternalTts = useCartesia || useDeepgram

        _state.value = _state.value.copy(
            connectionState = if (attempt == 0) LiveConnectionState.CONNECTING else LiveConnectionState.RECONNECTING,
            activeModel = model,
            reconnectCount = attempt,
            lastError = "",
        )
        setupComplete = false
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val socket = LightweightTlsWebSocket(
            uri = URI("$WS_BASE?key=$encodedKey"),
            connectTimeoutMs = 6_000,
            readTimeoutMs = 30_000,
            onTextFrame = { frame -> handleServerFrame(frame, useCartesia, useDeepgram) },
            onBinaryFrame = { bytes -> handleServerFrame(bytes.toString(Charsets.UTF_8), useCartesia, useDeepgram) },
            onClosed = { reason -> onSocketClosed(apiKey, attempt, reason) },
        )
        ws = socket
        val connected = runCatching { socket.connect() }.getOrDefault(false)
        if (!connected) {
            val status = socket.handshakeStatus
            Log.w(TAG, "Connect failed model=$model http=$status")
            if (status == 404 || status == 429) {
                modelIndex = (modelIndex + 1) % models.size
            }
            val backoff = minOf(8_000L, 650L * (attempt + 1))
            delay(backoff)
            connectLoop(apiKey, attempt + 1)
            return
        }

        lastServerFrameAtMs = SystemClock.elapsedRealtime()
        sendSetupMessage(socket, model, useExternalTts)
        startPingLoop(socket, apiKey, attempt)
    }

    private fun sendSetupMessage(socket: LightweightTlsWebSocket, model: String, useExternalTts: Boolean) {
        val fullModel = if (model.startsWith("models/")) model else "models/$model"
        // Native-audio Gemini Live models (e.g. gemini-3.8-live) reject responseModalities=["TEXT"]
        // with ws_1007. Always request AUDIO + outputAudioTranscription, then discard Gemini's
        // inline PCM and feed the transcript to Deepgram/Cartesia when external TTS is active.
        val modalities = buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("AUDIO")) }
        val genConfig = buildJsonObject {
            put("responseModalities", modalities)
            if (!useExternalTts) {
                put(
                    "speechConfig",
                    buildJsonObject {
                        put(
                            "voiceConfig",
                            buildJsonObject {
                                put("prebuiltVoiceConfig", buildJsonObject { put("voiceName", prefs.geminiVoiceName) })
                            },
                        )
                    },
                )
            }
        }
        val setup = buildJsonObject {
            put("model", fullModel)
            put("generationConfig", genConfig)
            put("inputAudioTranscription", buildJsonObject {})
            put("outputAudioTranscription", buildJsonObject {})
            val sysText = prefs.systemInstruction.trim()
            if (sysText.isNotEmpty()) {
                put(
                    "systemInstruction",
                    buildJsonObject {
                        put("parts", buildJsonArray { add(buildJsonObject { put("text", sysText) }) })
                    },
                )
            }
            if (prefs.phoneToolsEnabled) {
                put(
                    "tools",
                    buildJsonArray {
                        add(buildJsonObject { put("functionDeclarations", LivePhoneTools.declarationsJson()) })
                    },
                )
            }
            resumeHandle?.takeIf { it.isNotBlank() }?.let { handle ->
                put("sessionResumption", buildJsonObject { put("handle", handle) })
            } ?: put("sessionResumption", buildJsonObject {})
        }
        socket.sendText(buildJsonObject { put("setup", setup) }.toString())
    }

    private fun startPingLoop(socket: LightweightTlsWebSocket, apiKey: String, attempt: Int) {
        pingJob?.cancel()
        pingJob = scope?.launch {
            while (isActive && !stopRequested && ws === socket && socket.isOpen()) {
                delay(PING_INTERVAL_MS)
                val now = SystemClock.elapsedRealtime()
                val waitingSince = awaitingReplySinceMs
                val idleMs = now - lastServerFrameAtMs
                if (waitingSince > 0L && now - waitingSince > TURN_STALL_TIMEOUT_MS && idleMs > HEARTBEAT_TIMEOUT_MS - 1_000L) {
                    Log.w(TAG, "Turn stall detected (${now - waitingSince}ms); reconnecting")
                    awaitingReplySinceMs = 0L
                    socket.abortNow()
                    return@launch
                }
                if (idleMs > HEARTBEAT_TIMEOUT_MS) {
                    lastPingAtMs.set(now)
                    if (!socket.sendPing()) {
                        socket.abortNow()
                        return@launch
                    }
                }
            }
        }
    }

    private fun onSocketClosed(apiKey: String, attempt: Int, reason: String) {
        if (stopRequested) return
        Log.i(TAG, "Socket closed: $reason")
        setupComplete = false
        scope?.launch {
            delay(minOf(6_000L, 600L * (attempt + 1)))
            if (!stopRequested) connectLoop(apiKey, attempt + 1)
        }
    }

    private fun handleServerFrame(raw: String, useCartesia: Boolean, useDeepgram: Boolean) {
        lastServerFrameAtMs = SystemClock.elapsedRealtime()
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return

        if (root.containsKey("setupComplete")) {
            setupComplete = true
            _state.value = _state.value.copy(
                connectionState = LiveConnectionState.CONNECTED,
                orbState = LiveOrbState.LISTENING,
                lastError = "",
            )
            return
        }

        root["sessionResumptionUpdate"]?.jsonObject?.let { upd ->
            val resumable = upd["resumable"]?.jsonPrimitive?.booleanOrNull == true
            val handle = upd["newHandle"]?.jsonPrimitive?.contentOrNull
            if (resumable && !handle.isNullOrBlank()) resumeHandle = handle
        }

        if (root.containsKey("goAway")) {
            Log.i(TAG, "Received goAway; reconnecting gracefully")
            ws?.abortNow()
            return
        }

        root["toolCall"]?.jsonObject?.let { tc ->
            val calls = tc["functionCalls"]?.jsonArray ?: return@let
            handleToolCalls(calls)
            return
        }

        val serverContent = root["serverContent"]?.jsonObject ?: return
        val now = SystemClock.elapsedRealtime()

        if (serverContent["interrupted"]?.jsonPrimitive?.booleanOrNull == true) {
            handleLocalBargeIn()
            return
        }

        serverContent["inputTranscription"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull?.let { txt ->
            if (txt.isNotEmpty()) {
                if (SpeechSilence.matches(txt)) {
                    handleLocalBargeIn()
                    return
                }
                userTranscriptBuf.append(txt)
                awaitingReplySinceMs = now
                _state.value = _state.value.copy(
                    userTranscript = userTranscriptBuf.toString().trim(),
                    orbState = LiveOrbState.THINKING,
                )
            }
        }

        val useExternalTts = useCartesia || useDeepgram
        serverContent["outputTranscription"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull?.let { txt ->
            if (txt.isNotEmpty() && !replyGate.discard(now)) {
                awaitingReplySinceMs = 0L
                assistantTranscriptBuf.append(txt)
                _state.value = _state.value.copy(assistantTranscript = assistantTranscriptBuf.toString().trim())
                if (useExternalTts && !sawModelTextThisTurn) {
                    if (useDeepgram) handleDeepgramTextChunk(txt)
                    else if (useCartesia) feedCartesiaChunk(txt)
                }
            }
        }

        val parts = serverContent["modelTurn"]?.jsonObject?.get("parts")?.jsonArray
        if (parts != null && replyGate.acceptOutput(now)) {
            awaitingReplySinceMs = 0L
            for (el in parts) {
                val obj = el as? JsonObject ?: continue
                obj["text"]?.jsonPrimitive?.contentOrNull?.let { txt ->
                    if (txt.isNotEmpty()) {
                        sawModelTextThisTurn = true
                        assistantTranscriptBuf.append(txt)
                        _state.value = _state.value.copy(
                            assistantTranscript = assistantTranscriptBuf.toString().trim(),
                            orbState = if (useExternalTts) LiveOrbState.SPEAKING else _state.value.orbState,
                        )
                        if (useDeepgram) handleDeepgramTextChunk(txt)
                        else if (useCartesia) feedCartesiaChunk(txt)
                    }
                }
                val inline = obj["inlineData"]?.jsonObject
                val mime = inline?.get("mimeType")?.jsonPrimitive?.contentOrNull.orEmpty()
                val b64 = inline?.get("data")?.jsonPrimitive?.contentOrNull
                if (b64 != null && mime.startsWith("audio/pcm")) {
                    val pcm = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                    if (pcm != null && pcm.isNotEmpty()) {
                        if (!useExternalTts || (useDeepgram && turnRoutedToNative)) {
                            playNativePcmChunk(pcm, if (useDeepgram) "Native (BN/HI)" else "Native")
                        } else if (useDeepgram) {
                            bufferNativePcmForTurn(pcm)
                        }
                    }
                }
            }
        }

        if (serverContent["turnComplete"]?.jsonPrimitive?.booleanOrNull == true) {
            val routedNative = turnRoutedToNative
            awaitingReplySinceMs = 0L
            sawModelTextThisTurn = false
            finishCartesiaTurn()
            if (useDeepgram && !routedNative) {
                resetPendingNativePcm()
                flushDeepgramTurn()
            } else {
                resetPendingNativePcm()
                deepgramTurnText.clear()
                loudAudio.markTurnPlaybackIdle()
            }
            userTranscriptBuf.clear()
            assistantTranscriptBuf.clear()
            // Keep SPEAKING & speakerRms alive until AudioTrack finishes playing (`onPlaybackDrained`).
            _state.value = _state.value.copy(
                turnsCompleted = _state.value.turnsCompleted + 1,
            )
        }
    }

    private fun handleToolCalls(calls: JsonArray) {
        val socket = ws ?: return
        val cb = onToolCall ?: if (prefs.phoneToolsEnabled) {
            { name, args -> LivePhoneTools.dispatch(appCtx, name, args) }
        } else {
            return
        }
        scope?.launch {
            val responses = buildJsonArray {
                for (el in calls) {
                    val obj = el as? JsonObject ?: continue
                    val id = obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val args = obj["args"]?.jsonObject ?: buildJsonObject {}
                    val result = runCatching { cb(name, args) }
                        .getOrElse { buildJsonObject { put("ok", false); put("error", it.message ?: "tool failed") } }
                    add(
                        buildJsonObject {
                            if (id.isNotEmpty()) put("id", id)
                            put("name", name)
                            put("response", buildJsonObject { put("result", result) })
                        },
                    )
                }
            }
            val msg = buildJsonObject {
                put("toolResponse", buildJsonObject { put("functionResponses", responses) })
            }
            awaitingReplySinceMs = SystemClock.elapsedRealtime()
            socket.sendText(msg.toString())
        }
    }

    private fun feedCartesiaChunk(text: String) {
        var session = activeCartesiaSession
        if (session == null) {
            val lang = UniversalLanguageRouter.detectLanguageCode(text, prefs.languageTag)
            cartesiaCancelFlag.set(false)
            session = CartesiaWebSocketPool.openTurnSession(
                apiKey = prefs.cartesiaApiKey,
                voiceId = prefs.cartesiaVoiceId,
                language = lang,
                sampleRate = SPEAKER_SAMPLE_RATE,
            ) ?: return
            activeCartesiaSession = session
            val localSession = session
            val cancelFlag = cartesiaCancelFlag
            scope?.launch {
                localSession.drainAudio(
                    cancelled = cancelFlag,
                    onPcmChunk = { pcm ->
                        if (!cancelFlag.get()) {
                            loudAudio.writePcm24k(pcm) { rms ->
                                val boosted = (rms * 1.85f).coerceIn(0f, 1f)
                                _state.value = _state.value.copy(
                                    speakerRms = boosted,
                                    orbState = if (boosted > 0.02f) LiveOrbState.SPEAKING else _state.value.orbState,
                                )
                            }
                        }
                    },
                    onError = { err -> Log.w(TAG, "Cartesia WS error: $err") },
                )
            }
        }
        session.pushChunk(text)
    }

    private fun finishCartesiaTurn() {
        val session = activeCartesiaSession ?: return
        runCatching { session.finishInputs() }
        activeCartesiaSession = null
    }

    private fun cancelCartesiaTurn() {
        cartesiaCancelFlag.set(true)
        val session = activeCartesiaSession
        activeCartesiaSession = null
        if (session != null) {
            runCatching { CartesiaWebSocketPool.cancelContext(session.contextId) }
        } else {
            runCatching { CartesiaWebSocketPool.cancelAllActiveContexts() }
        }
    }

    private fun handleDeepgramTextChunk(txt: String) {
        if (turnRoutedToNative) return
        deepgramTurnText.append(txt)
        if (DeepgramTtsClient.requiresNativeVoiceFallback(txt, prefs.deepgramModel)) {
            turnRoutedToNative = true
            deepgramTurnText.clear()
            flushPendingNativePcm()
        }
    }

    private fun bufferNativePcmForTurn(pcm: ByteArray) {
        synchronized(nativePcmLock) {
            if (pendingNativePcmBytes + pcm.size <= MAX_NATIVE_BUFFER_BYTES) {
                pendingNativePcm.add(pcm)
                pendingNativePcmBytes += pcm.size
            }
        }
    }

    private fun flushPendingNativePcm() {
        val chunks = synchronized(nativePcmLock) {
            if (pendingNativePcm.isEmpty()) emptyList()
            else pendingNativePcm.toList().also {
                pendingNativePcm.clear()
                pendingNativePcmBytes = 0
            }
        }
        chunks.forEach { playNativePcmChunk(it, "Native (BN/HI)") }
    }

    private fun resetPendingNativePcm() {
        synchronized(nativePcmLock) {
            pendingNativePcm.clear()
            pendingNativePcmBytes = 0
        }
        turnRoutedToNative = false
    }

    private fun playNativePcmChunk(pcm: ByteArray, label: String) {
        if (_state.value.orbState != LiveOrbState.SPEAKING || _state.value.activeVoiceLabel != label) {
            _state.value = _state.value.copy(orbState = LiveOrbState.SPEAKING, activeVoiceLabel = label)
        }
        loudAudio.writePcm24k(pcm) { rms ->
            _state.value = _state.value.copy(speakerRms = rms)
        }
    }

    private fun flushDeepgramTurn() {
        val text = deepgramTurnText.toString().trim()
        deepgramTurnText.clear()
        if (text.isEmpty() || prefs.deepgramApiKey.isBlank()) return
        if (DeepgramTtsClient.requiresNativeVoiceFallback(text, prefs.deepgramModel)) {
            _state.value = _state.value.copy(orbState = LiveOrbState.LISTENING, speakerRms = 0f, activeVoiceLabel = "Native (BN/HI)")
            return
        }
        deepgramCancelFlag.set(false)
        val flag = deepgramCancelFlag
        val key = prefs.deepgramApiKey
        val model = prefs.deepgramModel
        scope?.launch {
            _state.value = _state.value.copy(orbState = LiveOrbState.SPEAKING, activeVoiceLabel = "Deepgram")
            DeepgramTtsClient.streamPcmChunks(
                apiKey = key,
                text = text,
                model = model,
                sampleRate = SPEAKER_SAMPLE_RATE,
                cancelled = flag,
                onPcmChunk = { pcm ->
                    if (!flag.get()) {
                        loudAudio.writePcm24k(pcm) { rms ->
                            _state.value = _state.value.copy(speakerRms = rms)
                        }
                    }
                },
                onError = { err -> Log.w(TAG, err) },
            )
            loudAudio.markTurnPlaybackIdle()
            if (!flag.get()) {
                _state.value = _state.value.copy(orbState = LiveOrbState.LISTENING, speakerRms = 0f)
            }
        }
    }

    private fun cancelDeepgramTurn() {
        deepgramCancelFlag.set(true)
        deepgramTurnText.clear()
        resetPendingNativePcm()
        DeepgramTtsClient.abortActiveStream()
    }

    private fun handleLocalBargeIn() {
        replyGate.interrupt(SystemClock.elapsedRealtime())
        sawModelTextThisTurn = false
        cancelCartesiaTurn()
        cancelDeepgramTurn()
        loudAudio.flushSpeakerImmediately()
        awaitingReplySinceMs = 0L
        _state.value = _state.value.copy(orbState = LiveOrbState.LISTENING, speakerRms = 0f)
    }

    private fun sendRealtimeAudio(base64Pcm16k: String) {
        val socket = ws ?: return
        if (!setupComplete || stopRequested) return
        val frame = buildJsonObject {
            put(
                "realtimeInput",
                buildJsonObject {
                    put(
                        "audio",
                        buildJsonObject {
                            put("data", base64Pcm16k)
                            put("mimeType", "audio/pcm;rate=$MIC_SAMPLE_RATE")
                        },
                    )
                },
            )
        }
        socket.sendText(frame.toString())
    }

    private fun sendAudioStreamEnd() {
        val socket = ws ?: return
        if (!setupComplete || stopRequested) return
        val frame = buildJsonObject {
            put("realtimeInput", buildJsonObject { put("audioStreamEnd", true) })
        }
        socket.sendText(frame.toString())
    }
}
