package com.phoneuse.voice

import android.Manifest
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.widget.Toast
import com.phoneuse.R
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.app.AppGraph
import com.phoneuse.app.ReadAloud
import com.phoneuse.app.Source
import com.phoneuse.app.voiceLanguageNow
import com.phoneuse.app.dictationWaitNow
import com.phoneuse.ui.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.Locale

/** One explicit session. A turn owns only its own agent job, never a routine or another chat. */
class VoiceTurn(val onChat: (Long?) -> Unit) {
    @Volatile var job: Job? = null
    @Volatile var conversation: Long? = null
        set(value) {
            field = value
            onChat(value)
        }
    @Volatile var keepListening = false
    @Volatile var reply: String? = null
}

class LiveVoiceService : Service() {
    companion object {
        const val STOP = "com.phoneuse.END_VOICE"
        private const val CHANNEL = "live_voice"
        private const val ID = 7428
        internal val islandFailed = MutableStateFlow(false)
        internal val approving = MutableStateFlow(false)
        internal val micLevel = MutableStateFlow(0f)
        val phase = MutableStateFlow("")
        internal val caption = MutableStateFlow(VoiceCaption())
        val chat = MutableStateFlow<Long?>(null)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mini = MiniVoiceOrb()
    private val islandLost = MutableStateFlow(0)

    private suspend fun watchIsland() {
        var recoveries = 0
        combine(AppGraph.uiVisible, PhoneUseAccessibilityService.connected,
            PhoneUseAccessibilityService.islandGeneration, islandLost, RobotMotion.taskVisible) { visible, connected, generation, lost, task ->
            Triple(!visible && connected && !task, generation, lost)
        }.collectLatest { (show, _, _) ->
            mini.hide()
            if (!active || !show) {
                recoveries = 0
                return@collectLatest
            }
            // Give the launcher and the accessibility window token time to settle.
            for (wait in listOf(100L, 300L, 850L, 1600L)) {
                delay(wait)
                if (!active || AppGraph.uiVisible.value || !PhoneUseAccessibilityService.connected.value) return@collectLatest
                val service = PhoneUseAccessibilityService.instance ?: continue
                if (!service.isConnectionLive()) continue
                mini.show(service) {
                    if (active && !AppGraph.uiVisible.value) {
                        recoveries += 1
                        if (recoveries <= 3) islandLost.value += 1
                        else islandFailed.value = true
                    }
                }
                delay(180)
                if (mini.attachedTo(PhoneUseAccessibilityService.instance)) {
                    islandFailed.value = false
                    return@collectLatest
                }
                mini.hide()
            }
            islandFailed.value = true
        }
    }
    private var mic: VoiceRecognizer? = null
    private var turn: VoiceTurn? = null
    private var active = false
    private var tag = ""
    private var commandPause = 3
    private var transientErrors = 0
    private var misses = 0
    private var paused = false
    private var sleeping = false
    private var monitor = false
    private var stoppingTask = false
    private var retryMonitor: Job? = null
    private fun watchForStop() {
        if (active && !monitor && !approving.value && options.getBoolean("interrupt", false) && localAvailable()) {
            monitor = true
            mic?.listenLocally(tag)
        }
    }
    private fun clearMonitor() {
        retryMonitor?.cancel()
        retryMonitor = null
        if (monitor) {
            monitor = false
            mic?.cancel()
        }
    }
    private fun restartMonitor() {
        retryMonitor?.cancel()
        retryMonitor = scope.launch {
            delay(550)
            if (active && monitor && (ReadAloud.speaking.value || turn != null)) mic?.listenLocally(tag)
        }
    }
    private val desk by lazy { VoiceDesk(this) }
    private val options by lazy { getSharedPreferences("voice_options", MODE_PRIVATE) }
    private val wake get() = options.getString("wake","Luimas").orEmpty().ifBlank { "Luimas" }
    private fun localAvailable() = android.os.Build.VERSION.SDK_INT >= 31 && runCatching {
        android.speech.SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
    }.getOrDefault(false)
    private fun reply(line:String) {
        caption.value = VoiceCaption.result(line)
        val language = if (options.getBoolean("matchSpeech", true)) VoicePolicy.speechTag(line, tag) else tag
        ReadAloud.speak(applicationContext,line,language)
        scope.launch { afterSpeech() }
    }
    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(label: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val stop = PendingIntent.getService(this, ID, Intent(this, LiveVoiceService::class.java).setAction(STOP), flags)
        val open = PendingIntent.getActivity(this, ID, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_phoneuse)
            .setContentTitle("Luimas · Voice")
            .setContentText(label).setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "End voice", stop).build()).build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == STOP || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            end()
            return START_NOT_STICKY
        }
        if (active) return START_NOT_STICKY
        if (intent.getBooleanExtra("fromAssistant", false) &&
            (getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked != false ||
                getSystemService(android.os.PowerManager::class.java)?.isInteractive != true)) {
            end()
            return START_NOT_STICKY
        }
        try {
            val manager = getSystemService(NotificationManager::class.java)!!
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Voice session", NotificationManager.IMPORTANCE_LOW))
            startForeground(ID, notification("Starting"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (_: RuntimeException) {
            end("Open the app and allow microphone access")
            return START_NOT_STICKY
        }
        paused = false
        sleeping = false
        misses = 0
        transientErrors = 0
        active = true
        chat.value = intent.getLongExtra("chat", -1L).takeIf { it > 0 }
        caption.value = VoiceCaption()
        phase.value = "Starting"
        islandFailed.value = false
        scope.launch { watchIsland() }
        scope.launch {
            commandPause = AppGraph.dictationWaitNow()
            if (!active) return@launch
            tag = speechLanguageTag(AppGraph.voiceLanguageNow(), Locale.getDefault())
            val input = VoiceRecognizer(applicationContext, ::heard, ::preview, {}, {})
            mic = input
            launch {
                ReadAloud.speaking.collect { speaking ->
                    if (speaking && active) watchForStop()
                    else if (!speaking && turn == null) clearMonitor()
                }
            }
            launch {
                approving.collect { busy ->
                    if (busy) clearMonitor() else if (turn != null) watchForStop()
                }
            }
            launch { input.state.collect { micLevel.value = if (it.listening) it.level else 0f } }
            launch {
                input.state.map { it.error }.distinctUntilChanged().collect { error ->
                    if (error != null && active && monitor && error in setOf(VoiceError.NO_MATCH, VoiceError.BUSY)) restartMonitor()
                    else if (error != null && active && !monitor) {
                        caption.value = VoiceCaption()
                        if ((error == VoiceError.NETWORK || error == VoiceError.BUSY) && transientErrors < 2) {
                            // Reopen an empty session. Never resubmit a transcript after provider failure.
                            transientErrors++
                            status("Reconnecting")
                            delay(500L * transientErrors)
                            if (active && turn == null && !monitor && !ReadAloud.speaking.value) listen()
                        } else if (sleeping && error == VoiceError.NO_MATCH) {
                            delay(550)
                            listen()
                        } else if (error == VoiceError.NO_MATCH && ++misses < (if (paused) 12 else 3)) {
                            delay(500)
                            listen()
                        } else if (!paused && error == VoiceError.NO_MATCH && options.getBoolean("standby",false) && localAvailable()) {
                            sleeping = true
                            desk.reset()
                            listen()
                        } else end(error.message)
                    }
                }
            }
            launch {
                AppGraph.runner.running.collect { busy ->
                    if (busy && turn == null && active) end()
                }
            }
            if (!active) return@launch
            ReadAloud.stop()
            ReadAloud.speak(applicationContext, when (tag.substringBefore('-')) {
                "bn" -> "হ্যাঁ, বলো। কী করতে পারি তোমার জন্য?"
                "hi" -> "बताइए, क्या करूँ?"
                "ko" -> "무엇을 도와드릴까요?"
                else -> "How can I help?"
            }, tag)
            afterSpeech()
        }
        return START_NOT_STICKY
    }

    @android.annotation.SuppressLint("MissingPermission") // Start requires notification permission on Android 13+.
    private fun status(value: String) {
        phase.value = value
        getSystemService(NotificationManager::class.java)?.notify(ID, notification(value))
    }

    private suspend fun afterSpeech() {
        if (!active) return
        status("Speaking")
        val done = withTimeoutOrNull(180_000) { ReadAloud.speaking.first { !it } }
        if (done == null) ReadAloud.stop() // A failed speech engine must not end the listening session.
        delay(200)
        listen()
    }

    private fun listen() {
        if (!active) return
        if (AppGraph.runner.running.value || ReadAloud.speaking.value) return end()
        clearMonitor()
        caption.value = VoiceCaption()
        AppGraph.voiceLanguage.value?.let { tag = speechLanguageTag(it, Locale.getDefault()) }
        if (sleeping) {
            status("Standby · $wake")
            mic?.listenLocally(tag)
            return
        }
        status(if (paused) "Paused" else "Listening")
        val slow = options.getBoolean("slow",false)
        if (paused) mic?.startCommand(tag, if (slow) 22 else 10, VoiceRecognizer.SERVICE_PAUSE)
        else mic?.startCommand(tag, if (slow) 22 else 10, if (slow) maxOf(6, commandPause) else commandPause)
    }

    /** Preview is display-only. Monitor/wake recognizers never print background speech. */
    private fun preview(words: String) {
        if (active && !monitor && !sleeping && !paused && turn == null && phase.value == "Listening") {
            caption.value = VoiceCaption.command(words)
        }
    }

    private fun heard(words: String) {
        if (!active) return
        transientErrors = 0
        if (monitor) {
            when {
                isEndVoice(words) -> end()
                VoicePolicy.stop(words) && turn != null -> {
                    stoppingTask = true
                    clearMonitor()
                    ReadAloud.stop()
                    turn?.job?.cancel()
                }
                VoicePolicy.interrupt(words) && ReadAloud.speaking.value -> ReadAloud.stop()
                else -> restartMonitor()
            }
            return
        }
        if (turn != null) return
        val text = words.trim()
        val control = text.lowercase().trimEnd('.', '!', '?', '।')
        if (sleeping) {
            if (isEndVoice(text) || control in setOf("ভয়েস বন্ধ করো", "आवाज़ बंद करो")) return end()
            if (Spoken.wake(text,wake)) {
                sleeping = false
                misses = 0
                reply(when(tag.substringBefore('-')) { "bn" -> "হ্যাঁ, বলো। কী করতে পারি তোমার জন্য?"; "hi" -> "बताइए, क्या करूँ?"; else -> "How can I help?" })
            } else scope.launch { delay(200); listen() }
            return
        }
        if (control in setOf("stand by","standby","go to sleep","ঘুমিয়ে পড়ো","सो जाओ")) {
            if (!localAvailable()) return reply("On-device speech unavailable.")
            desk.reset()
            paused = false
            sleeping = true
            scope.launch { delay(200); listen() }
            return
        }
        if (VoicePolicy.action(text) == "cancel") {
            desk.reset()
            if (paused) return listen()
            return reply(when (tag.substringBefore('-')) {
                "bn" -> "বাতিল করেছি।"
                "hi" -> "रद्द कर दिया।"
                else -> "Cancelled."
            })
        }
        if (isEndVoice(text) || control in setOf("থামো","কাজ বন্ধ করো","stop", "stop voice", "ভয়েস বন্ধ করো", "आवाज़ बंद करो")) return end()
        if (control in setOf("wait", "pause", "pause voice", "একটু দাঁড়াও", "रुको")) paused = true
        if (paused || control in setOf("continue", "resume voice", "আবার শুরু করো", "जारी रखो")) {
            if (control in setOf("continue", "resume voice", "আবার শুরু করো", "जारी रखो")) paused = false
            misses = 0
            scope.launch { delay(180); listen() }
            return
        }
        misses = 0
        caption.value = VoiceCaption.command(text)
        status("Thinking")
        if (Spoken.returnToChat(text)) {
            desk.reset()
            val opened = runCatching {
                val origin = PhoneUseAccessibilityService.instance ?: this
                val id = chat.value
                if (id != null) MainActivity.open(origin, id)
                else origin.startActivity(Intent(origin, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }.isSuccess
            return reply(if (opened) "Opening Luimas." else "Couldn't open Luimas.")
        }
        scope.launch {
            val answer = try { desk.handle(text, tag) } catch(e:CancellationException) { throw e }
            catch (_:RuntimeException) { desk.reset(); "Couldn't access that control." }
            if (active) {
                if (answer != null) reply(answer)
                else submit(if (VoicePolicy.action(text) == "back") "back" else text)
            }
        }
    }

    private fun submit(text:String) {
        val next = VoiceTurn { id -> scope.launch { if (active) chat.value = id } }
        turn = next
        stoppingTask = false
        status("Working")
        if (!AppGraph.runner.send(chat.value, text, Source.APP, voiceTurn = next)) return end()
        watchForStop()
        scope.launch {
            next.job?.join()
            if (!ReadAloud.speaking.value) clearMonitor()
            if (!active) return@launch
            chat.value = next.conversation
            turn = null
            next.reply?.let { caption.value = VoiceCaption.result(com.phoneuse.app.ReadAloud.plain(it)) }
            if (stoppingTask) {
                stoppingTask = false
                reply("Stopped.")
            } else if (!next.keepListening || next.conversation == null) {
                withTimeoutOrNull(30_000) { ReadAloud.speaking.first { !it } }
                end()
            } else afterSpeech()
        }
    }

    private fun end(message: String? = null) {
        if (message != null) Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        closeSession()
        stopSelf()
    }

    private fun closeSession() {
        if (!active) return
        active = false
        RobotMotion.reset()
        mini.hide()
        clearMonitor()
        desk.reset()
        micLevel.value = 0f
        turn?.job?.cancel()
        turn = null
        scope.coroutineContext.cancelChildren()
        mic?.destroy()
        mic = null
        ReadAloud.stop()
        caption.value = VoiceCaption()
        phase.value = ""
        chat.value = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        closeSession()
        scope.cancel()
        super.onDestroy()
    }
}
