package com.phoneuse.tinyasr

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * Manages on-demand downloading, gzip unpacking, caching of `models.json`, and safe deletion
 * of TinyASR language packs in `filesDir/tinyasr/`.
 */
object TinyAsrPackManager {
    data class DownloadState(
        val activeFile: String? = null,
        val progress: Float = 0f,
        val status: String = "",
        val error: String? = null,
    )

    private val _state = MutableStateFlow(DownloadState())
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    @Volatile private var cancelFlag = false
    @Volatile private var cachedEntries: List<TinyAsrCatalog.ModelEntry>? = null

    fun dir(context: Context): File = File(context.applicationContext.filesDir, "tinyasr").apply { mkdirs() }
    fun vadFile(context: Context): File = File(dir(context), TinyAsrCatalog.VAD_FILE)
    fun lidFile(context: Context): File = File(dir(context), TinyAsrCatalog.LID_FILE)
    fun paraFile(context: Context): File = File(dir(context), TinyAsrCatalog.PARA_FILE)
    fun modelFile(context: Context, entry: TinyAsrCatalog.ModelEntry): File = File(dir(context), entry.fileName)

    fun isPackFilePresent(context: Context, entry: TinyAsrCatalog.ModelEntry): Boolean {
        val f = modelFile(context, entry)
        return f.isFile && f.length() > 1_000_000L
    }

    fun isInstalled(context: Context, code: String, entries: List<TinyAsrCatalog.ModelEntry>): Boolean {
        val resolved = TinyAsrCatalog.resolve(entries)
        val entry = resolved[code.lowercase()] ?: return false
        return vadFile(context).isFile && isPackFilePresent(context, entry)
    }

    fun totalDiskBytes(context: Context): Long =
        dir(context).listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L

    fun cancelDownload() {
        cancelFlag = true
    }

