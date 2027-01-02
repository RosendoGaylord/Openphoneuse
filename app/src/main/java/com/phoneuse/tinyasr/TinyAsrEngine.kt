package com.phoneuse.tinyasr

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

internal object TinyAsrNative {
    val loaded: Boolean = runCatching {
        System.loadLibrary("tinyasr_jni")
        true
    }.getOrDefault(false)

    external fun nativeVersion(): Int
    external fun nativeLastError(): String
    external fun nativeLoadModel(asrPath: String, vadPath: String, paraPath: String?): Long
    external fun nativeSetThreads(handle: Long, threads: Int)
    external fun nativeFreeModel(handle: Long)
    external fun nativeSessionNew(modelHandle: Long, lang: String, beam: Int, lowCpu: Int): Long
    external fun nativeSessionPush(sessionHandle: Long, pcm: FloatArray): String
    external fun nativeSessionFinish(sessionHandle: Long): String
    external fun nativeSessionFree(sessionHandle: Long)
    external fun nativeLoadLid(lidPath: String, vadPath: String?): Long
    external fun nativeLidDetect(lidHandle: Long, pcm: FloatArray, candidates: String): String?
    external fun nativeLidFree(lidHandle: Long)
}

/**
 * Pure Kotlin parser for TinyASR JSON event arrays (`commit`, `partial`, `replace`).
 */
object TinyAsrEventParser {
    data class Parsed(
        val committedDelta: String,
        val partial: String,
        val replacement: String? = null,
    )

    fun parseEvents(rawJson: String): Parsed {
        val arr: JsonArray = runCatching { Json.parseToJsonElement(rawJson).jsonArray }.getOrNull()
            ?: return Parsed("", "", null)
        val committed = StringBuilder()
        var partial = ""
        var replacement: String? = null
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                "commit" -> {
                    val words = joinWords(obj["words"])
                    if (words.isNotBlank()) {
                        if (committed.isNotEmpty()) committed.append(' ')
                        committed.append(words)
                    }
                }
                "replace" -> {
                    val words = joinWords(obj["words"])
                    if (words.isNotBlank()) replacement = words
                }
                "partial" -> {
                    val open = joinWords(obj["open"])
                    val tail = joinWords(obj["tail"])
                    partial = listOf(open, tail).filter { it.isNotBlank() }.joinToString(" ")
                }
            }
        }
        return Parsed(committed.toString().trim(), partial.trim(), replacement)
    }

    private fun joinWords(node: kotlinx.serialization.json.JsonElement?): String {
        val arr = node as? JsonArray ?: return ""
        return arr.mapNotNull { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull?.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
    }
}

/**
 * Singleton offline **TinyASR** streaming microphone engine (16 kHz mono float PCM).
 */
object TinyAsrEngine {
    private const val SAMPLE_RATE = 16_000
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var modelHandle: Long = 0L
    @Volatile private var loadedModelFile: String? = null
    @Volatile private var lidHandle: Long = 0L
    @Volatile private var recordJob: Job? = null
    @Volatile private var activeRecord: AudioRecord? = null
    @Volatile private var stopRequested = false

    val isNativeAvailable: Boolean get() = TinyAsrNative.loaded

    fun nativeVersion(): Int = if (TinyAsrNative.loaded) runCatching { TinyAsrNative.nativeVersion() }.getOrDefault(0) else 0

    fun isReadyForAnyLanguage(context: Context): Boolean {
        if (!TinyAsrNative.loaded) return false
        if (!TinyAsrPackManager.vadFile(context).isFile) return false
        return TinyAsrPrefs.installedCodes(context).isNotEmpty()
    }

    fun canHandleOffline(context: Context, requestedLanguageTag: String?): Boolean {
        if (!TinyAsrPrefs.isEnabled(context) || !isReadyForAnyLanguage(context)) return false
        val base = requestedLanguageTag?.substringBefore('-')?.substringBefore('_')?.lowercase().orEmpty()
        val installed = TinyAsrPrefs.installedCodes(context)
        return base.isEmpty() || base in installed || TinyAsrPrefs.selectedLanguage(context) in installed || installed.isNotEmpty()
    }

    fun pickLanguage(context: Context, requestedLanguageTag: String?): String {
        val installed = TinyAsrPrefs.installedCodes(context)
        val reqBase = requestedLanguageTag?.substringBefore('-')?.substringBefore('_')?.lowercase().orEmpty()
        val pref = TinyAsrPrefs.selectedLanguage(context)
        return when {
            pref != "auto" && pref in installed -> pref
            reqBase.isNotEmpty() && reqBase in installed -> reqBase
            else -> installed.firstOrNull() ?: "en"
        }
    }

