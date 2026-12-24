package com.phoneuse.bridge

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.phoneuse.app.ReadAloud
import com.phoneuse.screen.UiNode
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URLEncoder
import java.util.Locale

/**
 * Executes validated LUIMAS_V1 semantic actions using fresh Accessibility nodes (primary),
 * optional Shizuku fallback, existing `ReadAloud` TTS, and standard Android intents.
 * Never exposes unrestricted shell execution or bypasses [SecurityManager].
 */
class BridgeActionExecutor(
    private val context: Context,
    private val bridge: ChatGPTCommunicationBridge,
    private val prefs: BridgePrefs,
    private val safeFieldWriter: ((String) -> Boolean)? = null,
) {
    /**
     * Resolves an installed Calculator package across Android OEMs (OnePlus/ColorOS/Google/Samsung).
     */
    fun findCalculatorPackage(): String? {
        val pm = context.packageManager
        val known = listOf(
            "com.oneplus.calculator",
            "com.coloros.calculator",
            "com.google.android.calculator",
            "com.android.calculator2",
            "com.sec.android.app.popupcalculator",
        )
        for (pkg in known) {
            if (pm.getLaunchIntentForPackage(pkg) != null) return pkg
        }
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return runCatching {
            pm.queryIntentActivities(launcher, 0).firstOrNull { info ->
                val pkg = info.activityInfo.packageName.lowercase(Locale.ROOT)
                val label = info.loadLabel(pm).toString().lowercase(Locale.ROOT)
                pkg.contains("calculator") || label == "calculator"
            }?.activityInfo?.packageName
        }.getOrNull()
    }

    /**
     * Restores [packageName] to the foreground before executing a follow-up device action
     * after returning from ChatGPT, verifying that [packageName] actually became foreground.
     */
    suspend fun restoreTargetApp(packageName: String): BridgeActionOutcome {
        val current = bridge.accessibilityExecutor.inspectForegroundWindow()
        if (current.packageName == packageName) {
            return BridgeActionOutcome(true, ExecutionBackend.ACCESSIBILITY, "Target app '$packageName' already in foreground")
        }
        val launched = if (bridge.accessibilityExecutor.isAvailable()) {
            bridge.accessibilityExecutor.openApp(packageName)
        } else if (bridge.shizukuExecutor.isAvailable()) {
            bridge.shizukuExecutor.openApp(packageName)
        } else {
            launchViaContext(packageName)
        }
        if (!launched.ok) return launched
        val after = bridge.accessibilityExecutor.awaitForegroundPackage(packageName, timeoutMs = 4_000L)
        return if (after.packageName == packageName) {
            BridgeActionOutcome(true, launched.backend, "Restored target app '$packageName' to foreground")
        } else {
            BridgeActionOutcome(
                ok = false,
                backend = launched.backend,
                message = "Tried to restore '$packageName', observed '${after.packageName ?: "unknown"}'",
                errorCode = "TARGET_RESTORE_FAILED",
            )
        }
    }

    /** Executes one already-validated [BridgeCommand] and verifies the actual post-action result. */
    suspend fun execute(
        command: BridgeCommand,
        action: BridgeAction,
        session: TaskSession,
        userConfirmedSensitive: Boolean = false,
        safeFieldCallback: ((String) -> Boolean)? = safeFieldWriter,
    ): Pair<BridgeResult, VerificationOutcome> {
        val start = System.currentTimeMillis()
        val before = if (action in needsBeforeSnapshot) bridge.accessibilityExecutor.readFreshSnapshot() else null
        val currentPkg = before?.packageName ?: bridge.accessibilityExecutor.foregroundPackage()

        val params = command.parameters
        fun str(key: String) = (params[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        fun intVal(key: String) = (params[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        fun longVal(key: String) = (params[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

        // Resolve semantic target node label for SecurityManager before acting.
        val semanticNode = if (action == BridgeAction.CLICK_ELEMENT || action == BridgeAction.TAP) {
            findSemanticNode(
                before?.snapshot?.appRoots.orEmpty(),
                targetText = str("target_text"),
                contentDesc = str("content_desc"),
                resourceId = str("resource_id"),
                index = intVal("index"),
            )
        } else null
        val targetLabel = listOfNotNull(
            semanticNode?.text,
            semanticNode?.contentDescription,
            str("target_text"),
            str("content_desc"),
            str("target_hint"),
        ).joinToString(" ").trim().takeIf { it.isNotEmpty() }

        val decision = bridge.securityManager.evaluateCommand(
            command = command,
            action = action,
            session = session,
            currentPackage = currentPkg,
            targetLabel = targetLabel,
            targetIsPasswordOrProtected = semanticNode?.password == true,
            userConfirmedSensitive = userConfirmedSensitive,
        )
        when (decision) {
            is SecurityDecision.Denied -> {
                val res = BridgeResult.failure(
                    command.taskId, BridgeResult.STATUS_DENIED, decision.reason, decision.errorCode,
                    parentTaskId = command.parentTaskId, requestId = command.requestId, stepIndex = command.stepIndex,
                )
                return res to VerificationOutcome(VerificationVerdict.FAILED, decision.reason)
            }
            is SecurityDecision.RequiresConfirmation -> {
                val res = BridgeResult.failure(
                    command.taskId, BridgeResult.STATUS_NEEDS_CONFIRMATION, "${decision.category}: ${decision.reason}", "NEEDS_CONFIRMATION",
                    parentTaskId = command.parentTaskId, requestId = command.requestId, stepIndex = command.stepIndex,
                )
                return res to VerificationOutcome(VerificationVerdict.UNCERTAIN, decision.reason)
            }
            SecurityDecision.Allowed -> Unit
        }

        val outcome = when (action) {
            BridgeAction.NOOP -> BridgeActionOutcome(true, ExecutionBackend.NONE, str("reason") ?: "No-op acknowledged")

            BridgeAction.OPEN_APP -> {
                val pkg = str("package").orEmpty()
                if (bridge.accessibilityExecutor.isAvailable()) {
                    bridge.accessibilityExecutor.openApp(pkg)
                } else if (bridge.shizukuExecutor.isAvailable()) {
                    bridge.shizukuExecutor.openApp(pkg)
                } else {
                    launchViaContext(pkg)
                }
            }

            BridgeAction.READ_SCREEN, BridgeAction.INSPECT_SCREEN -> {
                val maxNodes = intVal("max_nodes") ?: 200
                val state = bridge.accessibilityExecutor.readFreshSnapshot(maxNodes)
                    ?: if (bridge.shizukuExecutor.isAvailable()) bridge.shizukuExecutor.readScreen(maxNodes) else null
                if (state != null) {
                    val safeText = bridge.securityManager.redactSensitiveScreenText(state.compressedText)
                    BridgeActionOutcome(
                        ok = true,
                        backend = state.backend,
                        message = "Read ${state.nodeCount} nodes from ${state.packageName ?: "unknown"}",
                        data = mapOf(
                            "package" to (state.packageName ?: ""),
                            "node_count" to state.nodeCount.toString(),
                            "screen_preview" to safeText.take(1200),
                            "truncated" to state.truncated.toString(),
                        ),
                    )
                } else {
                    BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "Unable to read screen", "READ_FAILED")
                }
            }

            BridgeAction.SCROLL -> {
                val dir = str("direction") ?: "down"
                val amount = (intVal("amount") ?: 1).coerceIn(1, 5)
                var last = BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "Scroll not executed", "SCROLL_FAILED")
                repeat(amount) {
                    last = if (bridge.accessibilityExecutor.isAvailable()) {
                        bridge.accessibilityExecutor.scroll(dir)
                    } else {
                        bridge.shizukuExecutor.scroll(dir)
                    }
                    if (!last.ok) return@repeat
                }
                last
            }

            BridgeAction.CLICK_ELEMENT -> {
                if (semanticNode == null) {
                    BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "Semantic element not found on current screen", "ELEMENT_NOT_FOUND")
                } else {
                    bridge.accessibilityExecutor.clickNode(semanticNode)
                }
            }

            BridgeAction.TAP -> {
                if (semanticNode != null) {
                    bridge.accessibilityExecutor.clickNode(semanticNode)
                } else {
                    val x = intVal("x")
                    val y = intVal("y")
                    if (x != null && y != null) {
                        bridge.accessibilityExecutor.tap(x, y)
                    } else {
                        BridgeActionOutcome(false, ExecutionBackend.ACCESSIBILITY, "Target element not found", "ELEMENT_NOT_FOUND")
                    }
                }
            }

            BridgeAction.TYPE_TEXT, BridgeAction.ENTER_TEXT -> {
                val text = str("text").orEmpty()
                val hint = str("target_hint") ?: str("content_desc")
                val resId = str("resource_id")
                if (hint?.contains("safe test field", ignoreCase = true) == true) {
                    val ownAttempt = bridge.accessibilityExecutor.typeAndVerifyOwnSafeField(text, targetLabel = hint)
                    if (ownAttempt.ok) {
                        ownAttempt
                    } else if (safeFieldCallback != null) {
                        val ok = safeFieldCallback(text)
                        BridgeActionOutcome(
                            ok = ok,
                            backend = ExecutionBackend.NONE,
                            message = if (ok) {
                                "In-process safe field callback wrote ${text.length} chars (Accessibility path unavailable: ${ownAttempt.errorCode ?: ownAttempt.message})"
                            } else {
                                "Safe test field rejected text"
                            },
                            errorCode = if (ok) "IN_PROCESS_ONLY" else "SAFE_FIELD_FAILED",
                            data = mapOf("verification_mode" to "in_process_callback", "expected_length" to text.length.toString()),
                        )
                    } else {
                        ownAttempt
                    }
                } else {
                    bridge.accessibilityExecutor.typeText(text, targetHint = hint, resourceId = resId, index = intVal("index"))
                }
            }

            BridgeAction.BACK, BridgeAction.GO_BACK -> bridge.accessibilityExecutor.back()

            BridgeAction.HOME, BridgeAction.GO_HOME -> bridge.accessibilityExecutor.home()

            BridgeAction.WAIT -> {
                val ms = (longVal("duration_ms") ?: 500L).coerceIn(100L, 10_000L)
                delay(ms)
                BridgeActionOutcome(true, ExecutionBackend.NONE, "Waited ${ms}ms")
            }

            BridgeAction.SEARCH_WEB -> {
                val query = str("query").orEmpty()
                val browserPkg = str("browser_package")
                launchBrowserSearch(query, browserPkg)
            }

            BridgeAction.SPEAK -> {
                val text = str("text").orEmpty()
                val lang = str("language") ?: prefs.voiceLanguageTag
                val safe = bridge.securityManager.redactSensitiveScreenText(text)
                if (safe.isBlank()) {
                    BridgeActionOutcome(false, ExecutionBackend.NONE, "Nothing speakable after blank/redaction check", "EMPTY_TTS_TEXT")
                } else {
                    ReadAloud.speak(context, safe, lang)
                    var started = ReadAloud.speaking.value
                    var waited = 0L
                    while (!started && waited < 400L) {
                        delay(80L)
                        waited += 80L
                        started = ReadAloud.speaking.value
                    }
                    val ttsState = if (started) "speaking" else "queued_or_unavailable"
                    BridgeActionOutcome(
                        ok = true,
                        backend = ExecutionBackend.NONE,
                        message = if (started) {
                            "TTS actively speaking (${safe.length} chars, lang=$lang)"
                        } else {
                            "TTS dispatched (${safe.length} chars, lang=$lang); engine not yet reporting active speech"
                        },
                        data = mapOf("tts_state" to ttsState, "char_count" to safe.length.toString(), "language" to lang),
                    )
                }
            }

            BridgeAction.REQUEST_CONFIRMATION -> {
                BridgeActionOutcome(false, ExecutionBackend.NONE, str("reason") ?: "Confirmation required", "NEEDS_CONFIRMATION")
            }

            BridgeAction.FINISH, BridgeAction.TASK_COMPLETE -> {
                BridgeActionOutcome(true, ExecutionBackend.NONE, str("summary") ?: "Task completed")
            }

            BridgeAction.TASK_FAILED -> {
                BridgeActionOutcome(false, ExecutionBackend.NONE, str("reason") ?: "Task failed", str("error_code") ?: "TASK_FAILED")
            }
        }

        val after = when (action) {
            BridgeAction.OPEN_APP, BridgeAction.SEARCH_WEB -> {
                delay(450L)
                bridge.accessibilityExecutor.readFreshSnapshot()
            }
            BridgeAction.SCROLL, BridgeAction.CLICK_ELEMENT, BridgeAction.TAP,
            BridgeAction.TYPE_TEXT, BridgeAction.ENTER_TEXT,
            BridgeAction.BACK, BridgeAction.GO_BACK, BridgeAction.HOME, BridgeAction.GO_HOME,
            -> bridge.accessibilityExecutor.readFreshSnapshot()
            BridgeAction.READ_SCREEN, BridgeAction.INSPECT_SCREEN -> bridge.accessibilityExecutor.readFreshSnapshot()
            else -> null
        }

        val verification = ActionVerifier.verify(command, action, outcome, before, after)
        val status = when {
            action == BridgeAction.TASK_FAILED -> BridgeResult.STATUS_ERROR
            outcome.ok && verification.verdict != VerificationVerdict.FAILED -> BridgeResult.STATUS_SUCCESS
            else -> BridgeResult.STATUS_ERROR
        }
        val dataJson = if (outcome.data.isNotEmpty() || after != null) {
            buildJsonObject {
                outcome.data.forEach { (k, v) -> put(k, v) }
                after?.packageName?.let { put("foreground_package", it) }
                put("elapsed_ms", System.currentTimeMillis() - start)
                put("verification", verification.verdict.name.lowercase(Locale.ROOT))
            }
        } else null

        val result = BridgeResult(
            protocol = BridgeConstants.PROTOCOL_VERSION,
            taskId = command.taskId,
            status = status,
            result = verification.evidence.ifBlank { outcome.message },
            errorCode = outcome.errorCode.takeIf { status != BridgeResult.STATUS_SUCCESS },
            executorUsed = outcome.backend.name.lowercase(Locale.ROOT),
            verified = verification.verdict == VerificationVerdict.VERIFIED,
            parentTaskId = command.parentTaskId,
            requestId = command.requestId,
            stepIndex = command.stepIndex,
            data = dataJson,
        )
        return result to verification
    }

    private fun launchViaContext(pkg: String): BridgeActionOutcome = try {
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return BridgeActionOutcome(false, ExecutionBackend.NONE, "No launch intent for '$pkg'", "LAUNCH_FAILED")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        BridgeActionOutcome(true, ExecutionBackend.NONE, "Launched $pkg via standard intent")
    } catch (t: Throwable) {
        BridgeActionOutcome(false, ExecutionBackend.NONE, t.message ?: "Launch failed", "LAUNCH_FAILED")
    }

    private fun launchBrowserSearch(query: String, browserPkg: String?): BridgeActionOutcome = try {
        val encoded = URLEncoder.encode(query, Charsets.UTF_8.name())
        val uri = Uri.parse("https://www.google.com/search?q=$encoded")
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!browserPkg.isNullOrBlank()) setPackage(browserPkg)
        }
        context.startActivity(intent)
        BridgeActionOutcome(true, ExecutionBackend.NONE, "Opened Google search for '$query'")
    } catch (t: Throwable) {
        BridgeActionOutcome(false, ExecutionBackend.NONE, t.message ?: "Browser search failed", "SEARCH_FAILED")
    }

    companion object {
        private val needsBeforeSnapshot = setOf(
            BridgeAction.OPEN_APP,
            BridgeAction.SCROLL,
            BridgeAction.CLICK_ELEMENT,
            BridgeAction.TAP,
            BridgeAction.TYPE_TEXT,
            BridgeAction.ENTER_TEXT,
            BridgeAction.BACK,
            BridgeAction.GO_BACK,
            BridgeAction.HOME,
            BridgeAction.GO_HOME,
            BridgeAction.SEARCH_WEB,
        )

        /** Pure JVM-testable semantic UI node resolver (prefers exact resource_id, content_desc, text, then index). */
        internal fun findSemanticNode(
            roots: List<UiNode>,
            targetText: String? = null,
            contentDesc: String? = null,
            resourceId: String? = null,
            index: Int? = null,
        ): UiNode? {
            val all = ArrayList<UiNode>(128)
            val stack = ArrayDeque<UiNode>()
            for (r in roots.asReversed()) stack.addLast(r)
            while (stack.isNotEmpty()) {
                val n = stack.removeLast()
                if (n.visibleToUser && n.enabled) all.add(n)
                for (c in n.children.asReversed()) stack.addLast(c)
            }
            if (!resourceId.isNullOrBlank()) {
                all.firstOrNull { it.viewId == resourceId || it.viewId?.endsWith(resourceId) == true }?.let { return it }
            }
            if (!contentDesc.isNullOrBlank()) {
                val needle = contentDesc.lowercase(Locale.ROOT)
                all.firstOrNull { it.contentDescription?.lowercase(Locale.ROOT) == needle }?.let { return it }
                all.firstOrNull { it.contentDescription?.lowercase(Locale.ROOT)?.contains(needle) == true }?.let { return it }
            }
            if (!targetText.isNullOrBlank()) {
                val needle = targetText.lowercase(Locale.ROOT)
                all.firstOrNull { it.text?.lowercase(Locale.ROOT) == needle }?.let { return it }
                all.firstOrNull {
                    it.text?.lowercase(Locale.ROOT)?.contains(needle) == true ||
                        it.contentDescription?.lowercase(Locale.ROOT)?.contains(needle) == true
                }?.let { return it }
            }
            if (index != null) {
                val actionable = all.filter { it.isActionable }
                if (index in actionable.indices) return actionable[index]
            }
            return null
        }
    }
}
