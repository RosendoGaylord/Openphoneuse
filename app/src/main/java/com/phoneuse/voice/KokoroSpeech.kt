package com.phoneuse.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** All native inference and release operations stay on a single background thread. */
internal object KokoroSpeech {
    enum class Result { DONE, FALLBACK, FAILED }
    private val worker = Executors.newSingleThreadExecutor()
    private val generation = AtomicLong()
    private val audioLock = Any()
    private var activeTrack: AudioTrack? = null
    private var engine: OfflineTts? = null

    fun stop() {
        generation.incrementAndGet()
        synchronized(audioLock) {
            activeTrack?.let { track ->
                runCatching { track.pause() }
                runCatching { track.flush() }
            }
        }
    }

    fun unload() {
        stop()
        worker.execute { releaseEngine() }
    }

    fun unloadAndWait() {
        stop()
        worker.submit { releaseEngine() }.get()
    }

    private fun releaseEngine() {
        val old = engine
        engine = null
        runCatching { old?.free() }
    }

    fun speak(
        context: Context, text: String, locale: Locale, voice: Int, speed: Float,
        complete: (Result) -> Unit,
    ): Boolean {
        if (KokoroPolicy.voices.none { it.id == voice } ||
            !KokoroPack.ready(context) || !KokoroPolicy.supported(text, locale)) return false
        stop()
        val token = generation.get()
        val dir = KokoroPack.directory(context)
        worker.execute {
            if (generation.get() != token) return@execute
            var track: AudioTrack? = null
            var frames = 0L
            var result = Result.FALLBACK
            try {
                val tts = engine ?: OfflineTts(config = OfflineTtsConfig(
                    model = OfflineTtsModelConfig(
                        kokoro = OfflineTtsKokoroModelConfig(
                            model = File(dir, "model.onnx").absolutePath,
                            voices = File(dir, "voices.bin").absolutePath,
                            tokens = File(dir, "tokens.txt").absolutePath,
                            lexicon = File(dir, "lexicon-us-en.txt").absolutePath,
                            lang = "en-us",
                        ),
                        numThreads = 4,
                        provider = "cpu",
                    ),
                    maxNumSentences = 1,
                )).also { engine = it }
                if (generation.get() != token) return@execute
                val sampleRate = tts.sampleRate()
                check(voice < tts.numSpeakers() && sampleRate > 0)
                val min = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
                check(min > 0)
                val player = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
                    .setBufferSizeInBytes(maxOf(min, sampleRate))
                    .setTransferMode(AudioTrack.MODE_STREAM).build()
                track = player
                check(player.state == AudioTrack.STATE_INITIALIZED)
                synchronized(audioLock) {
                    if (generation.get() != token) return@execute
                    activeTrack = player
                    player.play()
                }

                fun write(samples: FloatArray): Boolean {
                    var offset = 0
                    var stalledAt = System.nanoTime()
                    while (offset < samples.size && generation.get() == token) {
                        val count = player.write(samples, offset, samples.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                        check(count >= 0) { "Audio output failed" }
                        if (count == 0) {
                            check(System.nanoTime() - stalledAt < 5_000_000_000L) { "Audio output stalled" }
                            Thread.sleep(8)
                        } else {
                            offset += count
                            frames += count
                            stalledAt = System.nanoTime()
                        }
                    }
                    return generation.get() == token
                }

                for (part in KokoroPolicy.chunks(text)) {
                    if (generation.get() != token) break
                    var received = false
                    var failed = false
                    val audio = tts.generateWithCallback(part, voice, speed.coerceIn(0.5f, 2f)) { samples ->
                        if (generation.get() != token) 0
                        else {
                            received = received || samples.isNotEmpty()
                            // Never throw through JNI.
                            if (runCatching { write(samples) }.getOrDefault(false)) 1
                            else { failed = true; 0 }
                        }
                    }
                    if (generation.get() != token) break
                    check(!failed)
                    if (!received) check(write(audio.samples))
                }
                val deadline = System.nanoTime() + 5_000_000_000L
                while (generation.get() == token && (player.playbackHeadPosition.toLong() and 0xffffffffL) < frames &&
                    System.nanoTime() < deadline) {
                    Thread.sleep(15)
                }
                result = if (frames > 0) Result.DONE else Result.FALLBACK
            } catch (_: Exception) {
                result = if (frames == 0L) Result.FALLBACK else Result.FAILED
                releaseEngine()
            } catch (_: LinkageError) {
                result = if (frames == 0L) Result.FALLBACK else Result.FAILED
                releaseEngine()
            } finally {
                synchronized(audioLock) {
                    if (activeTrack === track) activeTrack = null
                    track?.let { runCatching { it.release() } }
                }
                if (generation.get() == token) complete(result)
            }
        }
        return true
    }
}
