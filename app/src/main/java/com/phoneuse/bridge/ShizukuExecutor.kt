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

    override suspend fun foregroundPackage(): String? = foregroundComponent()?.first

    /** Lightweight foreground `package to activityComponent` check (no expensive UI dump). */
    suspend fun foregroundComponent(): Pair<String, String?>? {
        val compact = manager.execAllowlisted(listOf("dumpsys", "activity", "activities"), timeoutMs = 3_000L)
        if (compact.ok) {
            parseForegroundComponent(compact.stdout)?.let { return it }
        }
        val win = manager.execAllowlisted(listOf("dumpsys", "window", "displays"), timeoutMs = 2_500L)
        if (win.ok) {
            parseForegroundPackage(win.stdout)?.let { return it to null }
        }
        return null
    }

    /**
     * Attempts to restore an existing task/non-launcher activity (e.g. `com.oplus.battery`)
     * by launching its exact last-seen component via allowlisted `am start -n <pkg>/<act>`
     * when `getLaunchIntentForPackage` returns null.
     */
    suspend fun restoreComponent(component: String): BridgeActionOutcome {
        val start = System.currentTimeMillis()
        if (!component.contains('/')) {
            return BridgeActionOutcome(false, backend, "Invalid component '$component'", "INVALID_COMPONENT")
        }
        val res = manager.execAllowlisted(listOf("am", "start", "-n", component), timeoutMs = 4_000L)
        if (res.ok) delay(180L)
        return BridgeActionOutcome(
            ok = res.ok,
            backend = backend,
            message = if (res.ok) "Restored component '$component' via Shizuku" else res.stderr.ifBlank { "am start -n failed" },
            errorCode = res.errorCode ?: if (res.ok) null else "RESTORE_COMPONENT_FAILED",
            durationMs = System.currentTimeMillis() - start,
            transientFailure = res.timedOut,
        )
    }

    suspend fun dumpUiXml(timeoutMs: Long = 6_000L): Pair<String?, String> {
        // 1. Compressed dump to fixed temp path + read (fastest & most reliable on Android 16 / OxygenOS 16).
        // Avoids wasting ~4s on /dev/tty which consistently fails inside Shizuku UserService ProcessBuilder.
        val fixedPath = "/data/local/tmp/luimas_ui.xml"
        val compressedDump = manager.execAllowlisted(listOf("uiautomator", "dump", "--compressed", fixedPath), timeoutMs = timeoutMs)
        if (compressedDump.ok) {
            val read = manager.execAllowlisted(listOf("cat", fixedPath), timeoutMs = 3_000L)
            if (read.ok) {
                val extracted = extractXmlDocument(read.stdout)
                if (extracted != null) return extracted to "compressed:$fixedPath"
            }
        }
        // 2. Uncompressed dump to fixed temp path + read.
        val plainDump = manager.execAllowlisted(listOf("uiautomator", "dump", fixedPath), timeoutMs = timeoutMs)
        if (plainDump.ok) {
            val read = manager.execAllowlisted(listOf("cat", fixedPath), timeoutMs = 3_000L)
            if (read.ok) {
                val extracted = extractXmlDocument(read.stdout)
                if (extracted != null) return extracted to fixedPath
            }
        }
        // 3. Direct stdout fallback.
        val tty = manager.execAllowlisted(listOf("uiautomator", "dump", "/dev/tty"), timeoutMs = 4_000L)
        if (tty.ok) {
            val extracted = extractXmlDocument(tty.stdout)
            if (extracted != null) return extracted to "/dev/tty"
        }
        val reason = listOfNotNull(
            compressedDump.errorCode ?: compressedDump.stderr.takeIf { it.isNotBlank() },
            plainDump.errorCode ?: plainDump.stderr.takeIf { it.isNotBlank() },
            tty.errorCode ?: tty.stderr.takeIf { it.isNotBlank() },
        ).joinToString(" | ").ifBlank { "no valid XML returned" }
        return null to reason
    }

    override suspend fun readScreen(maxNodes: Int): BridgeScreenState? =
        readTargetScreen(expectedPackage = null, maxElements = maxNodes.coerceIn(20, 120), maxChars = 2_400)

    suspend fun readTargetScreen(
        expectedPackage: String?,
        maxElements: Int = 80,
        maxChars: Int = 2_000,
    ): BridgeScreenState? {
        val start = System.currentTimeMillis()
        val (xml, source) = dumpUiXml()
        if (xml == null) {
            BridgeEventLog.warn("ShizukuExecutor", "UI hierarchy dump failed: $source", backend = backend)
            return null
        }
        val size = displaySize()
        val semantic = SemanticScreenBuilder.parseUiAutomatorXml(
            xml = xml,
            expectedPackage = expectedPackage,
            displayWidth = size.first,
            displayHeight = size.second,
            maxElements = maxElements,
            maxChars = maxChars,
        )
        val pkg = semantic.capturedPackage ?: foregroundPackage()
        BridgeEventLog.info(
            "ShizukuExecutor",
            "UI dump ($source): expected=${expectedPackage ?: "any"} captured=${pkg ?: "?"} match=${semantic.windowMatchStatus} raw=${semantic.totalCapturedNodes} vis=${semantic.visibleNodes} sem=${semantic.semanticNodes} shown=${semantic.returnedNodes} in ${System.currentTimeMillis() - start}ms",
            backend = backend,
        )
        return BridgeScreenState(
            packageName = pkg,
            displayWidth = size.first,
            displayHeight = size.second,
            nodeCount = semantic.totalCapturedNodes,
            compressedText = semantic.formattedText,
            structuralHash = semantic.formattedText.hashCode(),
            snapshot = null,
            backend = backend,
            truncated = semantic.truncated,
            semanticSummary = semantic,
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
        if (res.ok) delay(220L)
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
        val (xml, src) = dumpUiXml()
        lines.add(
            if (xml != null) {
                val count = Regex("""<node\s""").findAll(xml).count()
                "uiautomator dump: OK ($count nodes, ${xml.length} chars, src=$src)"
            } else {
                "uiautomator dump: FAIL ($src)"
            },
        )
        val cap = captureScreenshot()
        lines.add("screencap -p: ${if (cap != null) "OK (${cap.size} bytes PNG)" else "FAIL/BLOCKED"}")
        return lines.joinToString("\n")
    }

    override fun cancelActive() {
        manager.cancelActive()
    }

    companion object {
        private val systemOverlayPackages = setOf("com.android.systemui", "android")

        internal fun extractXmlDocument(raw: String): String? {
            if (raw.isBlank()) return null
            val xmlStart = raw.indexOf("<?xml")
            val hierStart = raw.indexOf("<hierarchy")
            val start = when {
                xmlStart >= 0 -> xmlStart
                hierStart >= 0 -> hierStart
                else -> return null
            }
            val endTag = "</hierarchy>"
            val endIdx = raw.lastIndexOf(endTag)
            if (endIdx < start) return null
            return raw.substring(start, endIdx + endTag.length)
        }

        internal fun unescapeXml(value: String): String =
            value.replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&#10;", "\n")
                .replace("&#13;", "\r")
                .replace("&amp;", "&")

        internal fun parseForegroundPackage(dumpsys: String): String? =
            parseForegroundComponent(dumpsys)?.first

        internal fun parseForegroundComponent(dumpsys: String): Pair<String, String?>? {
            val patterns = listOf(
                Regex("""topResumedActivity=ActivityRecord\{[^}]*\s([a-zA-Z0-9._]+)/([a-zA-Z0-9._$]+)"""),
                Regex("""ResumedActivity:\s*ActivityRecord\{[^}]*\s([a-zA-Z0-9._]+)/([a-zA-Z0-9._$]+)"""),
                Regex("""mResumedActivity:\s*ActivityRecord\{[^}]*\s([a-zA-Z0-9._]+)/([a-zA-Z0-9._$]+)"""),
                Regex("""mFocusedApp=ActivityRecord\{[^}]*\s([a-zA-Z0-9._]+)/([a-zA-Z0-9._$]+)"""),
                Regex("""mFocusedApp=AppWindowToken\{[^}]*\s([a-zA-Z0-9._]+)/([a-zA-Z0-9._$]+)"""),
                Regex("""mCurrentFocus=Window\{[^}]*\s([a-zA-Z0-9._]+)/([a-zA-Z0-9._$]+)"""),
            )
            var fallback: Pair<String, String?>? = null
            for (p in patterns) {
                for (m in p.findAll(dumpsys)) {
                    val pkg = m.groupValues[1]
                    val act = m.groupValues[2].let { if (it.startsWith(".")) "$pkg/$pkg$it" else "$pkg/$it" }
                    if (pkg !in systemOverlayPackages) return pkg to act
                    if (fallback == null) fallback = pkg to act
                }
            }
            return fallback
        }

        internal fun summarizeXml(xml: String, maxNodes: Int): String {
            val textRegex = Regex("""text="([^"]+)"""")
            val descRegex = Regex("""content-desc="([^"]+)"""")
            val items = LinkedHashSet<String>()
            for (m in textRegex.findAll(xml)) {
                if (items.size >= maxNodes) break
                val t = unescapeXml(m.groupValues[1]).trim()
                if (t.isNotEmpty()) items.add(t)
            }
            for (m in descRegex.findAll(xml)) {
                if (items.size >= maxNodes) break
                val d = unescapeXml(m.groupValues[1]).trim()
                if (d.isNotEmpty()) items.add("[desc] $d")
            }
            return items.joinToString("\n").take(BridgeConstants.MAX_RESULT_CHARS)
        }
    }
}
