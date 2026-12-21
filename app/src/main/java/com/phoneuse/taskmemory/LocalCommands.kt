package com.phoneuse.taskmemory

import android.content.Context
import android.accessibilityservice.AccessibilityService
import com.phoneuse.service.PhoneUseAccessibilityService
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.phoneuse.phone.AndroidControlsSource
import com.phoneuse.phone.ControlsTool
import com.phoneuse.phone.TorchResult
import com.phoneuse.phone.VolumeStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

internal class LocalCommands(private val context: Context) {
    private val memory by lazy { LocalTaskMemory(context) }
    private val controls = AndroidControlsSource(context)

    private fun window(service: AccessibilityService): WindowState? {
        val root = service.rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString() ?: return null
        val ime = service.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        return WindowState(pkg, root.windowId, ime)
    }

    suspend fun execute(task: OfflineTaskResolver.Match, remember: Boolean, language: String?): LocalResult {
        fun failed(message: String): LocalResult {
            com.phoneuse.voice.RobotMotion.show(com.phoneuse.voice.RobotAction.ERROR)
            return LocalResult(message, false)
        }
        fun say(en: String, hi: String, bn: String) = when (language?.substringBefore('-')) {
            "hi" -> hi
            "bn" -> bn
            else -> en
        }
        val failure = say("I couldn't verify the change.", "बदलाव की पुष्टि नहीं हुई।", "পরিবর্তন নিশ্চিত করতে পারিনি।")
        val intent = task.intent
        val executor = when (intent) {
            "back" -> "native_back"
            "flashlight_on", "flashlight_off", "flashlight_status" -> "native_flashlight"
            "volume_set" -> "native_audio"
            "brightness_read", "brightness_set" -> "native_brightness"
            else -> return failed(failure)
        }
        // The allowlist fixes the executor. A saved entry can never override it.
        val answer = try {
            when (executor) {
                "native_back" -> {
                    val service = PhoneUseAccessibilityService.instance
                        ?: return failed(say("Enable Accessibility first.", "पहले एक्सेसिबिलिटी चालू करें।", "আগে Accessibility চালু করো।"))
                    val before = window(service)
                    if (!service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) return failed(failure)
                    if (before == null) return failed(failure)
                    val after = stableObservation(1200) {
                        window(service)?.takeIf { before.backEffect(it) != null }
                    } ?: return failed(failure)
                    if (before.backEffect(after) == BackEffect.KEYBOARD) {
                        return LocalResult(say("Keyboard closed.", "कीबोर्ड बंद हुआ।", "কিবোর্ড বন্ধ হয়েছে।"), false)
                    }
                    say("Window changed.", "विंडो बदल गई।", "উইন্ডো বদলেছে।")
                }
                "native_flashlight" -> {
                    val wanted = when (intent) {
                        "flashlight_on" -> true
                        "flashlight_off" -> false
                        else -> null
                    }
                    if (wanted != null && controls.torch(wanted) != TorchResult.DONE) return failed(failure)
                    val on = torchState(wanted) ?: return failed(failure)
                    if (on) say("Flashlight is on.", "टॉर्च चालू है।", "ফ্ল্যাশলাইট জ্বলছে।")
                    else say("Flashlight is off.", "टॉर्च बंद है।", "ফ্ল্যাশলাইট বন্ধ আছে।")
                }
                "native_audio" -> {
                    val stream = VolumeStream.MEDIA
                    val max = controls.maxVolume(stream)
                    if (max <= 0 || controls.volumeFixed()) return failed(failure)
                    val wanted = ControlsTool.level(task.argument ?: return failed(failure), max)
                    controls.setVolume(stream, wanted)
                    val actual = controls.volume(stream)
                    if (actual != wanted) return failed(failure)
                    val p = ControlsTool.percentOf(actual, max)
                    say("Media volume is $p%.", "मीडिया वॉल्यूम $p% है।", "মিডিয়া ভলিউম $p%।")
                }
                "native_brightness" -> {
                    val resolver = context.contentResolver
                    val key = Settings.System.SCREEN_BRIGHTNESS
                    if (intent == "brightness_set") {
                        if (!Settings.System.canWrite(context)) return failed(say(
                            "Allow Modify system settings for this app first.",
                            "पहले इस ऐप को सिस्टम सेटिंग बदलने की अनुमति दें।",
                            "আগে এই অ্যাপের জন্য Modify system settings অনুমতি দাও।"))
                        val value = (((task.argument ?: return failed(failure)) * 255 + 50) / 100).coerceAtLeast(1)
                        if (!Settings.System.putInt(resolver, key, value)) return failed(failure)
                        if (Settings.System.getInt(resolver, key) != value) return failed(failure)
                    }
                    val p = (Settings.System.getInt(resolver, key) * 100 + 127) / 255
                    say("Brightness setting is $p%.", "ब्राइटनेस सेटिंग $p% है।", "ব্রাইটনেস সেটিং $p%।")
                }
                else -> return failed(failure)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return failed(failure)
        }
        if (remember) memory.recordVerifiedSuccess(intent, executor)
        com.phoneuse.voice.RobotMotion.show(com.phoneuse.voice.RobotAction.DONE)
        return LocalResult(answer, true)
    }

    // Register after the request so Android reports the current state even on repeated "on".
    private suspend fun torchState(wanted: Boolean?): Boolean? {
        val manager = context.getSystemService(CameraManager::class.java) ?: return null
        val rear = manager.cameraIdList.firstOrNull {
            val c = manager.getCameraCharacteristics(it)
            c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: return null
        val result = CompletableDeferred<Boolean>()
        val callback = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                if (cameraId == rear && (wanted == null || enabled == wanted)) result.complete(enabled)
            }
        }
        manager.registerTorchCallback(callback, Handler(Looper.getMainLooper()))
        return try {
            withTimeoutOrNull(1500L) { result.await() }
        } finally {
            manager.unregisterTorchCallback(callback)
        }
    }
}
