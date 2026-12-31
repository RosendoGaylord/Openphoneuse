package com.phoneuse.livevoice

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import com.phoneuse.agent.GlobalAction
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.screenintel.CrossScriptMatcher
import com.phoneuse.screenintel.MistakeRuleEngine
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.vision.OnDeviceVisionTools
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Exposes safe, direct phone-control function calls to **Gemini Live Duplex Voice**
 * using Luimas's own AccessibilityService, [CrossScriptMatcher] (BN/HI/EN),
 * [MistakeRuleEngine], and [OnDeviceVisionTools].
 *
 * Kept decoupled from `com.phoneuse.bridge` and `AgentLoop`.
 */
object LivePhoneTools {

    fun declarationsJson(): JsonArray = buildJsonArray {
        add(fnDecl("open_app", "Open an installed Android app by name or package.", mapOf("app" to "App name or package")))
        add(fnDecl("read_screen", "Read the visible UI elements on the current screen.", emptyMap()))
        add(fnDecl("tap_text", "Tap a visible button, tab, or label matching the spoken name (supports English, Hindi, Bengali).", mapOf("label" to "Visible label to tap")))
        add(fnDecl("scroll_screen", "Scroll the current screen.", mapOf("direction" to "up, down, left, or right")))
        add(fnDecl("go_home", "Press Android Home button.", emptyMap()))
        add(fnDecl("go_back", "Press Android Back button.", emptyMap()))
        add(fnDecl("get_device_info", "Get battery percentage, Android version, and device model.", emptyMap()))
        add(fnDecl("ocr_screen", "Run offline ML Kit OCR on the current screenshot.", mapOf("script" to "auto, latin, or devanagari")))
        add(fnDecl("remember_mistake", "Remember a user correction so the wrong control is avoided in this app.", mapOf("wrong" to "Wrong control label", "right" to "Preferred control label")))
    }

