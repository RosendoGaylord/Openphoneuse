package com.phoneuse.livevoice

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import com.phoneuse.agent.GlobalAction
import com.phoneuse.app.AppGraph
import com.phoneuse.app.Source
import com.phoneuse.automation.MediaAndReelsPilot
import com.phoneuse.capabilities.ContactsAndCommsHub
import com.phoneuse.capabilities.FileOpsHub
import com.phoneuse.capabilities.MacroHub
import com.phoneuse.capabilities.SystemSettingsHub
import com.phoneuse.capabilities.WindowControlHub
import com.phoneuse.holo.JarvisHoloOverlayManager
import com.phoneuse.holo.VisualLessonEngine
import com.phoneuse.knowledge.ParallelKnowledgeMatrix
import com.phoneuse.localbrain.OfflineRagPrompt
import com.phoneuse.localbrain.OnDeviceLiteRtBrain
import com.phoneuse.memory.MemoryKind
import com.phoneuse.memory.NewMemory
import com.phoneuse.overlay.FloatingCompanionManager
import com.phoneuse.overlay.LuimasCursorManager
import com.phoneuse.overlay.ScreenMarker
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.screenintel.AdaptiveScreenPilot
import com.phoneuse.screenintel.CrossScriptMatcher
import com.phoneuse.screenintel.MistakeRuleEngine
import com.phoneuse.screenintel.VisibleVoiceTap
import com.phoneuse.security.LocalOtpInjector
import com.phoneuse.security.LocalOtpVault
import com.phoneuse.phone.PhoneUseNotificationListener
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.vision.LiveScreenMemoryEngine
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
        add(fnDecl("read_screen", "Smart inspect: reads UI tree instantly, and automatically runs offline ML Kit OCR if the screen is sparse/icon-only.", emptyMap(), optionalProps = mapOf("force_ocr" to "true or false")))
        add(fnDecl("tap_text", "Adaptive 3-tier tap: Tier 1 UI tree (~100ms) -> Tier 2 ML Kit OCR (~500ms) -> strict tie check + post-tap verification -> optional Tier 3 Vision AgentLoop escalation.", mapOf("label" to "Visible label to tap"), optionalProps = mapOf("fallback_goal" to "Optional full goal to escalate to Vision AgentLoop if Tier 1 & 2 cannot verify")))
        add(
            fnDecl(
                "type_text",
                "Type text into the focused input field (or a specific field matching target). Set submit=true to tap Send/Search afterwards.",
                mapOf("text" to "Text to type"),
                optionalProps = mapOf(
                    "target" to "Optional field label or hint",
                    "submit" to "true or false",
                ),
            ),
        )
        add(fnDecl("open_uri", "Open a URI or deep link such as smsto:, tel:, mailto:, geo:, https:, or android.settings.* actions.", mapOf("uri" to "URI or Settings action")))
        add(
            fnDecl(
                "fast_whatsapp_message",
                "FAST zero-screenshot WhatsApp sender (1-2s, no AgentLoop). Use this FIRST whenever the user wants to send a WhatsApp message to a phone number or contact name.",
                mapOf("to" to "Phone number or contact name", "message" to "Message text"),
                optionalProps = mapOf("auto_send" to "true (default) to tap Send automatically, or false for draft only"),
            ),
        )
        add(
            fnDecl(
                "fast_sms",
                "FAST zero-screenshot SMS sender (1-2s, no AgentLoop). Use this FIRST whenever the user wants to send an SMS to a phone number.",
                mapOf("to" to "Phone number", "message" to "Message text"),
                optionalProps = mapOf("auto_send" to "true (default) to tap Send automatically, or false for draft only"),
            ),
        )
        add(fnDecl("run_agent_task", "Tier 3 Screenshot Vision AgentLoop: use for complex multi-screen tasks (booking, searching inside apps, forms, ambiguous screens) or whenever Tier 1/2 returns ok=false or verified=false.", mapOf("goal" to "Full natural-language task goal")))
        add(fnDecl("scroll_screen", "Scroll the current screen.", mapOf("direction" to "up, down, left, or right")))
        add(fnDecl("go_home", "Press Android Home button.", emptyMap()))
        add(fnDecl("go_back", "Press Android Back button.", emptyMap()))
        add(fnDecl("get_device_info", "Get battery percentage, Android version, and device model.", emptyMap()))
        add(fnDecl("ocr_screen", "Run offline ML Kit OCR on the current screenshot.", mapOf("script" to "auto, latin, or devanagari")))
        add(fnDecl("remember_mistake", "Remember a user correction so the wrong control is avoided in this app.", mapOf("wrong" to "Wrong control label", "right" to "Preferred control label")))
        add(
            fnDecl(
                "knowledge_lookup",
                "Look up factual info, news, or people across keyless public sources (Wikipedia EN/HI/BN, Wikidata, DuckDuckGo, News, arXiv, OpenLibrary) and optionally display a floating Holo HUD card.",
                mapOf("topic" to "Topic or person to look up"),
                optionalProps = mapOf("show_hud" to "true (default) or false"),
            ),
        )
        add(
            fnDecl(
                "show_holo_lesson",
                "Show an offline interactive flashcard lesson on the floating Holo HUD.",
                mapOf("kind" to "alphabet, bengali_vowels, numbers, table, or solar_system"),
                optionalProps = mapOf("number" to "Multiplication table number (2-20) when kind=table"),
            ),
        )
        add(fnDecl("show_numbers", "Overlay numbered badges [1], [2]... on all clickable buttons on screen.", emptyMap(), optionalProps = mapOf("max_badges" to "Max badges (default 48)")))
        add(fnDecl("tap_number", "Tap a numbered badge shown by show_numbers.", mapOf("number" to "Badge number (1-48)")))
        add(fnDecl("hide_numbers", "Hide numbered badges from the screen.", emptyMap()))
        add(
            fnDecl(
                "system_setting",
                "Control hardware/system settings directly: flashlight (on/off), volume (0-100, extra=media/ring/alarm/notification), brightness (5-100), dnd (on/off), rotate (on/off), timer (seconds), alarm (HH:MM), media (play/pause/toggle/next/prev/stop), panel (wifi/bluetooth/internet/volume/display/battery/location/apps), or status.",
                mapOf("action" to "Setting action name"),
                optionalProps = mapOf("value" to "Value such as on/off, 50, 120, 07:30", "extra" to "Optional stream or label"),
            ),
        )
        add(
            fnDecl(
                "window_control",
                "Control Android windows and system navigation: home, back, recents, switch_app, split_screen, notifications, quick_settings, power_dialog, lock_screen, screenshot.",
                mapOf("action" to "Window action"),
            ),
        )
        add(fnDecl("save_contact_alias", "Save a VIP contact alias locally for fast voice calling/messaging.", mapOf("alias" to "Short name like Mom", "number" to "Phone number")))
        add(fnDecl("find_contact", "Look up a saved VIP contact alias or phone number (supports EN/HI/BN).", mapOf("query" to "Contact name or alias")))
        add(fnDecl("dial_contact", "Open the phone dialer for a saved contact alias or phone number.", mapOf("query" to "Contact name, alias, or number")))
        add(fnDecl("list_macros", "List available on-device voice macros/routines.", emptyMap()))
        add(fnDecl("run_macro", "Run a built-in or saved multi-step voice macro (Focus Mode, Cinema Mode, Night Wind-Down, Morning Commute, Clean Desk).", mapOf("name" to "Macro name or trigger phrase")))
        add(fnDecl("toggle_ai_cursor", "Show or hide the animated AI mouse pointer overlay.", mapOf("enabled" to "true or false")))
        add(fnDecl("toggle_floating_companion", "Show or hide the draggable 3D companion bubble over other apps.", mapOf("enabled" to "true or false")))
        add(fnDecl("reels_and_media", "Voice control for Reels/Shorts, Media, and PDF/Docs: next_reel, prev_reel, like_reel, open_reels, open_messages, open_profile, next_page, prev_page, read_page, play, pause, toggle, next, prev, stop.", mapOf("action" to "Action name")))
        add(fnDecl("file_ops", "Storage-confined File & Image tools: list, search, mkdir, soft_delete (reversible trash), remove_bg (offline ML Kit cutout).", mapOf("action" to "list, search, mkdir, soft_delete, or remove_bg"), optionalProps = mapOf("path" to "Relative or /sdcard path", "query" to "Search query when action=search")))
        add(fnDecl("screen_memory", "Recall text from previously visited screens (e.g. previous screen price/number).", emptyMap(), optionalProps = mapOf("query" to "Optional keyword to search history")))
        add(fnDecl("mark_screen", "Open Touch-to-Mark crosshair overlay so the user can point at anything on screen.", emptyMap()))
        add(fnDecl("what_is_marked", "Get the label and position of the item last marked by the user.", emptyMap()))
        add(fnDecl("list_apps", "Get the exact count and list of installed Android apps on this phone (supports optional search query).", emptyMap(), optionalProps = mapOf("query" to "Optional app name filter")))
        add(fnDecl("youtube_search", "FAST 1-second YouTube search/play deep link (no AgentLoop needed).", mapOf("query" to "Video or song search query")))
        add(fnDecl("memory_recall", "Recall saved user facts/preferences from Luimas's shared memory database (shared with Home Chat & Routines).", emptyMap(), optionalProps = mapOf("query" to "Optional search keyword")))
        add(fnDecl("memory_save", "Save a user fact/preference/todo into Luimas's shared memory database so Home Chat, Routines & Voice all know it.", mapOf("fact" to "Fact to remember"), optionalProps = mapOf("kind" to "me, person, place, habit, or todo")))
        add(fnDecl("ask_offline_brain", "Query the loaded on-device LiteRT-LM GPU model (Qwen 3 / Gemma 4) with optional \$0 live web RAG context.", mapOf("question" to "Question to answer"), optionalProps = mapOf("use_web_rag" to "true (default) or false")))
        add(fnDecl("check_otp_status", "Check whether a fresh OTP is stored locally in RAM (returns metadata ONLY — ZERO digits are sent to the server).", emptyMap()))
        add(fnDecl("enter_otp_locally", "ZERO-SERVER OTP injector. ALWAYS ask the user for confirmation first ('OTP কি এন্টার করাবো?' / 'Should I enter the OTP?'). After user says Yes, reads the OTP strictly on-device from RAM (or briefly reads the latest SMS locally if empty) and injects it into the OTP field via Accessibility without sending any digits to the server.", emptyMap(), optionalProps = mapOf("read_messages_if_empty" to "true (default) or false")))
        add(fnDecl("open_keyboard_for_password", "Focus the password field so the user can type their own password privately, and return the localized spoken prompt telling them the keyboard is open.", emptyMap(), optionalProps = mapOf("language" to "bn, hi, or en")))
    }

    private fun fnDecl(
        name: String,
        description: String,
        props: Map<String, String>,
        optionalProps: Map<String, String> = emptyMap(),
    ): JsonObject =
        buildJsonObject {
            put("name", name)
            put("description", description)
            val allProps = props + optionalProps
            if (allProps.isNotEmpty()) {
                put(
                    "parameters",
                    buildJsonObject {
                        put("type", "OBJECT")
                        put(
                            "properties",
                            buildJsonObject {
                                allProps.forEach { (k, desc) ->
                                    put(k, buildJsonObject { put("type", "STRING"); put("description", desc) })
                                }
                            },
                        )
                        if (props.isNotEmpty()) {
                            put("required", buildJsonArray { props.keys.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                        }
                    },
                )
            }
        }

    fun buildSmsUri(to: String, body: String): String {
        val safeTo = to.trim().replace(" ", "")
        val encodedBody = java.net.URLEncoder.encode(body, "UTF-8").replace("+", "%20")
        return if (body.isBlank()) "smsto:$safeTo" else "smsto:$safeTo?body=$encodedBody"
    }

    suspend fun dispatch(context: Context, name: String, args: JsonObject): JsonObject {
        return when (name) {
            "open_app" -> handleOpenApp(context, args["app"]?.jsonPrimitive?.contentOrNull.orEmpty())
            "read_screen" -> handleReadScreen(args["force_ocr"]?.jsonPrimitive?.contentOrNull.equals("true", ignoreCase = true))
            "tap_text" -> handleTapText(
                label = args["label"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                fallbackGoal = args["fallback_goal"]?.jsonPrimitive?.contentOrNull,
            )
            "type_text" -> handleTypeText(
                text = args["text"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                target = args["target"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                submit = args["submit"]?.jsonPrimitive?.contentOrNull.equals("true", ignoreCase = true),
            )
            "open_uri" -> handleOpenUri(args["uri"]?.jsonPrimitive?.contentOrNull.orEmpty())
            "fast_whatsapp_message" -> {
                val rawTo = args["to"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val resolvedTo = ContactsAndCommsHub.findContact(context, rawTo)?.phoneNumber ?: rawTo
                val (ok, msg) = FastMessagingPilot.sendWhatsAppDirect(
                    context = context,
                    recipient = resolvedTo,
                    message = args["message"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    autoSend = !args["auto_send"]?.jsonPrimitive?.contentOrNull.equals("false", ignoreCase = true),
                )
                buildJsonObject { put("ok", ok); put("result", msg) }
            }
            "fast_sms" -> {
                val rawTo = args["to"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val resolvedTo = ContactsAndCommsHub.findContact(context, rawTo)?.phoneNumber ?: rawTo
                val (ok, msg) = FastMessagingPilot.sendSmsDirect(
                    recipient = resolvedTo,
                    message = args["message"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    autoSend = !args["auto_send"]?.jsonPrimitive?.contentOrNull.equals("false", ignoreCase = true),
                )
                buildJsonObject { put("ok", ok); put("result", msg) }
            }
            "run_agent_task" -> handleRunAgentTask(args["goal"]?.jsonPrimitive?.contentOrNull.orEmpty())
            "scroll_screen" -> handleScroll(args["direction"]?.jsonPrimitive?.contentOrNull.orEmpty())
            "go_home" -> handleGlobal(GlobalAction.HOME, "home")
            "go_back" -> handleGlobal(GlobalAction.BACK, "back")
            "get_device_info" -> handleDeviceInfo(context)
            "ocr_screen" -> handleOcr(args["script"]?.jsonPrimitive?.contentOrNull ?: "auto")
            "remember_mistake" -> handleRememberMistake(
                args["wrong"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                args["right"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
            "knowledge_lookup" -> handleKnowledgeLookup(
                topic = args["topic"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                showHud = !args["show_hud"]?.jsonPrimitive?.contentOrNull.equals("false", ignoreCase = true),
            )
            "show_holo_lesson" -> handleShowHoloLesson(
                kind = args["kind"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                number = args["number"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 2,
            )
            "show_numbers" -> {
                val max = args["max_badges"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 48
                val (ok, msg) = VisibleVoiceTap.showNumbers(max)
                buildJsonObject { put("ok", ok); put("result", msg) }
            }
            "tap_number" -> {
                val num = args["number"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                    ?: return err("Missing badge number.")
                val (ok, msg) = VisibleVoiceTap.tapNumber(num)
                buildJsonObject { put("ok", ok); put("result", msg) }
            }
            "hide_numbers" -> {
                val (ok, msg) = VisibleVoiceTap.hideNumbers()
                buildJsonObject { put("ok", ok); put("result", msg) }
            }
            "system_setting" -> {
                val res = SystemSettingsHub.dispatchUnified(
                    context = context,
                    action = args["action"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    value = args["value"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    extra = args["extra"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                )
                buildJsonObject { put("ok", res.ok); put("result", res.detail) }
            }
            "window_control" -> {
                val res = WindowControlHub.perform(args["action"]?.jsonPrimitive?.contentOrNull.orEmpty())
                buildJsonObject { put("ok", res.ok); put("result", res.detail) }
            }
            "save_contact_alias" -> {
                val alias = args["alias"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val num = args["number"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val saved = ContactsAndCommsHub.saveAlias(context, alias, alias, num)
                    ?: return err("Invalid alias or phone number.")
                buildJsonObject { put("ok", true); put("alias", saved.contactName); put("phone", saved.phoneNumber) }
            }
            "find_contact" -> {
                val q = args["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val match = ContactsAndCommsHub.findContact(context, q)
                    ?: return err("No saved contact found for '$q'.")
                buildJsonObject { put("ok", true); put("name", match.contactName); put("phone", match.phoneNumber) }
            }
            "dial_contact" -> {
                val (ok, msg) = ContactsAndCommsHub.openDialer(context, args["query"]?.jsonPrimitive?.contentOrNull.orEmpty())
                buildJsonObject { put("ok", ok); put("result", msg) }
            }
            "list_macros" -> {
                val all = MacroHub.listAll(context)
                buildJsonObject {
                    put("ok", true)
                    put("macros", all.joinToString(" | ") { "${it.name}: ${it.description}" })
                }
            }
            "run_macro" -> {
                val (ok, msg) = MacroHub.run(context, args["name"]?.jsonPrimitive?.contentOrNull.orEmpty())
                buildJsonObject { put("ok", ok); put("result", msg) }
            }
            "toggle_ai_cursor" -> {
                val enabled = !args["enabled"]?.jsonPrimitive?.contentOrNull.equals("false", ignoreCase = true)
                LuimasCursorManager.setEnabled(context, enabled)
                buildJsonObject { put("ok", true); put("enabled", enabled) }
            }
            "toggle_floating_companion" -> {
                val enabled = !args["enabled"]?.jsonPrimitive?.contentOrNull.equals("false", ignoreCase = true)
                val ok = FloatingCompanionManager.setEnabled(context, enabled)
                buildJsonObject {
                    put("ok", ok)
                    put("enabled", enabled)
                    put("note", if (ok) "Updated floating 3D companion." else "Accessibility service is off.")
                }
            }
            "reels_and_media" -> {
                val (ok, msg) = MediaAndReelsPilot.perform(context, args["action"]?.jsonPrimitive?.contentOrNull.orEmpty())
                buildJsonObject { put("ok", ok); put("result", msg) }
            }
            "file_ops" -> {
                val action = args["action"]?.jsonPrimitive?.contentOrNull.orEmpty().trim().lowercase()
                val path = args["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val query = args["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val res = when (action) {
                    "list" -> FileOpsHub.list(path)
                    "search" -> FileOpsHub.search(query, path.ifBlank { "Download" })
                    "mkdir" -> FileOpsHub.mkdir(path)
                    "soft_delete" -> FileOpsHub.softDelete(context, path)
                    "remove_bg" -> FileOpsHub.removeBackground(path)
                    else -> return err("Unknown file_ops action '$action'.")
                }
                buildJsonObject { put("ok", res.ok); put("path", res.path); put("result", res.detail) }
            }
            "screen_memory" -> {
                val q = args["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val items = if (q.isNotBlank()) LiveScreenMemoryEngine.search(q) else LiveScreenMemoryEngine.recent(3)
                buildJsonObject {
                    put("ok", items.isNotEmpty())
                    put("entries", items.joinToString("\n---\n") { "[${it.packageName}] ${it.textSnippet.take(400)}" })
                }
            }
            "mark_screen" -> {
                val ok = ScreenMarker.start()
                buildJsonObject { put("ok", ok); put("note", if (ok) "Touch-to-Mark overlay opened." else "Accessibility service is off.") }
            }
            "what_is_marked" -> {
                val lbl = ScreenMarker.lastMarkedLabel
                buildJsonObject {
                    put("ok", lbl.isNotBlank())
                    put("label", lbl)
                    put("x", ScreenMarker.lastMarkedCenterX)
                    put("y", ScreenMarker.lastMarkedCenterY)
                }
            }
            "list_apps" -> handleListApps(args["query"]?.jsonPrimitive?.contentOrNull.orEmpty())
            "youtube_search" -> handleYouTubeSearch(args["query"]?.jsonPrimitive?.contentOrNull.orEmpty())
            "memory_recall" -> handleMemoryRecall(args["query"]?.jsonPrimitive?.contentOrNull.orEmpty())
            "memory_save" -> handleMemorySave(
                fact = args["fact"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                kindRaw = args["kind"]?.jsonPrimitive?.contentOrNull,
            )
            "ask_offline_brain" -> handleAskOfflineBrain(
                question = args["question"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                useWebRag = !args["use_web_rag"]?.jsonPrimitive?.contentOrNull.equals("false", ignoreCase = true),
            )
            "check_otp_status" -> handleCheckOtpStatus(context)
            "enter_otp_locally" -> handleEnterOtpLocally(
                context = context,
                readMessagesIfEmpty = !args["read_messages_if_empty"]?.jsonPrimitive?.contentOrNull.equals("false", ignoreCase = true),
            )
            "open_keyboard_for_password" -> handleOpenPasswordKeyboard(
                language = args["language"]?.jsonPrimitive?.contentOrNull ?: "auto",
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

    private suspend fun handleReadScreen(forceOcr: Boolean): JsonObject {
        val res = AdaptiveScreenPilot.smartInspectScreen(forceOcr)
        if (!res.ok) return err(res.treeText)
        return buildJsonObject {
            put("ok", true)
            put("package", res.packageName)
            put("labeled_controls", res.labeledControls)
            put("ocr_fallback_used", res.ocrFallbackUsed)
            put("screen", res.treeText)
            if (res.ocrText.isNotBlank()) put("ocr_text", res.ocrText)
        }
    }

    private suspend fun handleTapText(label: String, fallbackGoal: String?): JsonObject {
        val res = AdaptiveScreenPilot.smartTap(label, escalateGoalIfFailed = fallbackGoal)
        return buildJsonObject {
            put("ok", res.ok)
            put("verified", res.verified)
            put("tier", res.tier.wire)
            put("tapped", res.targetLabel)
            put("escalated_to_agent", res.escalatedToAgent)
            put("detail", res.detail)
        }
    }

    private suspend fun handleTypeText(text: String, target: String, submit: Boolean): JsonObject {
        if (text.isEmpty()) return err("Missing text to type.")
        val svc = PhoneUseAccessibilityService.instance ?: return err("Accessibility service is off.")
        val snap = svc.controller.snapshot()
        val compressed = TreeCompressor.compress(snap, maxElements = 220)
        val chosenIdx = if (target.isNotBlank()) {
            val candidates = compressed.elements.entries
                .filter { it.value.editable }
                .mapNotNull { (idx, _) -> compressed.fullLabels[idx]?.let { idx.toString() to it } }
            CrossScriptMatcher.rankCandidates(target, candidates, minScore = 0.55f)
                .firstOrNull()?.id?.toIntOrNull()
        } else {
            compressed.elements.entries.firstOrNull { it.value.editable && it.value.focused }?.key
                ?: compressed.elements.entries.firstOrNull { it.value.editable }?.key
        }
        val node = chosenIdx?.let { compressed.elements[it] } ?: return err("No editable text field found on screen.")
        val fieldMeta = listOfNotNull(node.hint, node.contentDescription, node.viewId, chosenIdx.let { compressed.fullLabels[it] }).joinToString(" ")
        if (LocalOtpVault.isOtpField(fieldMeta)) {
            return buildJsonObject {
                put("ok", false)
                put("handoff", "otp_confirm_required")
                put("message", "OTP field detected. Ask the user for confirmation ('OTP কি এন্টার করাবো?' / 'Should I enter the OTP?') and call enter_otp_locally when they say Yes — NEVER ask them to send OTP digits to the server.")
            }
        }
        if (LocalOtpVault.isPasswordOnlyField(node.password, fieldMeta)) {
            val (px, py) = compressed.tapPoint(chosenIdx)
            val focused = svc.controller.click(node) || svc.controller.tap(px, py)
            return buildJsonObject {
                put("ok", false)
                put("handoff", "password_keyboard")
                put("focused", focused)
                put("prompt_bn", LocalOtpVault.passwordKeyboardPrompt("bn"))
                put("prompt_hi", LocalOtpVault.passwordKeyboardPrompt("hi"))
                put("prompt_en", LocalOtpVault.passwordKeyboardPrompt("en"))
                put("message", "Password field kept private. Keyboard opened — speak the matching prompt asking the user to enter their password.")
            }
        }
        val typed = svc.controller.setText(node, text)
        var submitted = false
        if (typed && submit) {
            val refreshed = TreeCompressor.compress(svc.controller.snapshot(), maxElements = 220)
            val sendCandidates = refreshed.fullLabels.entries.map { (idx, lbl) -> idx.toString() to lbl }
            val sendMatch = CrossScriptMatcher.rankCandidates("send", sendCandidates, minScore = 0.72f).firstOrNull()
                ?: CrossScriptMatcher.rankCandidates("search", sendCandidates, minScore = 0.72f).firstOrNull()
            if (sendMatch != null) {
                val sIdx = sendMatch.id.toIntOrNull()
                val sNode = sIdx?.let { refreshed.elements[it] }
                if (sNode != null) {
                    val (sx, sy) = refreshed.tapPoint(sIdx)
                    submitted = svc.controller.click(sNode) || svc.controller.tap(sx, sy)
                }
            }
        }
        return buildJsonObject {
            put("ok", typed)
            put("typed_length", text.length)
            put("submitted", submitted)
        }
    }

    private suspend fun handleOpenUri(rawUri: String): JsonObject {
        val uri = rawUri.trim()
        if (uri.isEmpty()) return err("Missing URI.")
        val svc = PhoneUseAccessibilityService.instance ?: return err("Accessibility service is off.")
        val ok = svc.controller.openUri(uri)
        return buildJsonObject { put("ok", ok); put("uri", uri) }
    }

    private suspend fun handleComposeSms(to: String, body: String): JsonObject {
        if (to.isBlank() && body.isBlank()) return err("Provide recipient 'to' or message 'body'.")
        val svc = PhoneUseAccessibilityService.instance ?: return err("Accessibility service is off.")
        val uri = buildSmsUri(to, body)
        val ok = svc.controller.openUri(uri)
        return buildJsonObject {
            put("ok", ok)
            put("uri", uri)
            put("note", if (ok) "SMS composer opened with pre-filled text." else "Could not open SMS app.")
        }
    }

    private fun handleRunAgentTask(goal: String): JsonObject {
        val clean = goal.trim()
        if (clean.isEmpty()) return err("Missing task goal.")
        val started = runCatching {
            AppGraph.runner.send(
                conversationId = null,
                text = clean,
                source = Source.ASSIST,
            )
        }.getOrDefault(false)
        return buildJsonObject {
            put("ok", started)
            put("goal", clean)
            put("note", if (started) "Task handed off to Luimas AgentLoop." else "AgentLoop is busy or Accessibility service is off.")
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

    private suspend fun handleKnowledgeLookup(topic: String, showHud: Boolean): JsonObject {
        val clean = topic.trim()
        if (clean.isEmpty()) return err("Missing topic.")
        val brief = ParallelKnowledgeMatrix.lookup(clean)
        val hudShown = if (showHud && (brief.bullets.isNotEmpty() || brief.subtitle.isNotBlank())) {
            JarvisHoloOverlayManager.showBrief(
                brief,
                autoRead = !HomeGeminiLiveSession.isActiveState(HomeGeminiLiveSession.state.value),
            )
        } else {
            false
        }
        return buildJsonObject {
            put("ok", brief.bullets.isNotEmpty() || brief.summary.isNotBlank())
            put("title", brief.title)
            put("subtitle", brief.subtitle)
            put("bullet_count", brief.bullets.size)
            put("summary", brief.summary.take(1_800))
            put("sources", brief.platforms.joinToString(", "))
            put("hud_shown", hudShown)
        }
    }

    private fun handleShowHoloLesson(kind: String, number: Int): JsonObject {
        val lesson = VisualLessonEngine.buildByName(kind, number)
        val shown = JarvisHoloOverlayManager.showLesson(lesson)
        return buildJsonObject {
            put("ok", shown)
            put("title", lesson.title)
            put("cards", lesson.cards.size)
            put("note", if (shown) "Floating Holo HUD opened." else "Accessibility service is off.")
        }
    }

    private suspend fun handleListApps(rawQuery: String): JsonObject {
        val svc = PhoneUseAccessibilityService.instance ?: return err("Accessibility service is off.")
        val all = svc.controller.installedApps()
        val q = rawQuery.trim().lowercase()
        val filtered = if (q.isEmpty()) all else all.filter {
            it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
        }
        return buildJsonObject {
            put("ok", true)
            put("total_installed", all.size)
            put("matched_count", filtered.size)
            put("apps", filtered.take(30).joinToString(", ") { it.label })
        }
    }

    private suspend fun handleYouTubeSearch(rawQuery: String): JsonObject {
        val q = rawQuery.trim()
        if (q.isEmpty()) return err("Missing YouTube search query.")
        val svc = PhoneUseAccessibilityService.instance ?: return err("Accessibility service is off.")
        val encoded = java.net.URLEncoder.encode(q, "UTF-8")
        val ok = svc.controller.openUri("https://www.youtube.com/results?search_query=$encoded")
        return buildJsonObject {
            put("ok", ok)
            put("query", q)
            put("note", if (ok) "Opened YouTube search results for '$q'." else "Could not open YouTube.")
        }
    }

    private suspend fun handleMemoryRecall(query: String): JsonObject {
        val store = runCatching { AppGraph.memories }.getOrNull() ?: return err("Memory store unavailable.")
        val items = if (query.isBlank()) store.observeOnce().take(15) else store.candidates(query, 15)
        return buildJsonObject {
            put("ok", true)
            put("count", items.size)
            put("memories", items.joinToString("\n") { "- [${it.kind.wire}] ${it.text}" })
        }
    }

    private suspend fun handleMemorySave(fact: String, kindRaw: String?): JsonObject {
        val clean = fact.trim()
        if (clean.isEmpty()) return err("Missing fact to remember.")
        val store = runCatching { AppGraph.memories }.getOrNull() ?: return err("Memory store unavailable.")
        val kind = MemoryKind.fromWire(kindRaw) ?: MemoryKind.ME
        val res = store.add(NewMemory(text = clean, kind = kind))
        return buildJsonObject {
            put("ok", true)
            put("id", res.id)
            put("created", res.created)
            put("fact", clean)
        }
    }

    private suspend fun handleAskOfflineBrain(question: String, useWebRag: Boolean): JsonObject {
        val q = question.trim()
        if (q.isEmpty()) return err("Missing question.")
        if (OnDeviceLiteRtBrain.state.value.loadedModel == null) {
            return err("No offline LiteRT-LM model is currently loaded. Open Offline AI & Holo Hub to load Qwen/Gemma.")
        }
        val brief = if (useWebRag) runCatching { ParallelKnowledgeMatrix.lookup(q) }.getOrNull() else null
        val prompt = OfflineRagPrompt.build(q, brief)
        val out = StringBuilder()
        val res = OnDeviceLiteRtBrain.generate(prompt) { chunk -> out.append(chunk) }
        return res.fold(
            onSuccess = {
                buildJsonObject {
                    put("ok", true)
                    put("sources", brief?.platforms?.joinToString(" · ").orEmpty())
                    put("answer", out.toString().ifBlank { it }.take(2_000))
                }
            },
            onFailure = { e -> err(e.message ?: "Offline generation failed.") },
        )
    }

    private fun handleCheckOtpStatus(context: Context): JsonObject {
        val meta = LocalOtpVault.peekMetadata()
        val notifOn = PhoneUseNotificationListener.enabled(context)
        return buildJsonObject {
            put("ok", true)
            put("available", meta != null)
            put("digits", meta?.digits ?: 0)
            put("source", meta?.sourceKind ?: "none")
            put("age_seconds", meta?.ageSeconds ?: -1L)
            put("notification_access_enabled", notifOn)
        }
    }

    private suspend fun handleEnterOtpLocally(context: Context, readMessagesIfEmpty: Boolean): JsonObject {
        val res = LocalOtpInjector.injectLatestOtpLocally(context, readMessagesIfEmpty = readMessagesIfEmpty)
        return buildJsonObject {
            put("ok", res.ok)
            put("entered", res.entered)
            put("digits", res.digits)
            put("source", res.source)
            put("message", res.message)
        }
    }

    private suspend fun handleOpenPasswordKeyboard(language: String): JsonObject {
        val res = LocalOtpInjector.focusPasswordFieldAndPrompt(language)
        return buildJsonObject {
            put("ok", res.ok)
            put("focused", res.focused)
            put("prompt", res.prompt)
        }
    }

    private fun err(msg: String): JsonObject = buildJsonObject {
        put("ok", false)
        put("error", msg)
    }
}
