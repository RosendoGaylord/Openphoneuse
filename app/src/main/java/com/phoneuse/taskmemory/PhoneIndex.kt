package com.phoneuse.taskmemory

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserHandle
import android.provider.Settings
import android.speech.SpeechRecognizer
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

internal data class LaunchEntry(val label: String, val pkg: String) {
    val key = OpenCommand.normalize(label)
}

internal class AppCatalog(val apps: List<LaunchEntry>) {
    private val names = apps.groupBy { it.key }.mapValues { (_, entries) -> entries.map { it.pkg }.distinct() }
    val packages = apps.distinctBy { it.pkg }
    fun matches(key: String) = names[key].orEmpty()
}

/** Process-local catalog. Only explicitly assigned voice names are persisted. */
internal object PhoneIndex {
    val catalog = MutableStateFlow<AppCatalog?>(null)
    val error = MutableStateFlow(false)
    private var locale = ""
    private var callback: LauncherApps.Callback? = null
    private fun aliases(context: Context) = context.getSharedPreferences("voice_app_names", Context.MODE_PRIVATE)

    fun start(context: Context, scope: CoroutineScope) {
        if (callback != null) return
        val app = context.applicationContext
        fun update() { scope.launch(Dispatchers.IO) { scan(app, true) } }
        val listener = object : LauncherApps.Callback() {
            override fun onPackageAdded(packageName: String, user: UserHandle) = update()
            override fun onPackageRemoved(packageName: String, user: UserHandle) {
                if (user == android.os.Process.myUserHandle()) aliases(app).edit().remove(packageName).apply()
                update()
            }
            override fun onPackageChanged(packageName: String, user: UserHandle) = update()
            override fun onPackagesAvailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) = update()
            override fun onPackagesUnavailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) = update()
        }
        runCatching {
            app.getSystemService(LauncherApps::class.java)?.registerCallback(listener)
            callback = listener
        }
        update()
    }

    @Synchronized fun scan(context: Context, force: Boolean = false): AppCatalog? {
        val language = context.resources.configuration.locales.toLanguageTags()
        if (!force && language == locale && catalog.value != null) return catalog.value
        return try {
            val pm = context.packageManager
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(launcher, 0).mapNotNull { info ->
                val activity = info.activityInfo ?: return@mapNotNull null
                if (!activity.exported || !activity.enabled || !activity.applicationInfo.enabled) return@mapNotNull null
                val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrNull()
                if (label.isNullOrBlank()) null else LaunchEntry(label, activity.packageName)
            }.distinct().sortedBy { it.label.lowercase() }
            locale = language
            error.value = false
            AppCatalog(apps).also { catalog.value = it }
        } catch (_: RuntimeException) {
            error.value = true
            catalog.value = null
            null
        }
    }

    fun alias(context: Context, pkg: String) = aliases(context).getString(pkg, "").orEmpty()
    fun assign(context: Context, pkg: String, raw: String): Boolean {
        val prefs = aliases(context)
        val name = raw.trim()
        if (name.isEmpty()) {
            prefs.edit().remove(pkg).apply()
            return true
        }
        val key = OpenCommand.normalize(name)
        if (key.length !in 2..32 || key == "settings" || OpenCommand.parse("open $name") != key) return false
        if (catalog.value?.matches(key)?.isEmpty() != true) return false
        if (prefs.all.any { (p, v) -> p != pkg && v is String && OpenCommand.normalize(v) == key }) return false
        prefs.edit().putString(pkg, name).apply()
        return true
    }

    fun customTarget(context: Context, key: String, catalog: AppCatalog): String? {
        val pkg = aliases(context).all.entries.singleOrNull {
            val value = it.value
            value is String && OpenCommand.normalize(value) == key
        }?.key ?: return null
        return pkg.takeIf { p -> catalog.packages.any { it.pkg == p } }
    }

    fun capabilities(context: Context): String {
        val pm = context.packageManager
        fun state(ok: Boolean) = if (ok) "On" else "Off"
        val mic = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val local = Build.VERSION.SDK_INT >= 31 && runCatching {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        }.getOrDefault(false)
        return listOf(
            "Android " + Build.VERSION.RELEASE,
            "Microphone permission · " + state(mic),
            "Accessibility · " + state(PhoneUseAccessibilityService.connected.value),
            "Brightness access · " + state(Settings.System.canWrite(context)),
            "Flashlight · " + if (pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) "Available" else "Unavailable",
            "On-device speech engine · " + if (local) "Available" else "Unavailable"
        ).joinToString("\n")
    }
}
