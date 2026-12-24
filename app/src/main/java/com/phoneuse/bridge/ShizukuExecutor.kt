package com.phoneuse.bridge

import android.util.Base64
import com.phoneuse.bridge.shizuku.ShizukuManager
import kotlinx.coroutines.delay

/**
 * Optional Shizuku execution backend using official Shizuku UserService IPC.
 * Supports allowlisted operations only (wm size, uiautomator dump, screencap, input tap/swipe/keyevent,
 * am start, dumpsys window/activity). Gracefully unavailable when Shizuku isn't running or authorized.
 */
class ShizukuExecutor(private val manager: ShizukuManager) : BridgeExecutor {
    override val backend: ExecutionBackend = ExecutionBackend.SHIZUKU

    override fun isAvailable(): Boolean = manager.refreshStatus().isUsable

    override suspend fun foregroundPackage(): String? {
        val res = manager.execAllowlisted(listOf("dumpsys", "activity"), timeoutMs = 5_000L)
        if (!res.ok) return null
        return parseForegroundPackage(res.stdout)
    }

    override suspend fun readScreen(maxNodes: Int): BridgeScreenState? {
        val start = System.currentTimeMillis()
        val xmlRes = manager.execAllowlisted(listOf("uiautomator", "dump", "/dev/tty"), timeoutMs = 8_000L)
        if (!xmlRes.ok) {
            BridgeEventLog.warn("ShizukuExecutor", "uiautomator dump failed: ${xmlRes.stderr}", backend = backend)
            return null
        }
        val xml = xmlRes.stdout.substringAfter("<?xml", "").let { if (it.isEmpty()) xmlRes.stdout else "<?xml$it" }
        val pkg = Regex("""package="([^"]+)"""").find(xml)?.groupValues?.get(1) ?: foregroundPackage()
        val nodeMatches = Regex("""<node\s""").findAll(xml).count()
        val summary = summarizeXml(xml, maxNodes)
        val size = displaySize()
        BridgeEventLog.info(
            "ShizukuExecutor",
            "UI hierarchy dumped ($nodeMatches nodes, pkg=${pkg ?: "?"}) in ${System.currentTimeMillis() - start}ms",
            backend = backend,
        )
        return BridgeScreenState(
            packageName = pkg,
            displayWidth = size.first,
            displayHeight = size.second,
            nodeCount = nodeMatches,
            compressedText = summary,
            structuralHash = summary.hashCode(),
            snapshot = null,
            backend = backend,
            truncated = nodeMatches > maxNodes,
        )
    }

    override suspend fun openApp(packageName: String): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        val resolve = manager.execAllowlisted(
            listOf("cmd", "package", "resolve-activity", "--brief", packageName),
            timeoutMs = 5_000L,
        )
        if (!resolve.ok) {
            return BridgeActionOutcome(
                ok = false,
                backend = backend,
                message = resolve.stderr.ifBlank { "Unable to resolve launcher activity for $packageName" },
                errorCode = resolve.errorCode ?: "RESOLVE_FAILED",
                durationMs = System.currentTimeMillis() - start,
                transientFailure = resolve.timedOut,
            )
        }
        val component = resolve.stdout.lines().map { it.trim() }.lastOrNull { it.contains('/') }
        val launchArgv = if (component != null) {
            listOf("am", "start", "-n", component)
        } else {
            listOf("am", "start", "-a", "android.intent.action.MAIN", "-p", packageName)
        }
        val res = manager.execAllowlisted(launchArgv, timeoutMs = 6_000L)
        if (res.ok) delay(350L)
        return BridgeActionOutcome(
            ok = res.ok,
            backend = backend,
            message = if (res.ok) "Launched $packageName via Shizuku" else res.stderr.ifBlank { "am start failed" },
            errorCode = res.errorCode ?: if (res.ok) null else "LAUNCH_FAILED",
            durationMs = System.currentTimeMillis() - start,
            transientFailure = res.timedOut,
        )
    }

    override suspend fun scroll(direction: String): BridgeActionOutcome {
        val (w, h) = displaySize()
        val cx = w / 2
        val dy = (h * 0.28f).toInt()
        val dx = (w * 0.30f).toInt()
        return when (direction) {
            "down" -> swipe(cx, h / 2 + dy, cx, h / 2 - dy, 350L)
            "up" -> swipe(cx, h / 2 - dy, cx, h / 2 + dy, 350L)
            "right" -> swipe(cx + dx, h / 2, cx - dx, h / 2, 300L)
            "left" -> swipe(cx - dx, h / 2, cx + dx, h / 2, 300L)
            else -> BridgeActionOutcome(false, backend, "Invalid direction '$direction'", "INVALID_DIRECTION")
        }
    }