    suspend fun loadCatalog(context: Context, forceNetwork: Boolean = false): List<TinyAsrCatalog.ModelEntry> {
        cachedEntries?.let { if (!forceNetwork) return it }
        return withContext(Dispatchers.IO) {
            val cache = File(dir(context), "models.json")
            if (!forceNetwork && cache.isFile && (System.currentTimeMillis() - cache.lastModified()) < 86_400_000L) {
                val parsed = TinyAsrCatalog.parseModelsJson(runCatching { cache.readText() }.getOrDefault(""))
                if (parsed.isNotEmpty()) {
                    cachedEntries = parsed
                    return@withContext parsed
                }
            }
            val remote = runCatching {
                val conn = (URL(TinyAsrCatalog.MODELS_JSON_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8_000
                    readTimeout = 10_000
                }
                try {
                    if (conn.responseCode in 200..299) {
                        conn.inputStream.bufferedReader().use { it.readText() }
                    } else null
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()

            if (!remote.isNullOrBlank()) {
                val parsed = TinyAsrCatalog.parseModelsJson(remote)
                if (parsed.isNotEmpty()) {
                    runCatching { cache.writeText(remote) }
                    cachedEntries = parsed
                    return@withContext parsed
                }
            }
            val fallback = if (cache.isFile) {
                TinyAsrCatalog.parseModelsJson(runCatching { cache.readText() }.getOrDefault(""))
            } else emptyList()
            val result = fallback.ifEmpty { TinyAsrCatalog.DEFAULT_ENTRIES }
            cachedEntries = result
            result
        }
    }

    suspend fun downloadPack(
        context: Context,
        pack: TinyAsrCatalog.LanguagePack,
    ): Result<File> = withContext(Dispatchers.IO) {
        cancelFlag = false
        try {
            if (!vadFile(context).isFile) {
                downloadAndGunzip(
                    url = TinyAsrCatalog.VAD_URL,
                    target = vadFile(context),
                    label = "Silero VAD (1.8 MB)",
                    approxBytes = TinyAsrCatalog.VAD_BYTES,
                ).getOrThrow()
            }
            val target = modelFile(context, pack.model)
            if (!isPackFilePresent(context, pack.model)) {
                downloadAndGunzip(
                    url = pack.model.url,
                    target = target,
                    label = "${pack.displayName} (${TinyAsrCatalog.formatMb(pack.model.approxBytes)})",
                    approxBytes = pack.model.approxBytes,
                ).getOrThrow()
            }
            TinyAsrPrefs.addInstalledCode(context, pack.code)
            if (TinyAsrPrefs.installedCodes(context).size == 1) {
                TinyAsrPrefs.setSelectedLanguage(context, pack.code)
            }
            _state.value = DownloadState(status = "${pack.displayName} ready offline.")
            Result.success(target)
        } catch (e: Exception) {
            _state.value = DownloadState(error = e.message ?: "Download failed.")
            Result.failure(e)
        }
    }

    suspend fun downloadAutoDetectHelper(context: Context): Result<File> = withContext(Dispatchers.IO) {
        cancelFlag = false
        try {
            if (!vadFile(context).isFile) {
                downloadAndGunzip(TinyAsrCatalog.VAD_URL, vadFile(context), "Silero VAD (1.8 MB)", TinyAsrCatalog.VAD_BYTES).getOrThrow()
            }
            val res = downloadAndGunzip(TinyAsrCatalog.LID_URL, lidFile(context), "Language Auto-Detect (3.7 MB)", TinyAsrCatalog.LID_BYTES)
            _state.value = if (res.isSuccess) DownloadState(status = "Auto-detect ready.") else DownloadState(error = res.exceptionOrNull()?.message)
            res
        } catch (e: Exception) {
            _state.value = DownloadState(error = e.message ?: "Helper download failed.")
            Result.failure(e)
        }
    }

    fun deletePack(
        context: Context,
        pack: TinyAsrCatalog.LanguagePack,
        entries: List<TinyAsrCatalog.ModelEntry>,
    ) {
        val resolved = TinyAsrCatalog.resolve(entries)
        val installed = TinyAsrPrefs.installedCodes(context)
        TinyAsrPrefs.removeInstalledCode(context, pack.code)
        if (TinyAsrCatalog.canDeleteFile(pack.model.fileName, installed, pack.code, resolved)) {
            modelFile(context, pack.model).delete()
        }
        if (TinyAsrPrefs.installedCodes(context).isEmpty()) {
            TinyAsrEngine.unload()
        }
        _state.value = DownloadState(status = "Removed ${pack.displayName}.")
    }

    private fun downloadAndGunzip(
        url: String,
        target: File,
        label: String,
        approxBytes: Long,
    ): Result<File> {
        val tmp = File(target.parentFile, target.name + ".part")
        _state.value = DownloadState(activeFile = target.name, progress = 0f, status = "Downloading $label…")
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                return Result.failure(IllegalStateException("HTTP $code downloading $label"))
            }
            val totalCompressed = conn.contentLengthLong.takeIf { it > 0L } ?: approxBytes
            var readCompressed = 0L
            val counting = object : java.io.FilterInputStream(BufferedInputStream(conn.inputStream, 32 * 1024)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (cancelFlag) throw InterruptedException("Cancelled")
                    val n = super.read(b, off, len)
                    if (n > 0) {
                        readCompressed += n
                        val p = (readCompressed.toFloat() / totalCompressed.toFloat()).coerceIn(0f, 0.99f)
                        _state.value = DownloadState(activeFile = target.name, progress = p, status = "Downloading $label… ${(p * 100).toInt()}%")
                    }
                    return n
                }
            }
            GZIPInputStream(counting, 32 * 1024).use { gz ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        if (cancelFlag) throw InterruptedException("Cancelled")
                        val n = gz.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            return Result.success(target)
        } catch (e: Exception) {
            tmp.delete()
            return Result.failure(e)
        } finally {
            conn.disconnect()
        }
    }
}
