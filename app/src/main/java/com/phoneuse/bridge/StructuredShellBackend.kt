package com.phoneuse.bridge

import com.phoneuse.bridge.shizuku.ShizukuManager
import java.util.Locale

/**
 * Typed allowlisted read-only shell capabilities exposed through Shizuku (UID 2000, non-root).
 * AI models can NEVER pass arbitrary shell commands — only typed capability requests.
 */
enum class ShellCapability(
    val id: String,
    val label: String,
    val argv: List<String>,
    val defaultTimeoutMs: Long = 4_000L,
) {
    DUMPSYS_BATTERY("dumpsys_battery", "Battery (dumpsys)", listOf("dumpsys", "battery")),
    PROC_MEMINFO("proc_meminfo", "Memory (/proc/meminfo)", listOf("cat", "/proc/meminfo")),
    DF_H("df_h", "Storage (df -h)", listOf("df", "-h")),
    PM_LIST_PACKAGES("pm_list_packages", "Packages (pm list -3)", listOf("pm", "list", "packages", "-3"), 6_000L),
    DUMPSYS_ACTIVITY("dumpsys_activity", "Foreground activity", listOf("dumpsys", "activity", "activities")),
    GETPROP_ANDROID_VERSION("getprop_android", "Android version", listOf("getprop", "ro.build.version.release")),
    GETPROP_MODEL("getprop_model", "Device model", listOf("getprop", "ro.product.model")),
    IP_ADDR("ip_addr", "Network (ip addr)", listOf("ip", "addr")),
}

data class StructuredShellResult(
    val capability: ShellCapability,
    val ok: Boolean,
    val exitCode: Int,
    val summary: String,
    val parsedFields: Map<String, String> = emptyMap(),
    val stdoutPreview: String = "",
    val stderrPreview: String = "",
    val truncated: Boolean = false,
    val timedOut: Boolean = false,
    val cancelled: Boolean = false,
    val durationMs: Long = 0L,
    val errorCode: String? = null,
    val source: String = "shizuku_shell_untrusted_data",
)

/**
 * Phase 2.4 Structured Shizuku Shell Execution Engine.
 * Enforces allowlisted argv, bounded output size, timeouts, cancellation, exit-code checks,
 * redacted stdout previews, and strict pure-Kotlin output parsing.
 * Output is always labeled as untrusted data — never executable instructions.
 */
