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
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import kotlin.coroutines.coroutineContext

internal object KokoroPack {
    enum class Phase { NOT_INSTALLED, DOWNLOADING, INSTALLING, READY, REMOVING, ERROR }
    data class Status(val phase: Phase, val percent: Int = 0, val error: String? = null) {
        val busy: Boolean get() = phase in setOf(Phase.DOWNLOADING, Phase.INSTALLING, Phase.REMOVING)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder().followSslRedirects(false).build()
    private val _state = MutableStateFlow(Status(Phase.NOT_INSTALLED))
    val state = _state.asStateFlow()
    private var operation: Job? = null
    @Volatile private var call: Call? = null

    private fun root(context: Context) = File(context.noBackupFilesDir, "voice-packs")
    fun directory(context: Context) = File(root(context), "kokoro-v1-int8")
    fun ready(context: Context): Boolean {
        val dir = directory(context)
        return File(dir, ".complete").isFile && KokoroPolicy.files.values.all { File(dir, it).length() > 0L }
    }
    fun selected(context: Context): Int = context.getSharedPreferences("voice_options", Context.MODE_PRIVATE)
        .getInt("kokoro_voice", KokoroPolicy.SYSTEM).takeIf { id -> KokoroPolicy.voices.any { it.id == id } }
        ?: KokoroPolicy.SYSTEM

    fun select(context: Context, id: Int) {
        if (id != KokoroPolicy.SYSTEM && (!ready(context) || KokoroPolicy.voices.none { it.id == id })) return
        ReadAloud.stop()
        context.getSharedPreferences("voice_options", Context.MODE_PRIVATE).edit().putInt("kokoro_voice", id).apply()
        if (id == KokoroPolicy.SYSTEM) KokoroSpeech.unload()
    }

    @Synchronized fun refresh(context: Context) {
        if (operation?.isCompleted == false || _state.value.phase == Phase.ERROR) return
        _state.value = Status(if (ready(context)) Phase.READY else Phase.NOT_INSTALLED)
    }

    @Synchronized fun download(context: Context) {
        if (operation?.isCompleted == false || ready(context)) return
        val app = context.applicationContext
        _state.value = Status(Phase.DOWNLOADING)
        operation = scope.launch {
            val root = root(app)
            val archive = File(root, "kokoro.tar.bz2.part")
            val staging = File(root, "kokoro-staging")
            try {
                root.mkdirs()
                staging.deleteRecursively()
                archive.delete()
                check(root.usableSpace >= 450_000_000L) { "At least 450 MB free storage is required." }
                val digest = MessageDigest.getInstance("SHA-256")
                val request = Request.Builder().url(KokoroPolicy.ARCHIVE_URL).build()
                val running = client.newCall(request)
                call = running
                coroutineContext.ensureActive()
                running.execute().use { response ->
                    check(response.isSuccessful) { "Download failed (HTTP ${response.code})." }
                    val body = checkNotNull(response.body)
                    body.byteStream().use { input ->
                        archive.outputStream().buffered().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var total = 0L
                            var percent = -1
                            while (true) {
                                coroutineContext.ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                check(total <= KokoroPolicy.ARCHIVE_BYTES) { "Unexpected archive size." }
                                digest.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                                val next = (total * 100 / KokoroPolicy.ARCHIVE_BYTES).toInt()
                                if (next != percent) {
                                    percent = next
                                    _state.value = Status(Phase.DOWNLOADING, percent)
                                }
                            }
                            check(total == KokoroPolicy.ARCHIVE_BYTES) { "Incomplete voice pack." }
                        }
                    }
                }
                check(digest.digest().joinToString("") { "%02x".format(it) } == KokoroPolicy.ARCHIVE_SHA256) {
                    "Voice pack checksum mismatch."
                }
                coroutineContext.ensureActive()
                _state.value = Status(Phase.INSTALLING)
                check(staging.mkdirs()) { "Cannot create voice pack directory." }
                val extracted = mutableSetOf<String>()
                TarArchiveInputStream(BZip2CompressorInputStream(archive.inputStream().buffered())).use { tar ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val entry = tar.nextEntry ?: break
                        val name = KokoroPolicy.destination(entry.name) ?: continue
                        check(entry.isFile && !entry.isSymbolicLink && !entry.isLink && entry.size in 1..250_000_000L)
                        check(extracted.add(name))
                        File(staging, name).outputStream().buffered().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                coroutineContext.ensureActive()
                                val count = tar.read(buffer)
                                if (count < 0) break
                                total += count
                                check(total <= entry.size)
                                output.write(buffer, 0, count)
                            }
                            check(total == entry.size)
                        }
                    }
                }
                check(extracted == KokoroPolicy.files.values.toSet()) { "Voice pack files are missing." }
                coroutineContext.ensureActive()
                File(staging, ".complete").writeText(KokoroPolicy.ARCHIVE_SHA256)
                val target = directory(app)
                check(!target.exists() || target.deleteRecursively()) { "Cannot replace the old voice pack." }
                check(staging.renameTo(target)) { "Cannot install the voice pack." }
                _state.value = Status(Phase.READY, 100)
            } catch (e: CancellationException) {
                _state.value = Status(if (ready(app)) Phase.READY else Phase.NOT_INSTALLED)
                throw e
            } catch (e: Exception) {
                _state.value = if (coroutineContext[Job]?.isActive == false) Status(Phase.NOT_INSTALLED)
                    else Status(Phase.ERROR, error = e.message ?: "Voice pack installation failed.")
            } finally {
                call = null
                archive.delete()
                staging.deleteRecursively()
            }
        }.also { job ->
            job.invokeOnCompletion { cause ->
                if (cause is CancellationException && _state.value.busy) {
                    _state.value = Status(if (ready(app)) Phase.READY else Phase.NOT_INSTALLED)
                }
            }
        }
    }

    @Synchronized fun cancel() {
        if (_state.value.phase == Phase.DOWNLOADING || _state.value.phase == Phase.INSTALLING) {
            operation?.cancel()
            call?.cancel()
        }
    }

    @Synchronized fun remove(context: Context) {
        if (operation?.isCompleted == false) return
        val app = context.applicationContext
        _state.value = Status(Phase.REMOVING)
        select(app, KokoroPolicy.SYSTEM)
        operation = scope.launch {
            try {
                KokoroSpeech.unloadAndWait()
                check(directory(app).deleteRecursively()) { "Could not remove voice pack." }
                _state.value = Status(Phase.NOT_INSTALLED)
            } catch (e: Exception) {
                _state.value = Status(Phase.ERROR, error = "Could not remove voice pack.")
            }
        }
    }
}