    @Synchronized
    fun ensureLoaded(context: Context, modelFile: File): Result<Unit> {
        if (!TinyAsrNative.loaded) return Result.failure(IllegalStateException("TinyASR native library not bundled."))
        if (modelHandle != 0L && loadedModelFile == modelFile.absolutePath) return Result.success(Unit)
        unload()
        val vad = TinyAsrPackManager.vadFile(context)
        if (!vad.isFile) return Result.failure(IllegalStateException("Silero VAD missing."))
        val para = TinyAsrPackManager.paraFile(context).takeIf { it.isFile }?.absolutePath
        val h = TinyAsrNative.nativeLoadModel(modelFile.absolutePath, vad.absolutePath, para)
        if (h == 0L) {
            return Result.failure(IllegalStateException(TinyAsrNative.nativeLastError().ifBlank { "Model load failed." }))
        }
        TinyAsrNative.nativeSetThreads(h, 2)
        modelHandle = h
        loadedModelFile = modelFile.absolutePath
        return Result.success(Unit)
    }

    @Synchronized
    fun unload() {
        stop()
        if (modelHandle != 0L) {
            runCatching { TinyAsrNative.nativeFreeModel(modelHandle) }
            modelHandle = 0L
            loadedModelFile = null
        }
        if (lidHandle != 0L) {
            runCatching { TinyAsrNative.nativeLidFree(lidHandle) }
            lidHandle = 0L
        }
    }

    @SuppressLint("MissingPermission")
    fun startListening(
        context: Context,
        preferredLangTag: String?,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        stop()
        stopRequested = false
        recordJob = scope.launch {
            val entries = TinyAsrPackManager.loadCatalog(context)
            val resolved = TinyAsrCatalog.resolve(entries)
            val installed = TinyAsrPrefs.installedCodes(context)
            if (installed.isEmpty()) {
                onError("No TinyASR language pack downloaded yet.")
                return@launch
            }
            val lang = pickLanguage(context, preferredLangTag)
            val entry = resolved[lang] ?: run {
                onError("TinyASR model missing for '$lang'.")
                return@launch
            }
            val modelFile = TinyAsrPackManager.modelFile(context, entry)
            val loaded = ensureLoaded(context, modelFile)
            if (loaded.isFailure) {
                onError(loaded.exceptionOrNull()?.message ?: "TinyASR load failed.")
                return@launch
            }

            val session = TinyAsrNative.nativeSessionNew(modelHandle, lang, beam = 2, lowCpu = 0)
            if (session == 0L) {
                onError(TinyAsrNative.nativeLastError().ifBlank { "Could not start TinyASR session." })
                return@launch
            }

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(SAMPLE_RATE / 2)

            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2,
                )
            } catch (e: Exception) {
                TinyAsrNative.nativeSessionFree(session)
                onError("Microphone unavailable: ${e.message}")
                return@launch
            }

            activeRecord = record
            val committed = StringBuilder()
            val pcmShort = ShortArray(1_600) // 100 ms chunks
            val pcmFloat = FloatArray(1_600)

            try {
                record.startRecording()
                while (isActive && !stopRequested) {
                    val n = record.read(pcmShort, 0, pcmShort.size)
                    if (n <= 0) continue
                    for (i in 0 until n) pcmFloat[i] = pcmShort[i] / 32768f
                    val chunk = if (n == pcmFloat.size) pcmFloat else pcmFloat.copyOf(n)
                    val eventsJson = TinyAsrNative.nativeSessionPush(session, chunk)
                    val parsed = TinyAsrEventParser.parseEvents(eventsJson)
                    if (parsed.committedDelta.isNotEmpty()) {
                        if (committed.isNotEmpty()) committed.append(' ')
                        committed.append(parsed.committedDelta)
                    }
                    val shown = listOf(committed.toString(), parsed.partial).filter { it.isNotBlank() }.joinToString(" ")
                    if (shown.isNotBlank()) onPartial(shown)
                }
                val endJson = TinyAsrNative.nativeSessionFinish(session)
                val endParsed = TinyAsrEventParser.parseEvents(endJson)
                if (endParsed.replacement != null) {
                    onFinal(endParsed.replacement)
                } else {
                    if (endParsed.committedDelta.isNotEmpty()) {
                        if (committed.isNotEmpty()) committed.append(' ')
                        committed.append(endParsed.committedDelta)
                    }
                    onFinal(committed.toString().trim())
                }
            } catch (e: Exception) {
                onError(e.message ?: "TinyASR recording failed.")
            } finally {
                runCatching {
                    record.stop()
                    record.release()
                }
                if (activeRecord === record) activeRecord = null
                TinyAsrNative.nativeSessionFree(session)
            }
        }
    }

    fun stop() {
        stopRequested = true
        runCatching { activeRecord?.stop() }
    }

    fun cancel() {
        stopRequested = true
        runCatching { activeRecord?.stop() }
        recordJob?.cancel()
        recordJob = null
    }
}