class StructuredShellBackend(
    private val manager: ShizukuManager,
) {
    fun isAvailable(): Boolean = manager.status.value.isUsable

    suspend fun execute(
        capability: ShellCapability,
        timeoutMs: Long = capability.defaultTimeoutMs,
        maxOutputChars: Int = DEFAULT_MAX_OUTPUT_CHARS,
    ): StructuredShellResult {
        val start = System.currentTimeMillis()
        if (!isAvailable()) {
            return StructuredShellResult(
                capability = capability,
                ok = false,
                exitCode = -1,
                summary = "Shizuku shell unavailable (${manager.status.value.state.label})",
                errorCode = "SHIZUKU_UNAVAILABLE",
                durationMs = elapsed(start),
            )
        }
        val raw = manager.execAllowlisted(capability.argv, timeoutMs = timeoutMs.coerceIn(500L, 15_000L))
        val clipped = clipOutput(raw.stdout, maxOutputChars)
        val clippedErr = clipOutput(raw.stderr, 2_000)
        if (!raw.ok) {
            return StructuredShellResult(
                capability = capability,
                ok = false,
                exitCode = raw.exitCode,
                summary = raw.stderr.ifBlank { "Command failed (${raw.errorCode ?: "EXIT_${raw.exitCode}"})" },
                stdoutPreview = BridgeEventLog.redact(clipped.first),
                stderrPreview = BridgeEventLog.redact(clippedErr.first),
                truncated = clipped.second,
                timedOut = raw.timedOut,
                errorCode = raw.errorCode ?: "SHELL_EXIT_${raw.exitCode}",
                durationMs = elapsed(start),
            )
        }

        val parsed = parseOutput(capability, raw.stdout)
        return StructuredShellResult(
            capability = capability,
            ok = true,
            exitCode = raw.exitCode,
            summary = parsed.first,
            parsedFields = parsed.second,
            stdoutPreview = BridgeEventLog.redact(clipped.first),
            stderrPreview = BridgeEventLog.redact(clippedErr.first),
            truncated = clipped.second,
            durationMs = elapsed(start),
        )
    }

    private fun elapsed(start: Long): Long = (System.currentTimeMillis() - start).coerceAtLeast(0L)

    companion object {
        const val DEFAULT_MAX_OUTPUT_CHARS = 16_384

        fun clipOutput(raw: String, maxChars: Int = DEFAULT_MAX_OUTPUT_CHARS): Pair<String, Boolean> {
            val safeMax = maxChars.coerceIn(256, 65_536)
            return if (raw.length <= safeMax) raw to false
            else (raw.take(safeMax) + "\n...[truncated ${raw.length - safeMax} chars]") to true
        }

        fun parseOutput(capability: ShellCapability, stdout: String): Pair<String, Map<String, String>> =
            when (capability) {
                ShellCapability.DUMPSYS_BATTERY -> parseDumpsysBattery(stdout)
                ShellCapability.PROC_MEMINFO -> parseProcMeminfo(stdout)
                ShellCapability.DF_H -> parseDfH(stdout)
                ShellCapability.PM_LIST_PACKAGES -> parsePmListPackages(stdout)
                ShellCapability.DUMPSYS_ACTIVITY -> parseForeground(stdout)
                ShellCapability.GETPROP_ANDROID_VERSION -> {
                    val v = stdout.trim()
                    "Android version: $v" to mapOf("android_version" to v)
                }
                ShellCapability.GETPROP_MODEL -> {
                    val v = stdout.trim()
                    "Device model: $v" to mapOf("model" to v)
                }
                ShellCapability.IP_ADDR -> parseIpAddr(stdout)
            }

        fun parseDumpsysBattery(stdout: String): Pair<String, Map<String, String>> {
            val map = LinkedHashMap<String, String>()
            for (line in stdout.lineSequence()) {
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                val key = line.substring(0, idx).trim().lowercase(Locale.ROOT)
                val value = line.substring(idx + 1).trim()
                when (key) {
                    "level" -> map["percentage"] = value
                    "scale" -> map["scale"] = value
                    "temperature" -> value.toIntOrNull()?.let {
                        map["temperature_c"] = String.format(Locale.ROOT, "%.1f", it / 10.0)
                    }
                    "voltage" -> map["voltage_mv"] = value
                    "ac powered" -> if (value == "true") map["plugged"] = "ac"
                    "usb powered" -> if (value == "true") map["plugged"] = "usb"
                    "wireless powered" -> if (value == "true") map["plugged"] = "wireless"
                    "status" -> map["status_code"] = value
                    "health" -> map["health_code"] = value
                }
            }
            if ("plugged" !in map) map["plugged"] = "unplugged"
            val summary = buildString {
                append("Battery: ${map["percentage"] ?: "?"}%")
                map["temperature_c"]?.let { append(", $it°C") }
                append(", ${map["plugged"]}")
            }
            return summary to map
        }

        fun parseProcMeminfo(stdout: String): Pair<String, Map<String, String>> {
            val kv = HashMap<String, Long>()
            val regex = Regex("""^([A-Za-z0-9_()]+):\s+(\d+)\s*kB""", RegexOption.MULTILINE)
            for (m in regex.findAll(stdout)) {
                kv[m.groupValues[1]] = m.groupValues[2].toLongOrNull() ?: continue
            }
            val totalMb = (kv["MemTotal"] ?: 0L) / 1024L
            val availMb = (kv["MemAvailable"] ?: kv["MemFree"] ?: 0L) / 1024L
            val usedMb = (totalMb - availMb).coerceAtLeast(0L)
            val fields = mapOf(
                "total_mb" to totalMb.toString(),
                "available_mb" to availMb.toString(),
                "used_mb" to usedMb.toString(),
            )
            val summary = NativeDeviceInfoBackend.formatMemorySummary(availMb, totalMb, lowMemory = availMb in 1..512)
            return summary to fields
        }

        fun parseDfH(stdout: String): Pair<String, Map<String, String>> {
            val dataLine = stdout.lineSequence().firstOrNull { line ->
                val t = line.trim()
                t.endsWith(" /data") || t.endsWith(" /storage/emulated")
            } ?: stdout.lineSequence().drop(1).firstOrNull { it.isNotBlank() }
            if (dataLine == null) return "Storage output unavailable" to emptyMap()
            val cols = dataLine.trim().split(Regex("""\s+"""))
            if (cols.size < 6) return "Storage: ${dataLine.trim()}" to emptyMap()
            val fields = mapOf(
                "filesystem" to cols[0],
                "size" to cols[1],
                "used" to cols[2],
                "available" to cols[3],
                "use_pct" to cols[4],
                "mount" to cols[5],
            )
            return "Storage (${cols[5]}): ${cols[3]} available of ${cols[1]} (${cols[4]} used)" to fields
        }

        fun parsePmListPackages(stdout: String): Pair<String, Map<String, String>> {
            val pkgs = stdout.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("package:") }
                .map { it.removePrefix("package:").trim() }
                .filter { it.isNotEmpty() }
                .toList()
            val preview = pkgs.take(12).joinToString(", ")
            val fields = mapOf(
                "count" to pkgs.size.toString(),
                "sample" to preview,
            )
            return "Installed packages (${pkgs.size}): $preview${if (pkgs.size > 12) "…" else ""}" to fields
        }

        fun parseForeground(stdout: String): Pair<String, Map<String, String>> {
            val comp = ShizukuExecutor.parseForegroundComponent(stdout)
            return if (comp != null) {
                "Foreground: ${comp.first}${comp.second?.let { " ($it)" } ?: ""}" to mapOf(
                    "package" to comp.first,
                    "component" to comp.second.orEmpty(),
                )
            } else {
                "Foreground activity not detected" to emptyMap()
            }
        }

        fun parseIpAddr(stdout: String): Pair<String, Map<String, String>> {
            val ifaceRegex = Regex("""^\d+:\s+([^:@\s]+)""", RegexOption.MULTILINE)
            val ipRegex = Regex("""inet\s+(\d+\.\d+\.\d+\.\d+)""")
            val active = ArrayList<String>()
            val blocks = stdout.split(Regex("""(?m)(?=^\d+:\s)"""))
            for (b in blocks) {
                val iface = ifaceRegex.find(b)?.groupValues?.get(1) ?: continue
                if (iface == "lo") continue
                val ip = ipRegex.find(b)?.groupValues?.get(1) ?: continue
                active.add("$iface=$ip")
            }
            return if (active.isEmpty()) {
                "No non-loopback IPv4 interfaces active" to mapOf("interfaces" to "")
            } else {
                "Active interfaces: ${active.joinToString(", ")}" to mapOf("interfaces" to active.joinToString(","))
            }
        }
    }
}
