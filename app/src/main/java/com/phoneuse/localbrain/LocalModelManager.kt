package com.phoneuse.localbrain

import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

/**
 * Pinned uncompressed `jni/<ABI>/liblitertlm_jni.so` hashes for `litertlm-android:0.19.0`.
 * Any runtime upgrade must explicitly update these pins.
 */
object RuntimeIntegrity {
    data class Pin(val size: Long, val sha256: String)

    fun pin(abi: String): Pin? = when (abi) {
        "arm64-v8a" -> Pin(22_692_856L, "b90d81bcd8516bce234f7e8b3e256a0c1c7dab193dc2b313fc55b78a627b1f06")
        "x86_64" -> Pin(26_847_200L, "c61855cd7f68e0015328e71d18bb181edf2ef675f1f51175ff5e050bcb603486")
        else -> null
    }

    fun verify(file: File, abi: String): Boolean {
        if (LocalModelManager.RUNTIME_VERSION != "0.19.0") return false
        return matches(file, pin(abi) ?: return false)
    }

    fun matches(file: File, pin: Pin): Boolean {
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || file.length() != pin.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > pin.size) return false
                digest.update(buf, 0, n)
            }
            if (total != pin.size) return false
        }
        return BigInteger(1, digest.digest()).toString(16).padStart(64, '0') == pin.sha256
    }
}

data class LocalModelSpec(
    val id: String,
    val family: String,
    val displayName: String,
    val sizeBytes: Long,
    val sizeLabel: String,
    val minRamGb: Int,
    val maxContext: Int,
    val topK: Int,
    val topP: Double,
    val temperature: Double,
    val description: String,
    val fileName: String,
    val downloadUrl: String,
    val ollamaTag: String,
)