    override suspend fun tap(x: Int, y: Int): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        val res = manager.execAllowlisted(listOf("input", "tap", x.toString(), y.toString()), timeoutMs = 5_000L)
        return BridgeActionOutcome(
            ok = res.ok,
            backend = backend,
            message = if (res.ok) "Tapped ($x,$y) via Shizuku" else res.stderr.ifBlank { "input tap failed" },
            errorCode = res.errorCode ?: if (res.ok) null else "TAP_FAILED",
            durationMs = System.currentTimeMillis() - start,
            transientFailure = res.timedOut,
        )
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        val dur = durationMs.coerceIn(50L, 5_000L)
        val res = manager.execAllowlisted(
            listOf("input", "swipe", x1.toString(), y1.toString(), x2.toString(), y2.toString(), dur.toString()),
            timeoutMs = dur + 4_000L,
        )
        return BridgeActionOutcome(
            ok = res.ok,
            backend = backend,
            message = if (res.ok) "Swiped ($x1,$y1)->($x2,$y2) via Shizuku" else res.stderr.ifBlank { "input swipe failed" },
            errorCode = res.errorCode ?: if (res.ok) null else "SWIPE_FAILED",
            durationMs = System.currentTimeMillis() - start,
            transientFailure = res.timedOut,
        )
    }

    override suspend fun typeText(text: String, targetHint: String?, resourceId: String?, index: Int?): BridgeActionOutcome {
        // Deliberately not invoking `input text` via shell to avoid injection/encoding bugs and password leakage.
        return BridgeActionOutcome(
            ok = false,
            backend = backend,
            message = "Shizuku text input disabled for safety; use AccessibilityExecutor",
            errorCode = "UNSUPPORTED_ON_SHIZUKU",
        )
    }

    override suspend fun back(): BridgeActionOutcome = keyEvent(4, "BACK")

    override suspend fun home(): BridgeActionOutcome = keyEvent(3, "HOME")

    suspend fun keyEvent(keyCode: Int, label: String = keyCode.toString()): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        val res = manager.execAllowlisted(listOf("input", "keyevent", keyCode.toString()), timeoutMs = 4_000L)
        return BridgeActionOutcome(
            ok = res.ok,
            backend = backend,
            message = if (res.ok) "Sent keyevent $label via Shizuku" else res.stderr.ifBlank { "keyevent failed" },
            errorCode = res.errorCode ?: if (res.ok) null else "KEYEVENT_FAILED",
            durationMs = System.currentTimeMillis() - start,
            transientFailure = res.timedOut,
        )
    }

    override suspend fun captureScreenshot(): ByteArray? {
        val res = manager.execAllowlisted(listOf("screencap", "-p"), timeoutMs = 8_000L, binaryBase64 = true)
        if (!res.ok || res.stdout.isBlank()) return null
        return runCatching { Base64.decode(res.stdout, Base64.DEFAULT) }.getOrNull()
    }

    suspend fun displaySize(): Pair<Int, Int> {
        val res = manager.execAllowlisted(listOf("wm", "size"), timeoutMs = 4_000L)
        if (!res.ok) return 1080 to 2400
        val match = Regex("""(\d+)x(\d+)""").findAll(res.stdout).lastOrNull() ?: return 1080 to 2400
        return match.groupValues[1].toInt() to match.groupValues[2].toInt()
    }

    suspend fun runProbeReport(): String {
        val snap = manager.refreshStatus()
        if (!snap.isUsable) return "Shizuku not usable: ${snap.state.label} (${snap.detail})"
        val lines = ArrayList<String>()
        lines.add("State: ${snap.state.label} | UID=${snap.serverUid} | API=${snap.serverVersion}")
        val wm = manager.execAllowlisted(listOf("wm", "size"), timeoutMs = 4_000L)
        lines.add("wm size: ${if (wm.ok) wm.stdout.trim() else "FAIL (${wm.errorCode ?: wm.stderr})"}")
        val fg = foregroundPackage()
        lines.add("foreground: ${fg ?: "unavailable"}")
        val ui = manager.execAllowlisted(listOf("uiautomator", "dump", "/dev/tty"), timeoutMs = 8_000L)
        lines.add("uiautomator dump: ${if (ui.ok) "OK (${ui.stdout.length} chars)" else "FAIL (${ui.errorCode ?: ui.stderr})"}")
        val cap = captureScreenshot()
        lines.add("screencap -p: ${if (cap != null) "OK (${cap.size} bytes PNG)" else "FAIL/BLOCKED"}")
        return lines.joinToString("\n")
    }

    override fun cancelActive() {
        manager.cancelActive()
    }

    companion object {
        internal fun parseForegroundPackage(dumpsys: String): String? {
            val patterns = listOf(
                Regex("""topResumedActivity=ActivityRecord\{[^}]*\s([a-zA-Z0-9._]+)/"""),
                Regex("""mResumedActivity:\s*ActivityRecord\{[^}]*\s([a-zA-Z0-9._]+)/"""),
                Regex("""mCurrentFocus=Window\{[^}]*\s([a-zA-Z0-9._]+)/"""),
            )
            for (p in patterns) {
                val found = p.find(dumpsys)?.groupValues?.get(1)
                if (found != null) return found
            }
            return null
        }

        internal fun summarizeXml(xml: String, maxNodes: Int): String {
            val textRegex = Regex("""text="([^"]+)"""")
            val descRegex = Regex("""content-desc="([^"]+)"""")
            val items = LinkedHashSet<String>()
            for (m in textRegex.findAll(xml)) {
                if (items.size >= maxNodes) break
                val t = m.groupValues[1].trim()
                if (t.isNotEmpty()) items.add(t)
            }
            for (m in descRegex.findAll(xml)) {
                if (items.size >= maxNodes) break
                val d = m.groupValues[1].trim()
                if (d.isNotEmpty()) items.add("[desc] $d")
            }
            return items.joinToString("\n").take(BridgeConstants.MAX_RESULT_CHARS)
        }
    }
}
