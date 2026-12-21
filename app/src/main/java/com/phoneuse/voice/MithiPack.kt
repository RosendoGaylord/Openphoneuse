package com.phoneuse.voice

import android.content.Context
import com.phoneuse.app.ReadAloud
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.coroutines.coroutineContext

/** Explicit, checksum-pinned download of the Mithi demo's model and its offline runtime. */
internal object MithiPack {
    const val BYTES = 43_134_066L
    private const val VERSION = "tiny-b56ed156-demo3638-v1"
    data class Entry(val path: String, val size: Long, val sha: String, val url: String)
    enum class Phase { NOT_INSTALLED, DOWNLOADING, READY, REMOVING, ERROR }
    data class Status(val phase: Phase, val percent: Int = 0, val error: String? = null) {
        val busy: Boolean get() = phase == Phase.DOWNLOADING || phase == Phase.REMOVING
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder().followSslRedirects(false).build()
    private val _state = MutableStateFlow(Status(Phase.NOT_INSTALLED))
    val state = _state.asStateFlow()
    private var operation: Job? = null
    private const val ENGINE_REVISION = "loopback-v2"
    private val _verified = MutableStateFlow(false)
    val verified = _verified.asStateFlow()
    @Volatile private var call: Call? = null
    @Volatile private var entries: Map<String, Entry>? = null

    @Synchronized fun manifest(context: Context): Map<String, Entry> {
        entries?.let { return it }
        val result = context.assets.open("mithi/pack-manifest.tsv").bufferedReader().useLines { lines ->
            lines.filter { it.isNotBlank() }.map { line ->
                val fields = line.split('\t')
                check(fields.size == 4)
                val (path, bytes, sha, url) = fields
                check(path.split('/').all { it.isNotBlank() && it != "." && it != ".." } && !path.contains('\\'))
                check(url.startsWith("https://") && sha.matches(Regex("[0-9a-f]{64}")))
                Entry(path, bytes.toLong(), sha, url).also { check(it.size > 0) }
            }.toList()
        }.associateBy { it.path }
        check(result.values.sumOf { it.size } == BYTES)
        entries = result
        return result
    }

    private fun root(context: Context) = File(context.noBackupFilesDir, "voice-packs")
    fun directory(context: Context) = File(root(context), VERSION)
    fun ready(context: Context): Boolean = runCatching {
        val dir = directory(context)
        File(dir, ".complete").isFile && manifest(context).values.all { File(dir, it.path).length() == it.size }
    }.getOrDefault(false)

    private fun prefs(context: Context) = context.getSharedPreferences("voice_options", Context.MODE_PRIVATE)
    private fun verificationKey(): String = "$ENGINE_REVISION:${runCatching { android.webkit.WebView.getCurrentWebViewPackage()?.versionName }.getOrNull().orEmpty()}"
    fun engineVerified(context: Context): Boolean = ready(context) &&
        prefs(context).getString("mithi_verified_engine", null) == verificationKey()
    fun markVerified(context: Context, success: Boolean) {
        prefs(context).edit().putString("mithi_verified_engine", if (success) verificationKey() else null).apply()
        _verified.value = success
    }
    fun selected(context: Context): String? = prefs(context).getString("mithi_voice", null)
        ?.takeIf { voice -> MithiPolicy.voices.any { it.first == voice } }
    fun threads(context: Context): Int = prefs(context).getInt("mithi_threads", 5).takeIf { it in listOf(3,5,8) } ?: 5
    fun select(context: Context, voice: String?) {
        if (voice != null && (!engineVerified(context) || MithiPolicy.voices.none { it.first == voice })) return
        ReadAloud.stop()
        prefs(context).edit().putString("mithi_voice", voice).apply()
        if (voice == null) MithiSpeech.unload()
    }
    fun setThreads(context: Context, threads: Int) {
        if (threads !in listOf(3,5,8)) return
        ReadAloud.stop()
        prefs(context).edit().putInt("mithi_threads", threads).apply()
        MithiSpeech.unload()
    }

