package com.phoneuse.capabilities

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.AlarmClock
import android.provider.Settings
import android.view.KeyEvent
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class SettingActionResult(
    val ok: Boolean,
    val detail: String,
    val valuePercent: Int? = null,
)

/**
 * Hardware & Android system settings hub (non-root friendly):
 * Flashlight/Torch, Volume, Brightness, Do Not Disturb, Auto-Rotate, Alarms, Timers,
 * Media Playback keys, Quick Panels (Wi-Fi/Bluetooth/Internet/Location/Battery/Display),
 * and live Battery/Audio snapshot.
 *
 * Ported cleanly from DeepX Jarvis `SystemSettingsHub.kt`.
 */
object SystemSettingsHub {
    @Volatile
    private var torchEnabledState: Boolean = false
    private val torchRegistered = AtomicBoolean(false)
    private val torchHandler by lazy {
        val ht = HandlerThread("LuimasTorchCb").apply { start() }
        Handler(ht.looper)
    }

    private fun ensureTorchCallback(context: Context) {
        if (torchRegistered.get()) return
        runCatching {
            val cm = context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
            if (!torchRegistered.compareAndSet(false, true)) return
            cm.registerTorchCallback(
                object : CameraManager.TorchCallback() {
                    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                        torchEnabledState = enabled
                    }
                },
                torchHandler,
            )
        }.onFailure { torchRegistered.set(false) }
    }

    fun setFlashlight(context: Context, enabled: Boolean? = null): SettingActionResult {
        ensureTorchCallback(context)
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return SettingActionResult(false, "Camera torch service unavailable.")
        val id = runCatching {
            cm.cameraIdList.firstOrNull { cid ->
                val ch = cm.getCameraCharacteristics(cid)
                ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull { cid ->
                cm.getCameraCharacteristics(cid).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }.getOrNull() ?: return SettingActionResult(false, "No hardware flashlight found.")
        val next = enabled ?: !torchEnabledState
        return runCatching {
            cm.setTorchMode(id, next)
            torchEnabledState = next
            SettingActionResult(true, if (next) "Flashlight turned ON." else "Flashlight turned OFF.")
        }.getOrElse { SettingActionResult(false, "Could not toggle flashlight right now.") }
    }

    fun setVolume(context: Context, streamName: String = "media", percent: Int): SettingActionResult {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return SettingActionResult(false, "Audio service unavailable.")
        val stream = when (streamName.trim().lowercase(Locale.ROOT)) {
            "ring", "ringer", "call" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "notification", "notif" -> AudioManager.STREAM_NOTIFICATION
            else -> AudioManager.STREAM_MUSIC
        }
        val safePct = percent.coerceIn(0, 100)
        val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
        val idx = ((safePct / 100f) * max).toInt().coerceIn(0, max)
        return runCatching {
            am.setStreamVolume(stream, idx, AudioManager.FLAG_SHOW_UI)
            SettingActionResult(true, "${streamName.ifBlank { "media" }} volume set to $safePct%.", safePct)
        }.getOrElse { SettingActionResult(false, "Could not change volume: ${it.message}") }
    }

    fun setBrightness(context: Context, percent: Int): SettingActionResult {
        val safePct = percent.coerceIn(5, 100)
        if (!Settings.System.canWrite(context)) {
            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                data = android.net.Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
            return SettingActionResult(false, "Opened Write Settings permission — allow it to adjust brightness.")
        }
        val value = ((safePct / 100f) * 255f).toInt().coerceIn(5, 255)
        return runCatching {
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)
            SettingActionResult(true, "Brightness set to $safePct%.", safePct)
        }.getOrElse { SettingActionResult(false, "Could not set brightness: ${it.message}") }
    }

    fun setAutoRotate(context: Context, enabled: Boolean): SettingActionResult {
        if (!Settings.System.canWrite(context)) {
            return SettingActionResult(false, "Grant 'Modify system settings' permission to toggle Auto-Rotate.")
        }
        return runCatching {
            Settings.System.putInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, if (enabled) 1 else 0)
            SettingActionResult(true, if (enabled) "Auto-rotate ON." else "Auto-rotate OFF.")
        }.getOrElse { SettingActionResult(false, "Could not toggle auto-rotate.") }
    }

    fun setDnd(context: Context, enabled: Boolean): SettingActionResult {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return SettingActionResult(false, "Notification service unavailable.")
        if (!nm.isNotificationPolicyAccessGranted) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            return SettingActionResult(false, "Opened Do Not Disturb access settings — enable Luimas to control DND.")
        }
        return runCatching {
            nm.setInterruptionFilter(
                if (enabled) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL,
            )
            SettingActionResult(true, if (enabled) "Do Not Disturb ON." else "Do Not Disturb OFF.")
        }.getOrElse { SettingActionResult(false, "Could not change Do Not Disturb.") }
    }

    fun setTimer(context: Context, durationSeconds: Int, label: String? = null): SettingActionResult {
        val safeSec = durationSeconds.coerceIn(1, 86_400)
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, safeSec)
            if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label.trim())
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val ok = runCatching { context.startActivity(intent); true }.getOrDefault(false)
        return SettingActionResult(ok, if (ok) "Timer started for ${safeSec}s." else "No Clock app found.")
    }

    fun setAlarm(context: Context, hour24: Int, minute: Int, label: String? = null): SettingActionResult {
        val h = hour24.coerceIn(0, 23)
        val m = minute.coerceIn(0, 59)
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, h)
            putExtra(AlarmClock.EXTRA_MINUTES, m)
            if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label.trim())
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val ok = runCatching { context.startActivity(intent); true }.getOrDefault(false)
        return SettingActionResult(ok, if (ok) "Alarm set for %02d:%02d.".format(Locale.ROOT, h, m) else "No Clock app found.")
    }

    fun mediaControl(context: Context, action: String): SettingActionResult {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return SettingActionResult(false, "Audio service unavailable.")
        val code = when (action.trim().lowercase(Locale.ROOT)) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "toggle", "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next", "skip" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "prev", "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return SettingActionResult(false, "Unknown media action '$action'.")
        }
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        return SettingActionResult(true, "Media $action sent.")
    }

    fun openPanel(context: Context, panel: String): SettingActionResult {
        val action = when (panel.trim().lowercase(Locale.ROOT)) {
            "wifi", "wi-fi" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_WIFI else Settings.ACTION_WIFI_SETTINGS
            "internet", "data", "mobile_data" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_WIRELESS_SETTINGS
            "volume", "sound" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_VOLUME else Settings.ACTION_SOUND_SETTINGS
            "bluetooth", "bt" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display", "brightness" -> Settings.ACTION_DISPLAY_SETTINGS
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "location", "gps" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        val ok = runCatching {
            context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
        return SettingActionResult(ok, if (ok) "Opened $panel panel." else "Could not open $panel panel.")
    }

    fun dispatchUnified(context: Context, action: String, value: String = "", extra: String = ""): SettingActionResult {
        val norm = action.trim().lowercase(Locale.ROOT)
        val boolVal = when (value.trim().lowercase(Locale.ROOT)) {
            "on", "true", "1", "enable", "yes" -> true
            "off", "false", "0", "disable", "no" -> false
            else -> null
        }
        return when (norm) {
            "flashlight", "torch" -> setFlashlight(context, boolVal)
            "volume" -> setVolume(context, extra.ifBlank { "media" }, value.toIntOrNull() ?: 50)
            "brightness" -> setBrightness(context, value.toIntOrNull() ?: 60)
            "dnd", "do_not_disturb" -> setDnd(context, boolVal ?: true)
            "rotate", "auto_rotate" -> setAutoRotate(context, boolVal ?: true)
            "timer" -> setTimer(context, value.toIntOrNull() ?: 60, extra.ifBlank { null })
            "alarm" -> {
                val parts = value.split(":")
                val h = parts.getOrNull(0)?.toIntOrNull() ?: 7
                val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
                setAlarm(context, h, m, extra.ifBlank { null })
            }
            "media" -> mediaControl(context, value.ifBlank { "toggle" })
            "panel", "wifi", "bluetooth", "internet", "location", "battery", "display" ->
                openPanel(context, if (norm == "panel") value.ifBlank { "settings" } else norm)
            "status" -> {
                val bm = context.getSystemService(BatteryManager::class.java)
                val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
                SettingActionResult(true, "Battery $pct%, Flashlight ${if (isTorchKnownOn()) "ON" else "OFF"}.", pct)
            }
            else -> SettingActionResult(false, "Unknown setting action '$action'.")
        }
    }

    private fun isTorchKnownOn(): Boolean = torchEnabledState
}
