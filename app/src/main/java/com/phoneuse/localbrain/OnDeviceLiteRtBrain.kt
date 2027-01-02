package com.phoneuse.localbrain

import android.content.Context
import android.os.Looper
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.LogSeverity
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * In-process On-Device AI engine backed by Google AI Edge LiteRT-LM (`0.19.0`).
 *
 * Uses JNI-safe conversation locking (`convLock`), worker drain before close, dynamic W^X
 * read-only loading of `liblitertlm_jni.so`, GPU→CPU fallback, and 10-minute idle unload.
 */
object OnDeviceLiteRtBrain {
    private const val TAG = "OnDeviceLiteRtBrain"
    private const val IDLE_UNLOAD_MS = 10 * 60_000L

    data class EngineState(
        val loadedModel: String? = null,
        val activeBackend: String? = null,
        val loading: String? = null,
        val error: String? = null,
        val lastTtftMs: Long = 0L,
        val lastTotalMs: Long = 0L,
        val loadMs: Long = 0L,
    )

    private val _state = MutableStateFlow(EngineState())
    val state: StateFlow<EngineState> = _state.asStateFlow()

    private class LoadedHandle(
        val engine: Engine,
        val modelId: String,
        val backendUsed: String,
        val spec: LocalModelSpec,
    )

    private val lock = ReentrantLock()
    private val convLock = Any()
    private val closedConversations = Collections.newSetFromMap(WeakHashMap<Conversation, Boolean>())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var runtimeLoaded = false
    @Volatile private var loaded: LoadedHandle? = null
    @Volatile private var activeConv: Conversation? = null
    @Volatile private var activeCancel: AtomicBoolean? = null
    private var idleJob: Job? = null

    private fun loadRuntimeIfNeeded(runtimeFile: File) {
        if (runtimeLoaded) return
        check(!Looper.getMainLooper().isCurrentThread) { "LiteRT-LM runtime must load on a worker thread." }
        val abi = requireNotNull(LocalModelManager.supportedAbi()) { "Unsupported ABI for LiteRT-LM." }
        check(Files.isRegularFile(runtimeFile.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Runtime file missing." }
        check(RuntimeIntegrity.verify(runtimeFile, abi)) { "Runtime SHA-256 verification failed." }
        runtimeFile.setReadOnly()
        System.load(runtimeFile.absolutePath)
        runCatching { Engine.setNativeMinLogSeverity(LogSeverity.ERROR) }
        runtimeLoaded = true
    }

    fun loadModel(context: Context, modelId: String, preferGpu: Boolean = true): Result<String> {
        return lock.withLock {
            loaded?.takeIf { it.modelId == modelId }?.let { return Result.success(it.backendUsed) }
            val ready = LocalModelManager.readiness(context, modelId)
            if (ready !is OnDeviceReadiness.Ready) {
                return Result.failure(IllegalStateException("Model or LiteRT-LM runtime is not downloaded yet."))
            }
            val start = System.currentTimeMillis()
            _state.value = EngineState(loading = ready.spec.displayName)
            unloadLocked()
            runCatching {
                loadRuntimeIfNeeded(ready.runtimeFile)
                val cacheDir = File(context.cacheDir, "litert_cache").apply { mkdirs() }.absolutePath
                val backends = if (preferGpu) listOf("GPU" to Backend.GPU(), "CPU" to Backend.CPU())
                else listOf("CPU" to Backend.CPU())

                var lastErr: Throwable? = null
                for ((name, backend) in backends) {
                    try {
                        val cfg = EngineConfig(
                            modelPath = ready.modelFile.absolutePath,
                            backend = backend,
                            visionBackend = null,
                            maxNumTokens = ready.spec.maxContext,
                            cacheDir = cacheDir,
                        )
                        val engine = Engine(cfg)
                        engine.initialize()
                        val elapsed = System.currentTimeMillis() - start
                        loaded = LoadedHandle(engine, ready.spec.id, name, ready.spec)
                        _state.value = EngineState(
                            loadedModel = ready.spec.id,
                            activeBackend = name,
                            loadMs = elapsed,
                        )
                        scheduleIdleUnload()
                        return@runCatching name
                    } catch (e: Throwable) {
                        lastErr = e
                        Log.w(TAG, "LiteRT-LM backend $name failed: ${e.message}")
                    }
                }
                throw lastErr ?: IllegalStateException("No LiteRT-LM backend succeeded.")
            }.onFailure { e ->
                _state.value = EngineState(error = e.message ?: "Model load failed.")
            }
        }
    }

    fun generate(
        prompt: String,
        systemInstruction: String = "You are Luimas, a concise, helpful offline Android assistant.",
        onToken: (String) -> Unit = {},
    ): Result<String> {
        val handle = lock.withLock { loaded }
            ?: return Result.failure(IllegalStateException("No on-device model loaded."))
        val cancelled = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        val out = StringBuilder()
        var failure: Throwable? = null
        val t0 = System.currentTimeMillis()
        var firstTokenAt = 0L

        val cfg = ConversationConfig(
            systemInstruction = systemInstruction.takeIf { it.isNotBlank() }?.let { Contents.of(it) },
            samplerConfig = SamplerConfig(
                topK = handle.spec.topK,
                topP = handle.spec.topP,
                temperature = handle.spec.temperature,
            ),
        )
        val conv = handle.engine.createConversation(cfg)
        synchronized(convLock) {
            activeConv = conv
            activeCancel = cancelled
        }
        return try {
            conv.sendMessageAsync(
                Message.user(prompt),
                object : MessageCallback {
                    override fun onMessage(message: Message) {
                        if (cancelled.get()) return
                        val chunk = message.toString()
                        if (chunk.isNotEmpty()) {
                            if (firstTokenAt == 0L) firstTokenAt = System.currentTimeMillis()
                            out.append(chunk)
                            onToken(chunk)
                        }
                    }

                    override fun onDone() {
                        latch.countDown()
                    }

                    override fun onError(throwable: Throwable) {
                        failure = throwable
                        latch.countDown()
                    }
                },
            )
            latch.await(90, TimeUnit.SECONDS)
            val total = System.currentTimeMillis() - t0
            val ttft = if (firstTokenAt > 0L) firstTokenAt - t0 else total
            _state.value = _state.value.copy(lastTtftMs = ttft, lastTotalMs = total)
            scheduleIdleUnload()
            failure?.let { Result.failure(it) } ?: Result.success(out.toString().trim())
        } finally {
            synchronized(convLock) {
                if (activeConv === conv) {
                    activeConv = null
                    activeCancel = null
                }
                if (closedConversations.add(conv)) {
                    runCatching { conv.close() }
                }
            }
        }
    }

    fun cancelActiveGeneration() {
        synchronized(convLock) {
            activeCancel?.set(true)
            activeConv?.let { conv ->
                if (conv !in closedConversations) runCatching { conv.cancelProcess() }
            }
        }
    }

    fun unload() {
        lock.withLock { unloadLocked() }
    }

    private fun unloadLocked() {
        idleJob?.cancel()
        idleJob = null
        cancelActiveGeneration()
        val prev = loaded ?: return
        loaded = null
        runCatching { prev.engine.close() }
        _state.value = EngineState()
    }

    private fun scheduleIdleUnload() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(IDLE_UNLOAD_MS)
            unload()
        }
    }
}