data class ModelDownloadState(
    val activeModelId: String? = null,
    val bytesDone: Long = 0L,
    val totalBytes: Long = 0L,
    val error: String? = null,
    val statusText: String? = null,
) {
    val progress: Float
        get() = if (totalBytes > 0L) (bytesDone.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

sealed class OnDeviceReadiness {
    data class Ready(val spec: LocalModelSpec, val runtimeFile: File, val modelFile: File) : OnDeviceReadiness()
    data class MissingRuntime(val spec: LocalModelSpec) : OnDeviceReadiness()
    data object MissingModel : OnDeviceReadiness()
}

/**
 * On-Device AI Manager for Google AI Edge LiteRT-LM (`0.19.0`).
 * Downloads `liblitertlm_jni.so` from Google Maven (SHA-256 verified, W^X read-only) and
 * `.litertlm` models from HuggingFace on demand so the base APK stays lean.
 */
object LocalModelManager {
    const val RUNTIME_VERSION = "0.19.0"
    const val RUNTIME_ID = "runtime"
    private const val RUNTIME_LIB_NAME = "liblitertlm_jni.so"
    private const val RUNTIME_AAR_URL =
        "https://dl.google.com/android/maven2/com/google/ai/edge/litertlm/litertlm-android/$RUNTIME_VERSION/litertlm-android-$RUNTIME_VERSION.aar"
    private const val MAX_RUNTIME_LIB_BYTES = 64L * 1024L * 1024L
    private const val MAX_REDIRECTS = 6

    private val ALLOWED_HOSTS = listOf(
        "huggingface.co",
        "hf.co",
        "xethub.hf.co",
        "cloudfront.net",
        "amazonaws.com",
        "google.com",
        "googleapis.com",
        "gvt1.com",
    )

    val CATALOG: List<LocalModelSpec> = listOf(
        LocalModelSpec(
            id = "qwen3-0.6b-lite",
            family = "Qwen",
            displayName = "Qwen 3 · 0.6B Fast",
            sizeBytes = 343_490_560L,
            sizeLabel = "328 MB",
            minRamGb = 4,
            maxContext = 4096,
            topK = 24,
            topP = 0.90,
            temperature = 0.78,
            description = "Quick offline replies on phones with 4 GB RAM or more.",
            fileName = "Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm",
            ollamaTag = "qwen3:0.6b",
        ),
        LocalModelSpec(
            id = "qwen3-0.6b",
            family = "Qwen",
            displayName = "Qwen 3 · 0.6B",
            sizeBytes = 613_722_264L,
            sizeLabel = "585 MB",
            minRamGb = 4,
            maxContext = 4096,
            topK = 20,
            topP = 0.85,
            temperature = 0.70,
            description = "Sharper Qwen 3 quality for everyday offline use.",
            fileName = "Qwen3-0.6B.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm",
            ollamaTag = "qwen3:0.6b",
        ),
        LocalModelSpec(
            id = "qwen2.5-1.5b",
            family = "Qwen",
            displayName = "Qwen 2.5 · 1.5B",
            sizeBytes = 1_597_922_856L,
            sizeLabel = "1.49 GB",
            minRamGb = 6,
            maxContext = 4096,
            topK = 20,
            topP = 0.80,
            temperature = 0.70,
            description = "Balanced reasoning for Hinglish/Banglish and tool prompts.",
            fileName = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/5e6e7a58d03777898b31330a15d2e0a5a9107de3/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
            ollamaTag = "qwen2.5:1.5b",
        ),
        LocalModelSpec(
            id = "gemma-4-e2b",
            family = "Gemma",
            displayName = "Gemma 4 · E2B",
            sizeBytes = 2_588_147_712L,
            sizeLabel = "2.41 GB",
            minRamGb = 8,
            maxContext = 8192,
            topK = 64,
            topP = 0.95,
            temperature = 0.80,
            description = "Google Gemma 4 E2B — natural offline chat (ideal on OnePlus 12R 16 GB RAM).",
            fileName = "gemma-4-E2B-it.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/6e5c4f1e395deb959c494953478fa5cec4b8008f/gemma-4-E2B-it.litertlm",
            ollamaTag = "gemma3:1b",
        ),
    )

    private val _downloadState = MutableStateFlow(ModelDownloadState())
    val downloadState: StateFlow<ModelDownloadState> = _downloadState.asStateFlow()

    private val downloadInFlight = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)

    fun supportedAbi(): String? {
        for (abi in Build.SUPPORTED_ABIS) {
            if (RuntimeIntegrity.pin(abi) != null) return abi
        }
        return null
    }

    fun isAllowedDownloadUrl(raw: String): Boolean {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return false
        return ALLOWED_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    fun modelsDir(context: Context): File = File(context.filesDir, "local_models").apply { mkdirs() }
    fun runtimeDir(context: Context): File = File(context.filesDir, "litert_runtime").apply { mkdirs() }

    fun modelFile(context: Context, spec: LocalModelSpec): File = File(modelsDir(context), spec.fileName)
    fun runtimeFile(context: Context, abi: String): File = File(runtimeDir(context), "$abi-$RUNTIME_LIB_NAME")

    fun specById(id: String): LocalModelSpec? = CATALOG.firstOrNull { it.id == id }

    fun readiness(context: Context, modelId: String): OnDeviceReadiness {
        val spec = specById(modelId) ?: return OnDeviceReadiness.MissingModel
        val mFile = modelFile(context, spec)
        if (!mFile.isFile || mFile.length() < (spec.sizeBytes * 98L) / 100L) {
            return OnDeviceReadiness.MissingModel
        }
        val abi = supportedAbi() ?: return OnDeviceReadiness.MissingRuntime(spec)
        val rFile = runtimeFile(context, abi)
        if (!RuntimeIntegrity.verify(rFile, abi)) {
            return OnDeviceReadiness.MissingRuntime(spec)
        }
        return OnDeviceReadiness.Ready(spec, rFile, mFile)
    }

    fun cancelDownload() {
        cancelRequested.set(true)
    }

    /** Downloads & extracts the pinned `liblitertlm_jni.so` from Google Maven (run on IO thread). */
    fun ensureRuntime(context: Context): Result<File> {
        val abi = supportedAbi() ?: return Result.failure(UnsupportedOperationException("Unsupported CPU ABI."))
        val target = runtimeFile(context, abi)
        if (RuntimeIntegrity.verify(target, abi)) return Result.success(target)
        if (!downloadInFlight.compareAndSet(false, true)) {
            return Result.failure(IllegalStateException("Another download is already running."))
        }
        cancelRequested.set(false)
        val aarPart = File(runtimeDir(context), "litertlm-$RUNTIME_VERSION.aar.part")
        val soPart = File(runtimeDir(context), "$abi-$RUNTIME_LIB_NAME.part")
        return try {
            _downloadState.value = ModelDownloadState(activeModelId = RUNTIME_ID, statusText = "Downloading LiteRT-LM runtime…")
            downloadWithRedirects(RUNTIME_AAR_URL, aarPart) { done, total ->
                _downloadState.value = ModelDownloadState(
                    activeModelId = RUNTIME_ID,
                    bytesDone = done,
                    totalBytes = total,
                    statusText = "Downloading LiteRT-LM runtime…",
                )
            }
            val entryPath = "jni/$abi/$RUNTIME_LIB_NAME"
            var extracted = false
            ZipInputStream(aarPart.inputStream().buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name == entryPath) {
                        var written = 0L
                        FileOutputStream(soPart).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (cancelRequested.get()) throw InterruptedException("Cancelled")
                                val n = zip.read(buf)
                                if (n < 0) break
                                written += n
                                check(written <= MAX_RUNTIME_LIB_BYTES) { "Runtime library exceeds size limit." }
                                out.write(buf, 0, n)
                            }
                        }
                        extracted = true
                        break
                    }
                }
            }
            check(extracted) { "Native library '$entryPath' not found inside AAR." }
            check(RuntimeIntegrity.verify(soPart, abi)) { "Runtime SHA-256 verification failed." }
            soPart.setReadOnly()
            Files.move(soPart.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            target.setReadOnly()
            _downloadState.value = ModelDownloadState(statusText = "LiteRT-LM runtime ready.")
            Result.success(target)
        } catch (e: Exception) {
            _downloadState.value = ModelDownloadState(error = e.message ?: "Runtime download failed.")
            Result.failure(e)
        } finally {
            aarPart.delete()
            soPart.delete()
            downloadInFlight.set(false)
        }
    }

    /** Downloads a `.litertlm` model from HuggingFace with byte-completeness validation (run on IO thread). */
    fun downloadModel(context: Context, modelId: String): Result<File> {
        val spec = specById(modelId) ?: return Result.failure(IllegalArgumentException("Unknown model: $modelId"))
        val target = modelFile(context, spec)
        if (target.isFile && target.length() >= (spec.sizeBytes * 98L) / 100L) {
            return Result.success(target)
        }
        if (!downloadInFlight.compareAndSet(false, true)) {
            return Result.failure(IllegalStateException("Another download is already running."))
        }
        cancelRequested.set(false)
        val part = File(modelsDir(context), "${spec.fileName}.part")
        return try {
            _downloadState.value = ModelDownloadState(
                activeModelId = spec.id,
                totalBytes = spec.sizeBytes,
                statusText = "Downloading ${spec.displayName}…",
            )
            downloadWithRedirects(spec.downloadUrl, part) { done, total ->
                _downloadState.value = ModelDownloadState(
                    activeModelId = spec.id,
                    bytesDone = done,
                    totalBytes = if (total > 0L) total else spec.sizeBytes,
                    statusText = "Downloading ${spec.displayName}…",
                )
            }
            val minBytes = (spec.sizeBytes * 98L) / 100L
            check(part.length() >= minBytes) { "Incomplete download (${part.length()} / ${spec.sizeBytes} bytes)." }
            Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            _downloadState.value = ModelDownloadState(statusText = "${spec.displayName} ready offline.")
            Result.success(target)
        } catch (e: Exception) {
            _downloadState.value = ModelDownloadState(error = e.message ?: "Model download failed.")
            Result.failure(e)
        } finally {
            part.delete()
            downloadInFlight.set(false)
        }
    }

    private fun downloadWithRedirects(
        startUrl: String,
        dest: File,
        onProgress: (done: Long, total: Long) -> Unit,
    ) {
        var current = startUrl
        repeat(MAX_REDIRECTS) {
            check(isAllowedDownloadUrl(current)) { "Blocked download host: $current" }
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "Luimas/Android")
            }
            try {
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = conn.getHeaderField("Location") ?: error("Redirect missing Location header")
                    current = URI(current).resolve(loc).toASCIIString()
                    return@repeat
                }
                check(code in 200..299) { "HTTP $code downloading resource" }
                val total = conn.contentLengthLong.coerceAtLeast(0L)
                var done = 0L
                var lastEmit = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(dest).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (cancelRequested.get()) throw InterruptedException("Download cancelled")
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 200L) {
                                lastEmit = now
                                onProgress(done, total)
                            }
                        }
                    }
                }
                onProgress(done, total)
                return
            } finally {
                conn.disconnect()
            }
        }
        error("Too many redirects while downloading.")
    }
}
