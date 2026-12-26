package com.phoneuse.bridge.shizuku

import android.os.Process as AndroidProcess
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

/**
 * Shizuku UserService running in the Shizuku ADB shell process (UID 2000).
 * Uses the official supported UserService API (avoids deprecated Shizuku#newProcess).
 *
 * Defense-in-depth: re-validates every argv via [ShizukuCommandValidator] and never spawns `sh -c`.
 */
class ShizukuShellService : IShizukuShellService.Stub() {
    private val activeProcess = AtomicReference<java.lang.Process?>(null)

    override fun destroy() {
        cancelActive()
        exitProcess(0)
    }

    override fun getUid(): Int = AndroidProcess.myUid()

    override fun cancelActive() {
        activeProcess.getAndSet(null)?.let { proc ->
            try {
                proc.destroyForcibly()
            } catch (_: Throwable) {
                // Best effort teardown.
            }
        }
    }

    override fun execAllowlisted(argv: Array<out String>?, timeoutMs: Long, binaryBase64: Boolean): String {
        val list = argv?.toList().orEmpty()
        val validation = ShizukuCommandValidator.validate(list)
        if (validation is ShizukuCommandValidator.Result.Denied) {
            return JSONObject()
                .put("exitCode", -1)
                .put("stdout", "")
                .put("stderr", "DENIED: ${validation.reason}")
                .put("timedOut", false)
                .toString()
        }

        val cappedTimeout = timeoutMs.coerceIn(500L, 15_000L)
        var process: java.lang.Process? = null
        return try {
            process = ProcessBuilder(list).start()
            activeProcess.set(process)

            val outBytes = ByteArrayOutputStream()
            val errBytes = ByteArrayOutputStream()
            val outLimit = if (binaryBase64) MAX_BINARY_BYTES else MAX_TEXT_BYTES

            val outThread = Thread { readBounded(process.inputStream, outBytes, outLimit) }.apply { start() }
            val errThread = Thread { readBounded(process.errorStream, errBytes, MAX_ERR_BYTES) }.apply { start() }

            val finished = process.waitFor(cappedTimeout, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
            }
            outThread.join(1_000L)
            errThread.join(1_000L)

            val stdout = if (binaryBase64) {
                Base64.encodeToString(outBytes.toByteArray(), Base64.NO_WRAP)
            } else {
                outBytes.toString(Charsets.UTF_8.name())
            }
            val stderr = errBytes.toString(Charsets.UTF_8.name())
            val exitCode = if (finished) process.exitValue() else -2

            JSONObject()
                .put("exitCode", exitCode)
                .put("stdout", stdout)
                .put("stderr", stderr)
                .put("timedOut", !finished)
                .toString()
        } catch (t: Throwable) {
            JSONObject()
                .put("exitCode", -3)
                .put("stdout", "")
                .put("stderr", t.message ?: t.javaClass.simpleName)
                .put("timedOut", false)
                .toString()
        } finally {
            if (process != null) activeProcess.compareAndSet(process, null)
        }
    }

    private fun readBounded(stream: InputStream, target: ByteArrayOutputStream, maxBytes: Int) {
        val buf = ByteArray(8192)
        try {
            while (target.size() < maxBytes) {
                val read = stream.read(buf)
                if (read <= 0) break
                val allowed = minOf(read, maxBytes - target.size())
                target.write(buf, 0, allowed)
            }
        } catch (_: Throwable) {
            // Stream closed or process killed.
        }
    }

    private companion object {
        const val MAX_TEXT_BYTES = 256 * 1024
        const val MAX_BINARY_BYTES = 2 * 1024 * 1024
        const val MAX_ERR_BYTES = 16 * 1024
    }
}
