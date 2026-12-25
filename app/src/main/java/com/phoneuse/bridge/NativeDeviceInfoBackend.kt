package com.phoneuse.bridge

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import java.util.Locale

data class DeviceInfoResult(
    val capability: String,
    val ok: Boolean,
    val source: String, // e.g. "native_android_api"
    val summary: String,
    val fields: Map<String, String> = emptyMap(),
    val errorCode: String? = null,
    val durationMs: Long = 0L,
)

/**
 * Phase 2.4 Native Android API information backend.
 * Retrieves structured device telemetry directly via supported Android APIs in milliseconds
 * with ZERO external AI cycles and ZERO expensive Shizuku/UIAutomator dumps.
 */
class NativeDeviceInfoBackend(
    private val context: Context,
    private val appResolver: BridgeAppResolver = BridgeAppResolver(context),
) {
    fun isAvailable(): Boolean = true

    fun getBatteryInfo(): DeviceInfoResult {
        val start = System.currentTimeMillis()
        return try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return DeviceInfoResult("get_battery_info", false, SOURCE, "Battery sticky intent unavailable", errorCode = "BATTERY_UNAVAILABLE", durationMs = elapsed(start))
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val statusInt = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            val pluggedInt = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            val healthInt = intent.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)
            val voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)

            val parsed = parseBatteryExtras(level, scale, statusInt, pluggedInt, tempTenths, healthInt, voltageMv)
            DeviceInfoResult(
                capability = "get_battery_info",
                ok = true,
                source = SOURCE,
                summary = parsed.summary,
                fields = parsed.fields,
                durationMs = elapsed(start),
            )
        } catch (t: Throwable) {
            DeviceInfoResult("get_battery_info", false, SOURCE, "Battery read failed: ${t.message}", errorCode = "BATTERY_ERROR", durationMs = elapsed(start))
        }
    }

    fun getMemoryInfo(): DeviceInfoResult {
        val start = System.currentTimeMillis()
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return DeviceInfoResult("get_memory_info", false, SOURCE, "ActivityManager unavailable", errorCode = "AM_UNAVAILABLE", durationMs = elapsed(start))
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val totalMb = mi.totalMem / (1024L * 1024L)
            val availMb = mi.availMem / (1024L * 1024L)
            val usedMb = (totalMb - availMb).coerceAtLeast(0L)
            val summary = formatMemorySummary(availMb, totalMb, mi.lowMemory)
            DeviceInfoResult(
                capability = "get_memory_info",
                ok = true,
                source = SOURCE,
                summary = summary,
                fields = mapOf(
                    "total_mb" to totalMb.toString(),
                    "available_mb" to availMb.toString(),
                    "used_mb" to usedMb.toString(),
                    "low_memory" to mi.lowMemory.toString(),
                ),
                durationMs = elapsed(start),
            )
        } catch (t: Throwable) {
            DeviceInfoResult("get_memory_info", false, SOURCE, "Memory read failed: ${t.message}", errorCode = "MEMORY_ERROR", durationMs = elapsed(start))
        }
    }

    fun getStorageInfo(): DeviceInfoResult {
        val start = System.currentTimeMillis()
        return try {
            val stat = StatFs(Environment.getDataDirectory().path)
            val totalBytes = stat.totalBytes
            val availBytes = stat.availableBytes
            val totalGb = totalBytes / (1024.0 * 1024.0 * 1024.0)
            val availGb = availBytes / (1024.0 * 1024.0 * 1024.0)
            val usedGb = (totalGb - availGb).coerceAtLeast(0.0)
            val summary = formatStorageSummary(availGb, totalGb)
            DeviceInfoResult(
                capability = "get_storage_info",
                ok = true,
                source = SOURCE,
                summary = summary,
                fields = mapOf(
                    "total_gb" to String.format(Locale.ROOT, "%.2f", totalGb),
                    "available_gb" to String.format(Locale.ROOT, "%.2f", availGb),
                    "used_gb" to String.format(Locale.ROOT, "%.2f", usedGb),
                    "total_bytes" to totalBytes.toString(),
                    "available_bytes" to availBytes.toString(),
                ),
                durationMs = elapsed(start),
            )
        } catch (t: Throwable) {
            DeviceInfoResult("get_storage_info", false, SOURCE, "Storage read failed: ${t.message}", errorCode = "STORAGE_ERROR", durationMs = elapsed(start))
        }
    }

    fun getDeviceInfo(): DeviceInfoResult {
        val start = System.currentTimeMillis()
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val model = Build.MODEL.orEmpty()
        val androidRelease = Build.VERSION.RELEASE.orEmpty()
        val sdkInt = Build.VERSION.SDK_INT
        val summary = "$manufacturer $model running Android $androidRelease (API $sdkInt)".trim()
        return DeviceInfoResult(
            capability = "get_device_info",
            ok = true,
            source = SOURCE,
            summary = summary,
            fields = mapOf(
                "manufacturer" to manufacturer,
                "model" to model,
                "device" to Build.DEVICE.orEmpty(),
                "android_version" to androidRelease,
                "sdk_int" to sdkInt.toString(),
            ),
            durationMs = elapsed(start),
        )
    }

    fun getNetworkInfo(): DeviceInfoResult {
        val start = System.currentTimeMillis()
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return DeviceInfoResult("get_network_info", false, SOURCE, "ConnectivityManager unavailable", errorCode = "CM_UNAVAILABLE", durationMs = elapsed(start))
            val active = cm.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            if (caps == null) {
                return DeviceInfoResult(
                    capability = "get_network_info",
                    ok = true,
                    source = SOURCE,
                    summary = "No active network connection",
                    fields = mapOf("connected" to "false", "transport" to "none"),
                    durationMs = elapsed(start),
                )
            }
            val transport = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                else -> "other"
            }
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            DeviceInfoResult(
                capability = "get_network_info",
                ok = true,
                source = SOURCE,
                summary = "Connected via $transport (internet=$internet, validated=$validated)",
                fields = mapOf(
                    "connected" to "true",
                    "transport" to transport,
                    "internet" to internet.toString(),
                    "validated" to validated.toString(),
                ),
                durationMs = elapsed(start),
            )
        } catch (t: Throwable) {
            DeviceInfoResult("get_network_info", false, SOURCE, "Network read failed: ${t.message}", errorCode = "NETWORK_ERROR", durationMs = elapsed(start))
        }
    }

    fun resolveInstalledApp(query: String): DeviceInfoResult {
        val start = System.currentTimeMillis()
        return when (val res = appResolver.resolve(query)) {
            is AppResolveResult.Exact -> DeviceInfoResult(
                capability = "resolve_installed_app",
                ok = true,
                source = SOURCE,
                summary = "Resolved '$query' to ${res.app.label} (${res.app.packageName})",
                fields = mapOf(
                    "query" to query,
                    "label" to res.app.label,
                    "package" to res.app.packageName,
                    "match" to "exact",
                ),
                durationMs = elapsed(start),
            )
            is AppResolveResult.Ambiguous -> DeviceInfoResult(
                capability = "resolve_installed_app",
                ok = true,
                source = SOURCE,
                summary = "Multiple apps match '$query': ${res.candidates.joinToString { "${it.label} (${it.packageName})" }}",
                fields = mapOf(
                    "query" to query,
                    "match" to "ambiguous",
                    "candidates" to res.candidates.joinToString(",") { it.packageName },
                ),
                durationMs = elapsed(start),
            )
            is AppResolveResult.NotFound -> DeviceInfoResult(
                capability = "resolve_installed_app",
                ok = false,
                source = SOURCE,
                summary = "No installed app matched '$query'",
                fields = mapOf("query" to query, "match" to "none"),
                errorCode = "APP_NOT_FOUND",
                durationMs = elapsed(start),
            )
        }
    }

    private fun elapsed(start: Long): Long = (System.currentTimeMillis() - start).coerceAtLeast(0L)

    companion object {
        const val SOURCE = "native_android_api"

        data class ParsedBattery(val summary: String, val fields: Map<String, String>)

        fun parseBatteryExtras(
            level: Int,
            scale: Int,
            statusInt: Int,
            pluggedInt: Int,
            tempTenthsC: Int,
            healthInt: Int,
            voltageMv: Int,
        ): ParsedBattery {
            val pct = if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else -1
            val charging = statusInt == BatteryManager.BATTERY_STATUS_CHARGING ||
                statusInt == BatteryManager.BATTERY_STATUS_FULL
            val statusLabel = when (statusInt) {
                BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
                BatteryManager.BATTERY_STATUS_FULL -> "full"
                BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
                BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
                else -> "unknown"
            }
            val pluggedLabel = when (pluggedInt) {
                BatteryManager.BATTERY_PLUGGED_AC -> "ac"
                BatteryManager.BATTERY_PLUGGED_USB -> "usb"
                BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
                else -> "unplugged"
            }
            val healthLabel = when (healthInt) {
                BatteryManager.BATTERY_HEALTH_GOOD -> "good"
                BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
                BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
                BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over_voltage"
                BatteryManager.BATTERY_HEALTH_COLD -> "cold"
                else -> "unknown"
            }
            val fields = LinkedHashMap<String, String>()
            if (pct >= 0) fields["percentage"] = pct.toString()
            fields["charging"] = charging.toString()
            fields["status"] = statusLabel
            fields["plugged"] = pluggedLabel
            fields["health"] = healthLabel
            if (tempTenthsC != Int.MIN_VALUE) {
                fields["temperature_c"] = String.format(Locale.ROOT, "%.1f", tempTenthsC / 10.0)
            }
            if (voltageMv > 0) fields["voltage_mv"] = voltageMv.toString()

            val parts = ArrayList<String>()
            if (pct >= 0) parts.add("Battery is $pct%") else parts.add("Battery percentage unavailable")
            parts.add(if (charging) "$statusLabel ($pluggedLabel)" else statusLabel)
            fields["temperature_c"]?.let { parts.add("$it°C") }
            if (healthLabel != "unknown") parts.add("health: $healthLabel")
            return ParsedBattery(parts.joinToString(", "), fields)
        }

        fun formatMemorySummary(availMb: Long, totalMb: Long, lowMemory: Boolean): String {
            val availGb = availMb / 1024.0
            val totalGb = totalMb / 1024.0
            val base = String.format(Locale.ROOT, "RAM: %.1f GB available of %.1f GB total", availGb, totalGb)
            return if (lowMemory) "$base (low memory warning)" else base
        }

        fun formatStorageSummary(availGb: Double, totalGb: Double): String =
            String.format(Locale.ROOT, "Storage: %.1f GB available of %.1f GB total", availGb, totalGb)
    }
}