    @Synchronized fun refresh(context: Context) {
        if (operation?.isCompleted == false || _state.value.phase == Phase.ERROR) return
        _verified.value = engineVerified(context)
        _state.value = Status(if (ready(context)) Phase.READY else Phase.NOT_INSTALLED)
    }

    @Synchronized fun download(context: Context) {
        if (operation?.isCompleted == false || ready(context)) return
        val app = context.applicationContext
        markVerified(app, false)
        _state.value = Status(Phase.DOWNLOADING)
        operation = scope.launch {
            val staging = File(root(app), "$VERSION-part")
            try {
                root(app).mkdirs()
                staging.deleteRecursively()
                check(root(app).usableSpace >= BYTES + 64_000_000L) { "At least 110 MB free storage is required." }
                check(staging.mkdirs())
                var total = 0L
                var percent = -1
                for (entry in manifest(app).values) {
                    coroutineContext.ensureActive()
                    val output = File(staging, entry.path)
                    output.parentFile?.mkdirs()
                    val digest = MessageDigest.getInstance("SHA-256")
                    val running = client.newCall(Request.Builder().url(entry.url).build())
                    call = running
                    coroutineContext.ensureActive()
                    running.execute().use { response ->
                        check(response.isSuccessful) { "Download failed (HTTP ${response.code})." }
                        val body = checkNotNull(response.body)
                        body.byteStream().use { input ->
                            output.outputStream().buffered().use { dest ->
                                val buffer = ByteArray(64 * 1024)
                                var count = 0L
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    count += n
                                    check(count <= entry.size) { "Unexpected file size." }
                                    digest.update(buffer, 0, n)
                                    dest.write(buffer, 0, n)
                                    total += n
                                    val next = (total * 100 / BYTES).toInt()
                                    if (next != percent) {
                                        percent = next
                                        _state.value = Status(Phase.DOWNLOADING, percent)
                                    }
                                }
                                check(count == entry.size) { "Incomplete voice pack." }
                            }
                        }
                    }
                    check(digest.digest().joinToString("") { "%02x".format(it) } == entry.sha) { "Voice pack checksum mismatch." }
                }
                coroutineContext.ensureActive()
                File(staging, ".complete").writeText(VERSION)
                val target = directory(app)
                check(!target.exists() || target.deleteRecursively())
                check(staging.renameTo(target)) { "Cannot install voice pack." }
                _state.value = Status(Phase.READY, 100)
            } catch (e: CancellationException) {
                _state.value = Status(if (ready(app)) Phase.READY else Phase.NOT_INSTALLED)
                throw e
            } catch (e: Exception) {
                _state.value = if (coroutineContext[Job]?.isActive == false) Status(Phase.NOT_INSTALLED)
                    else Status(Phase.ERROR, error = e.message ?: "Download failed.")
            } finally {
                call = null
                staging.deleteRecursively()
            }
        }.also { job ->
            job.invokeOnCompletion { cause ->
                if (cause is CancellationException && _state.value.busy) _state.value = Status(Phase.NOT_INSTALLED)
            }
        }
    }

    @Synchronized fun cancel() {
        if (_state.value.phase == Phase.DOWNLOADING) {
            operation?.cancel()
            call?.cancel()
        }
    }

    @Synchronized fun remove(context: Context) {
        if (operation?.isCompleted == false) return
        val app = context.applicationContext
        _state.value = Status(Phase.REMOVING)
        markVerified(app, false)
        select(app, null)
        operation = scope.launch {
            try {
                MithiSpeech.unloadAndWait()
                check(directory(app).deleteRecursively()) { "Could not remove voice pack." }
                _state.value = Status(Phase.NOT_INSTALLED)
            } catch (_: Exception) {
                _state.value = Status(Phase.ERROR, error = "Could not remove voice pack.")
            }
        }
    }
}