    private fun fnDecl(name: String, description: String, props: Map<String, String>): JsonObject =
        buildJsonObject {
            put("name", name)
            put("description", description)
            if (props.isNotEmpty()) {
                put(
                    "parameters",
                    buildJsonObject {
                        put("type", "OBJECT")
                        put(
                            "properties",
                            buildJsonObject {
                                props.forEach { (k, desc) ->
                                    put(k, buildJsonObject { put("type", "STRING"); put("description", desc) })
                                }
                            },
                        )
                        put("required", buildJsonArray { props.keys.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                    },
                )
            }
        }

    suspend fun dispatch(context: Context, name: String, args: JsonObject): JsonObject {
        return when (name) {
            "open_app" -> handleOpenApp(context, args["app"]?.jsonPrimitive?.contentOrNull.orEmpty())
            "read_screen" -> handleReadScreen()
            "tap_text" -> handleTapText(args["label"]?.jsonPrimitive?.contentOrNull.orEmpty())
            "scroll_screen" -> handleScroll(args["direction"]?.jsonPrimitive?.contentOrNull.orEmpty())
            "go_home" -> handleGlobal(GlobalAction.HOME, "home")
            "go_back" -> handleGlobal(GlobalAction.BACK, "back")
            "get_device_info" -> handleDeviceInfo(context)
            "ocr_screen" -> handleOcr(args["script"]?.jsonPrimitive?.contentOrNull ?: "auto")
            "remember_mistake" -> handleRememberMistake(
                args["wrong"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                args["right"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
            else -> err("Unknown tool: $name")
        }
    }

    private suspend fun handleOpenApp(context: Context, rawQuery: String): JsonObject {
        val query = rawQuery.trim()
        if (query.isEmpty()) return err("Missing app name.")
        val svc = PhoneUseAccessibilityService.instance ?: return err("Accessibility service is off.")
        val installed = svc.controller.installedApps()
        val directPkg = installed.firstOrNull { it.packageName.equals(query, ignoreCase = true) }?.packageName
        val ranked = if (directPkg != null) null else CrossScriptMatcher.rankCandidates(
            query,
            installed.map { it.packageName to it.label },
            minScore = 0.72f,
        ).firstOrNull()
        val pkg = directPkg ?: ranked?.id ?: return err("App '$query' not found.")
        val ok = svc.controller.launchApp(pkg)
        return buildJsonObject {
            put("ok", ok)
            put("package", pkg)
            put("label", ranked?.label ?: query)
        }
    }

    private suspend fun handleReadScreen(): JsonObject {
        val svc = PhoneUseAccessibilityService.instance ?: return err("Accessibility service is off.")
        val snap = svc.controller.snapshot()
        val compressed = TreeCompressor.compress(snap, maxElements = 120)
        return buildJsonObject {
            put("ok", true)
            put("package", compressed.packageName.orEmpty())
            put("screen", compressed.text.take(4_000))
        }
    }

    private suspend fun handleTapText(label: String): JsonObject {
        val wanted = label.trim()
        if (wanted.isEmpty()) return err("Missing label.")
        val svc = PhoneUseAccessibilityService.instance ?: return err("Accessibility service is off.")
        val snap = svc.controller.snapshot()
        val compressed = TreeCompressor.compress(snap, maxElements = 220)
        val pkg = compressed.packageName.orEmpty()
        val effective = MistakeRuleEngine.redirectQuery(pkg, wanted) ?: wanted
        val candidates = compressed.fullLabels.entries.map { (idx, lbl) -> idx.toString() to lbl }
        val ranked = CrossScriptMatcher.rankCandidates(effective, candidates, minScore = 0.72f)
        val best = ranked.firstOrNull() ?: return err("Could not find '$wanted' on screen.")
        val idx = best.id.toIntOrNull() ?: return err("Invalid match index.")
        val node = compressed.elements[idx] ?: return err("Element vanished.")
        val (x, y) = compressed.tapPoint(idx)
        val clicked = svc.controller.click(node) || svc.controller.tap(x, y)
        return buildJsonObject {
            put("ok", clicked)
            put("tapped", best.label)
            put("score", best.score.toDouble())
        }
    }

    private suspend fun handleScroll(rawDir: String): JsonObject {
        val dir = rawDir.trim().lowercase().takeIf { it in setOf("up", "down", "left", "right") } ?: "down"
        val svc = PhoneUseAccessibilityService.instance ?: return err("Accessibility service is off.")
        val ok = svc.controller.scroll(null, dir)
        return buildJsonObject { put("ok", ok); put("direction", dir) }
    }

    private suspend fun handleGlobal(action: GlobalAction, name: String): JsonObject {
        val svc = PhoneUseAccessibilityService.instance ?: return err("Accessibility service is off.")
        val ok = svc.controller.globalAction(action)
        return buildJsonObject { put("ok", ok); put("action", name) }
    }

    private fun handleDeviceInfo(context: Context): JsonObject {
        val bm = context.getSystemService(BatteryManager::class.java)
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        return buildJsonObject {
            put("ok", true)
            put("battery_percent", pct)
            put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("android_version", Build.VERSION.RELEASE.orEmpty())
        }
    }

    private suspend fun handleOcr(script: String): JsonObject {
        val result = OnDeviceVisionTools.extractScreenText(script)
        return result.fold(
            onSuccess = { text -> buildJsonObject { put("ok", true); put("text", text.take(4_000)) } },
            onFailure = { e -> err(e.message ?: "OCR failed") },
        )
    }

    private suspend fun handleRememberMistake(wrong: String, right: String): JsonObject {
        if (wrong.isBlank()) return err("Missing wrong target label.")
        val svc = PhoneUseAccessibilityService.instance ?: return err("Accessibility service is off.")
        val pkg = svc.controller.snapshot().packageName.orEmpty()
        if (pkg.isBlank()) return err("No active app detected.")
        val saved = MistakeRuleEngine.saveRule(
            appPackage = pkg,
            userGoal = "*",
            wrongTarget = wrong,
            correctTarget = right,
        )
        return buildJsonObject { put("ok", true); put("summary", saved.ruleSummary) }
    }

    private fun err(msg: String): JsonObject = buildJsonObject {
        put("ok", false)
        put("error", msg)
    }
}
