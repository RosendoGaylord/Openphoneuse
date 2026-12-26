package com.phoneuse.bridge

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * Validated LUIMAS_V1 action registry.
 * Backward compatible with all Phase 1 wire names (`open_app`, `read_screen`, `scroll`,
 * `type_text`, `tap`, `back`, `home`, `wait`, `finish`, `noop`) and extended with
 * Phase 2 semantic actions.
 */
enum class BridgeAction(val wireName: String) {
    // Phase 1 actions (preserved verbatim)
    NOOP("noop"),
    OPEN_APP("open_app"),
    READ_SCREEN("read_screen"),
    SCROLL("scroll"),
    TYPE_TEXT("type_text"),
    TAP("tap"),
    BACK("back"),
    HOME("home"),
    WAIT("wait"),
    FINISH("finish"),

    // Phase 2 semantic actions
    INSPECT_SCREEN("inspect_screen"),
    CLICK_ELEMENT("click_element"),
    ENTER_TEXT("enter_text"),
    GO_BACK("go_back"),
    GO_HOME("go_home"),
    SEARCH_WEB("search_web"),
    SPEAK("speak"),
    REQUEST_CONFIRMATION("request_confirmation"),
    TASK_COMPLETE("task_complete"),
    TASK_FAILED("task_failed"),

    // Phase 2.2 intelligent execution actions
    SCROLL_AND_CLICK("scroll_and_click"),
    ENTER_KEYPAD_SEQUENCE("enter_keypad_sequence"),
    EXECUTE_BATCH("execute_batch"),

    // Phase 2.4 structured read-only device info actions (no arbitrary shell execution)
    GET_BATTERY_INFO("get_battery_info"),
    GET_MEMORY_INFO("get_memory_info"),
    GET_STORAGE_INFO("get_storage_info"),
    GET_DEVICE_INFO("get_device_info"),
    GET_NETWORK_INFO("get_network_info"),
    RESOLVE_INSTALLED_APP("resolve_installed_app"),
    GET_FOREGROUND_ACTIVITY("get_foreground_activity"),

    // Phase 3.3 deterministic Settings destination action
    OPEN_SETTINGS("open_settings");

    val isTerminal: Boolean
        get() = this == FINISH || this == TASK_COMPLETE || this == TASK_FAILED

    companion object {
        fun fromWire(value: String): BridgeAction? =
            entries.firstOrNull { it.wireName == value.trim().lowercase(Locale.ROOT) }
    }
}

@Serializable
data class BridgeCommand(
    val protocol: String,
    @SerialName("task_id") val taskId: String,
    val action: String,
    val parameters: JsonObject = JsonObject(emptyMap()),
    @SerialName("step_index") val stepIndex: Int? = null,
    @SerialName("session_id") val sessionId: String? = null,
    @SerialName("parent_task_id") val parentTaskId: String? = null,
    @SerialName("request_id") val requestId: String? = null,
    @SerialName("requires_confirmation") val requiresConfirmation: Boolean? = null,
    @SerialName("timestamp_ms") val timestampMs: Long? = null,
) {
    val parsedAction: BridgeAction? get() = BridgeAction.fromWire(action)
}

@Serializable
data class BridgeResult(
    val protocol: String = BridgeConstants.PROTOCOL_VERSION,
    @SerialName("task_id") val taskId: String,
    val status: String,
    val result: String,
    @SerialName("error_code") val errorCode: String? = null,
    @SerialName("executor_used") val executorUsed: String? = null,
    val verified: Boolean? = null,
    val truncated: Boolean? = null,
    @SerialName("parent_task_id") val parentTaskId: String? = null,
    @SerialName("request_id") val requestId: String? = null,
    @SerialName("step_index") val stepIndex: Int? = null,
    val data: JsonObject? = null,
) {
    fun toJson(pretty: Boolean = false): String {
        val serializer = if (pretty) BridgeJson.pretty else BridgeJson.compact
        return serializer.encodeToString(BridgeResult.serializer(), this)
    }

    companion object {
        const val STATUS_SUCCESS = "success"
        const val STATUS_ERROR = "error"
        const val STATUS_DENIED = "denied"
        const val STATUS_NEEDS_CONFIRMATION = "needs_confirmation"
        const val STATUS_CANCELLED = "cancelled"
        const val STATUS_TIMEOUT = "timeout"

        fun success(
            taskId: String,
            result: String,
            executor: ExecutionBackend? = null,
            verified: Boolean? = null,
            truncated: Boolean = false,
            data: JsonObject? = null,
            parentTaskId: String? = null,
            requestId: String? = null,
            stepIndex: Int? = null,
        ) = BridgeResult(
            taskId = taskId,
            status = STATUS_SUCCESS,
            result = result,
            executorUsed = executor?.name?.lowercase(Locale.ROOT),
            verified = verified,
            truncated = truncated.takeIf { it },
            parentTaskId = parentTaskId,
            requestId = requestId,
            stepIndex = stepIndex,
            data = data,
        )

        fun failure(
            taskId: String,
            status: String,
            result: String,
            errorCode: String,
            executor: ExecutionBackend? = null,
            parentTaskId: String? = null,
            requestId: String? = null,
            stepIndex: Int? = null,
        ) = BridgeResult(
            taskId = taskId,
            status = status,
            result = result,
            errorCode = errorCode,
            executorUsed = executor?.name?.lowercase(Locale.ROOT),
            parentTaskId = parentTaskId,
            requestId = requestId,
            stepIndex = stepIndex,
        )
    }
}

object BridgeJson {
    val strict: Json = Json {
        ignoreUnknownKeys = false
        isLenient = false
        explicitNulls = false
    }

    val compact: Json = Json {
        encodeDefaults = true
        explicitNulls = false
    }

    val pretty: Json = Json {
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }
}

sealed interface CommandValidationResult {
    data class Valid(val command: BridgeCommand, val action: BridgeAction) : CommandValidationResult
    data class Invalid(
        val errorCode: String,
        val reason: String,
        val action: BridgeAction? = null,
        val expectedSchema: String? = null,
    ) : CommandValidationResult
}

data class ParamSchema(
    val name: String,
    val type: String,
    val required: Boolean,
    val constraints: String,
)

data class ActionSchema(
    val action: BridgeAction,
    val description: String,
    val params: List<ParamSchema>,
    val exampleJson: String,
    val notes: String = "",
) {
    val allowedParamNames: Set<String> = params.mapTo(LinkedHashSet()) { it.name }

    /** Compact single-line representation used in AI prompts and correction messages. */
    fun compactSpec(): String {
        val paramPart = if (params.isEmpty()) {
            "{}"
        } else {
            params.joinToString(", ") { p ->
                val mark = if (p.required) "*" else "?"
                "${p.name}$mark:${p.type}"
            }
        }
        return "${action.wireName}($paramPart)"
    }

    /** Detailed targeted hint sent back to ChatGPT on validation errors for this action. */
    fun correctionHint(): String = buildString {
        append("Valid schema for '${action.wireName}': ")
        if (params.isEmpty()) {
            append("parameters must be empty {}.")
        } else {
            append(
                params.joinToString("; ") { p ->
                    val req = if (p.required) "REQUIRED" else "optional"
                    "${p.name} ($req, ${p.type}: ${p.constraints})"
                },
            )
            append(".")
        }
        if (notes.isNotEmpty()) append(" $notes")
        append(" Example: $exampleJson")
    }
}

/**
 * Single source of truth for LUIMAS_V1 action parameter schemas.
 * Both [BridgeSchemaValidator] and AI-facing prompts in [AutonomousBridgeLoop] read from here
 * so runtime validation and prompt instructions can never drift.
 */
object BridgeActionRegistry {
    val schemas: Map<BridgeAction, ActionSchema> = listOf(
        ActionSchema(
            action = BridgeAction.OPEN_APP,
            description = "Launch an Android app by exact package name (NOT app_name or package_name)",
            params = listOf(
                ParamSchema("package", "string", required = true, constraints = "valid Android package name, e.g. com.android.settings"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_1","action":"open_app","parameters":{"package":"com.android.settings"}}""",
        ),
        ActionSchema(
            action = BridgeAction.INSPECT_SCREEN,
            description = "Inspect current target app UI hierarchy (redacted)",
            params = listOf(
                ParamSchema("max_nodes", "int", required = false, constraints = "10..2000"),
                ParamSchema("include_bounds", "bool", required = false, constraints = "true|false"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_2","action":"inspect_screen","parameters":{"max_nodes":120}}""",
        ),
        ActionSchema(
            action = BridgeAction.READ_SCREEN,
            description = "Read visible text from current target app (redacted)",
            params = listOf(
                ParamSchema("max_nodes", "int", required = false, constraints = "10..2000"),
                ParamSchema("include_bounds", "bool", required = false, constraints = "true|false"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_2","action":"read_screen","parameters":{}}""",
        ),
        ActionSchema(
            action = BridgeAction.CLICK_ELEMENT,
            description = "Click a UI element semantically (prefer target_text, content_desc, or resource_id)",
            params = listOf(
                ParamSchema("target_text", "string", required = false, constraints = "non-blank visible text"),
                ParamSchema("content_desc", "string", required = false, constraints = "non-blank accessibility label"),
                ParamSchema("resource_id", "string", required = false, constraints = "non-blank viewId"),
                ParamSchema("index", "int", required = false, constraints = ">= 0"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_3","action":"click_element","parameters":{"target_text":"Network & internet"}}""",
            notes = "At least one of target_text, content_desc, resource_id, or index is required.",
        ),
        ActionSchema(
            action = BridgeAction.ENTER_TEXT,
            description = "Type text into a non-sensitive input field",
            params = listOf(
                ParamSchema("text", "string", required = true, constraints = "max 2000 chars"),
                ParamSchema("target_hint", "string", required = false, constraints = "field hint/label"),
                ParamSchema("resource_id", "string", required = false, constraints = "viewId"),
                ParamSchema("content_desc", "string", required = false, constraints = "accessibility label"),
                ParamSchema("index", "int", required = false, constraints = ">= 0"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_3","action":"enter_text","parameters":{"text":"hello","target_hint":"Search"}}""",
        ),
        ActionSchema(
            action = BridgeAction.SCROLL,
            description = "Scroll the current target screen (executes bounded sequence locally with movement verification)",
            params = listOf(
                ParamSchema("direction", "string", required = true, constraints = "up|down|left|right"),
                ParamSchema("amount", "int", required = false, constraints = "1..10"),
                ParamSchema("slow", "bool", required = false, constraints = "true|false"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_3","action":"scroll","parameters":{"direction":"down","amount":5,"slow":true}}""",
        ),
        ActionSchema(
            action = BridgeAction.GO_BACK,
            description = "Navigate back in the current target app",
            params = emptyList(),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_4","action":"go_back","parameters":{}}""",
        ),
        ActionSchema(
            action = BridgeAction.GO_HOME,
            description = "Go to the Android home screen",
            params = emptyList(),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_4","action":"go_home","parameters":{}}""",
        ),
        ActionSchema(
            action = BridgeAction.WAIT,
            description = "Pause briefly for UI settling",
            params = listOf(
                ParamSchema("duration_ms", "int", required = true, constraints = "100..10000"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_4","action":"wait","parameters":{"duration_ms":500}}""",
        ),
        ActionSchema(
            action = BridgeAction.SEARCH_WEB,
            description = "Open browser with a Google search query",
            params = listOf(
                ParamSchema("query", "string", required = true, constraints = "1..300 non-blank chars"),
                ParamSchema("browser_package", "string", required = false, constraints = "valid Android package"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_2","action":"search_web","parameters":{"query":"Android 16 features"}}""",
        ),
        ActionSchema(
            action = BridgeAction.SPEAK,
            description = "Speak text aloud via Luimas TTS",
            params = listOf(
                ParamSchema("text", "string", required = true, constraints = "1..1000 non-blank chars"),
                ParamSchema("language", "string", required = false, constraints = "BCP-47 tag, e.g. en-IN, bn-IN, hi-IN, en-US"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_3","action":"speak","parameters":{"text":"Settings opened","language":"en-IN"}}""",
        ),
        ActionSchema(
            action = BridgeAction.REQUEST_CONFIRMATION,
            description = "Pause and ask the user to Approve/Deny a sensitive action",
            params = listOf(
                ParamSchema("reason", "string", required = true, constraints = "1..500 non-blank chars"),
                ParamSchema("category", "string", required = false, constraints = "MONEY|SECURITY|DELETE|SEND|BOOKING|PRIVACY|OTHER"),
                ParamSchema("pending_action", "string", required = false, constraints = "description of action awaiting approval"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_3","action":"request_confirmation","parameters":{"category":"BOOKING","reason":"Confirm booking"}}""",
        ),
        ActionSchema(
            action = BridgeAction.TASK_COMPLETE,
            description = "Finish the task after required device actions are verified",
            params = listOf(
                ParamSchema("summary", "string", required = false, constraints = "short summary of verified outcome"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_done","action":"task_complete","parameters":{"summary":"Opened Settings and verified screen"}}""",
        ),
        ActionSchema(
            action = BridgeAction.TASK_FAILED,
            description = "Abort the task safely with an explanation",
            params = listOf(
                ParamSchema("reason", "string", required = true, constraints = "non-blank failure reason"),
                ParamSchema("error_code", "string", required = false, constraints = "short machine code"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_fail","action":"task_failed","parameters":{"reason":"Target app not installed"}}""",
        ),
        ActionSchema(
            action = BridgeAction.NOOP,
            description = "No-op acknowledgement (used for diagnostics)",
            params = listOf(
                ParamSchema("reason", "string", required = false, constraints = "optional note"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"diag_01","action":"noop","parameters":{"reason":"ok"}}""",
        ),
        ActionSchema(
            action = BridgeAction.SCROLL_AND_CLICK,
            description = "Scroll locally until a semantic element is visible, then click it (saves AI round trips)",
            params = listOf(
                ParamSchema("target_text", "string", required = false, constraints = "non-blank visible text"),
                ParamSchema("content_desc", "string", required = false, constraints = "non-blank accessibility label"),
                ParamSchema("resource_id", "string", required = false, constraints = "non-blank viewId"),
                ParamSchema("direction", "string", required = false, constraints = "up|down|left|right (default down)"),
                ParamSchema("max_scrolls", "int", required = false, constraints = "1..6 (default 4)"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_2","action":"scroll_and_click","parameters":{"target_text":"Battery","direction":"down","max_scrolls":4}}""",
            notes = "At least one of target_text, content_desc, or resource_id is required.",
        ),
        ActionSchema(
            action = BridgeAction.ENTER_KEYPAD_SEQUENCE,
            description = "Press native digit/operator keypad buttons in custom formula apps (e.g. Calculator)",
            params = listOf(
                ParamSchema("expression", "string", required = true, constraints = "1..64 math chars [0-9+-*/×÷.%() ]"),
                ParamSchema("clear_first", "bool", required = false, constraints = "true|false (default true)"),
                ParamSchema("press_equals", "bool", required = false, constraints = "true|false (default true)"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_2","action":"enter_keypad_sequence","parameters":{"expression":"256*48","clear_first":true,"press_equals":true}}""",
        ),
        ActionSchema(
            action = BridgeAction.EXECUTE_BATCH,
            description = "Execute 1..8 validated single LUIMAS_V1 sub-commands locally in sequence",
            params = listOf(
                ParamSchema("steps", "array", required = true, constraints = "1..8 valid LUIMAS_V1 command objects (no nested execute_batch)"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"batch_1","action":"execute_batch","parameters":{"steps":[{"protocol":"LUIMAS_V1","task_id":"b1_s1","action":"open_app","parameters":{"package":"com.android.settings"}},{"protocol":"LUIMAS_V1","task_id":"b1_s2","action":"inspect_screen","parameters":{}}]}}""",
        ),
        // Phase 1 backward-compatible aliases (still validated strictly, not preferred in new prompts)
        ActionSchema(
            action = BridgeAction.TYPE_TEXT,
            description = "Alias of enter_text (backward compatibility)",
            params = listOf(
                ParamSchema("text", "string", required = true, constraints = "max 2000 chars"),
                ParamSchema("target_hint", "string", required = false, constraints = "field hint/label"),
                ParamSchema("resource_id", "string", required = false, constraints = "viewId"),
                ParamSchema("content_desc", "string", required = false, constraints = "accessibility label"),
                ParamSchema("index", "int", required = false, constraints = ">= 0"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_3","action":"type_text","parameters":{"text":"hello"}}""",
        ),
        ActionSchema(
            action = BridgeAction.TAP,
            description = "Legacy tap (prefer click_element)",
            params = listOf(
                ParamSchema("index", "int", required = false, constraints = ">= 0"),
                ParamSchema("target_text", "string", required = false, constraints = "non-blank text"),
                ParamSchema("x", "int", required = false, constraints = "0..10000"),
                ParamSchema("y", "int", required = false, constraints = "0..10000"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_3","action":"tap","parameters":{"target_text":"OK"}}""",
        ),
        ActionSchema(
            action = BridgeAction.BACK,
            description = "Alias of go_back",
            params = emptyList(),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_4","action":"back","parameters":{}}""",
        ),
        ActionSchema(
            action = BridgeAction.HOME,
            description = "Alias of go_home",
            params = emptyList(),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_4","action":"home","parameters":{}}""",
        ),
        ActionSchema(
            action = BridgeAction.FINISH,
            description = "Alias of task_complete",
            params = listOf(
                ParamSchema("summary", "string", required = false, constraints = "short summary"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"step_done","action":"finish","parameters":{"summary":"Done"}}""",
        ),
        ActionSchema(
            action = BridgeAction.GET_BATTERY_INFO,
            description = "Read battery %, charging status, temperature, and health via native API",
            params = emptyList(),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"info_1","action":"get_battery_info","parameters":{}}""",
        ),
        ActionSchema(
            action = BridgeAction.GET_MEMORY_INFO,
            description = "Read total and available RAM via native API",
            params = emptyList(),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"info_2","action":"get_memory_info","parameters":{}}""",
        ),
        ActionSchema(
            action = BridgeAction.GET_STORAGE_INFO,
            description = "Read internal storage total and available GB via native API",
            params = emptyList(),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"info_3","action":"get_storage_info","parameters":{}}""",
        ),
        ActionSchema(
            action = BridgeAction.GET_DEVICE_INFO,
            description = "Read device model, manufacturer, and Android version",
            params = emptyList(),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"info_4","action":"get_device_info","parameters":{}}""",
        ),
        ActionSchema(
            action = BridgeAction.GET_NETWORK_INFO,
            description = "Read active network connectivity and transport",
            params = emptyList(),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"info_5","action":"get_network_info","parameters":{}}""",
        ),
        ActionSchema(
            action = BridgeAction.RESOLVE_INSTALLED_APP,
            description = "Resolve an installed app name to its package name",
            params = listOf(
                ParamSchema("query", "string", required = true, constraints = "1..80 non-blank chars"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"info_6","action":"resolve_installed_app","parameters":{"query":"calculator"}}""",
        ),
        ActionSchema(
            action = BridgeAction.GET_FOREGROUND_ACTIVITY,
            description = "Read the current foreground package and activity component",
            params = emptyList(),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"info_7","action":"get_foreground_activity","parameters":{}}""",
        ),
        ActionSchema(
            action = BridgeAction.OPEN_SETTINGS,
            description = "Open a standard Android Settings destination directly (supports OEM delegation e.g. com.oplus.battery)",
            params = listOf(
                ParamSchema("destination", "string", required = true, constraints = "battery|wifi|bluetooth|display|sound|storage|apps|location|accessibility|notifications|about|root"),
            ),
            exampleJson = """{"protocol":"LUIMAS_V1","task_id":"set_1","action":"open_settings","parameters":{"destination":"battery"}}""",
        ),
    ).associateBy { it.action }

    /** Preferred Phase 3.3 actions advertised in AI prompts (omits legacy aliases to keep prompts compact). */
    val promptActions: List<BridgeAction> = listOf(
        BridgeAction.OPEN_APP,
        BridgeAction.OPEN_SETTINGS,
        BridgeAction.INSPECT_SCREEN,
        BridgeAction.READ_SCREEN,
        BridgeAction.CLICK_ELEMENT,
        BridgeAction.SCROLL_AND_CLICK,
        BridgeAction.ENTER_TEXT,
        BridgeAction.ENTER_KEYPAD_SEQUENCE,
        BridgeAction.SCROLL,
        BridgeAction.GO_BACK,
        BridgeAction.GO_HOME,
        BridgeAction.WAIT,
        BridgeAction.SEARCH_WEB,
        BridgeAction.SPEAK,
        BridgeAction.GET_BATTERY_INFO,
        BridgeAction.GET_MEMORY_INFO,
        BridgeAction.GET_STORAGE_INFO,
        BridgeAction.GET_DEVICE_INFO,
        BridgeAction.GET_NETWORK_INFO,
        BridgeAction.RESOLVE_INSTALLED_APP,
        BridgeAction.GET_FOREGROUND_ACTIVITY,
        BridgeAction.EXECUTE_BATCH,
        BridgeAction.REQUEST_CONFIRMATION,
        BridgeAction.TASK_COMPLETE,
        BridgeAction.TASK_FAILED,
        BridgeAction.NOOP,
    )

    fun schemaFor(action: BridgeAction): ActionSchema = schemas.getValue(action)

    /**
     * Compact schema catalog generated directly from [schemas] for AI prompts.
     * Uses `*` for required params and `?` for optional params.
     */
    fun compactPromptCatalog(): String = buildString {
        append("Schemas (*=req, ?=opt; NO extra keys): ")
        append(promptActions.joinToString(" | ") { schemaFor(it).compactSpec() })
        append(". ")
        append("Rules: open_app uses {\"package\":\"exact.pkg\"} (never package_name/app_name); ")
        append("open_settings uses {\"destination\":\"root|battery|wifi|bluetooth|display|sound|storage|apps|location|accessibility|notifications|about\"} directly (root for main Settings); ")
        append("scroll direction=up|down|left|right (amount 1..10, slow=bool; executes bounded sequence locally); ")
        append("scroll_and_click scrolls locally (max_scrolls 1..6) to click target_text/content_desc/resource_id; ")
        append("enter_keypad_sequence presses native calculator keys (avoid enter_text on calculators); ")
        append("execute_batch bundles 1..8 valid sub-commands; ")
        append("request_confirmation category=MONEY|SECURITY|DELETE|SEND|BOOKING|PRIVACY|OTHER; ")
        append("keep task_id unique (^[a-zA-Z0-9._-]{1,64}$); echo parent_task_id & request_id. ")
        append("Ex: ")
        append("""{"protocol":"LUIMAS_V1","task_id":"s1","action":"open_app","parameters":{"package":"com.android.settings"}} | """)
        append("""{"protocol":"LUIMAS_V1","task_id":"s2","action":"task_complete","parameters":{"summary":"verified"}} | """)
        append("""{"protocol":"LUIMAS_V1","task_id":"s2","action":"task_failed","parameters":{"reason":"why"}}.""")
    }

    /** Generates a concise correction hint for the specific rejected action (or full catalog if unknown). */
    fun schemaHintForError(action: BridgeAction?): String =
        action?.let { schemaFor(it).correctionHint() } ?: compactPromptCatalog()
}

/**
 * Strict schema validator for LUIMAS_V1 commands (Phase 1 + Phase 2 actions).
 * Rejects unknown top-level keys, unknown parameter keys, shell actions, and malformed bounds.
 * Reads allowed parameter keys exclusively from [BridgeActionRegistry].
 */
object BridgeSchemaValidator {
    private val taskIdRegex = Regex("""^[a-zA-Z0-9._-]{1,64}$""")
    private val packageRegex = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$""")
    private val validDirections = setOf("up", "down", "left", "right")
    private val validConfirmCategories = setOf("MONEY", "SECURITY", "DELETE", "SEND", "BOOKING", "PRIVACY", "OTHER")

    private val allowedTopKeys = setOf(
        "protocol", "task_id", "action", "parameters",
        "step_index", "session_id", "parent_task_id", "request_id",
        "requires_confirmation", "timestamp_ms",
    )

    private val allowedParamKeys: Map<BridgeAction, Set<String>> =
        BridgeActionRegistry.schemas.mapValues { it.value.allowedParamNames }

    private val forbiddenActions = setOf(
        "shell", "exec", "sh", "bash", "cmd", "su", "run_shell", "adb", "eval",
        "install_apk", "uninstall_app", "delete_file", "wipe", "factory_reset",
    )

    fun validate(command: BridgeCommand, rawObject: JsonObject? = null): CommandValidationResult {
        if (rawObject != null) {
            val unknownTop = rawObject.keys - allowedTopKeys
            if (unknownTop.isNotEmpty()) {
                return CommandValidationResult.Invalid(
                    "UNKNOWN_FIELD",
                    "Unknown command field(s): ${unknownTop.sorted().joinToString()}",
                    expectedSchema = "Allowed top-level keys: ${allowedTopKeys.sorted().joinToString()}",
                )
            }
        }
        if (command.protocol != BridgeConstants.PROTOCOL_VERSION) {
            return CommandValidationResult.Invalid(
                "UNSUPPORTED_PROTOCOL",
                "Expected protocol '${BridgeConstants.PROTOCOL_VERSION}', got '${command.protocol}'",
                expectedSchema = "Set \"protocol\": \"${BridgeConstants.PROTOCOL_VERSION}\"",
            )
        }
        if (!taskIdRegex.matches(command.taskId)) {
            return CommandValidationResult.Invalid(
                "INVALID_TASK_ID",
                "task_id must match ${taskIdRegex.pattern}",
            )
        }
        val normalizedAction = command.action.trim().lowercase(Locale.ROOT)
        if (normalizedAction in forbiddenActions) {
            return CommandValidationResult.Invalid(
                "FORBIDDEN_ACTION",
                "Action '$normalizedAction' is prohibited: unrestricted shell/destructive execution is not exposed",
            )
        }
        val action = BridgeAction.fromWire(normalizedAction)
            ?: return CommandValidationResult.Invalid(
                "UNKNOWN_ACTION",
                "Unsupported action '${command.action}'",
                expectedSchema = BridgeActionRegistry.compactPromptCatalog(),
            )
        if (command.stepIndex != null && command.stepIndex !in 0..1000) {
            return CommandValidationResult.Invalid("INVALID_STEP_INDEX", "step_index out of range 0..1000", action = action)
        }
        command.sessionId?.let {
            if (!taskIdRegex.matches(it)) {
                return CommandValidationResult.Invalid("INVALID_SESSION_ID", "session_id must match ${taskIdRegex.pattern}", action = action)
            }
        }
        command.parentTaskId?.let {
            if (!taskIdRegex.matches(it)) {
                return CommandValidationResult.Invalid("INVALID_PARENT_TASK_ID", "parent_task_id must match ${taskIdRegex.pattern}", action = action)
            }
        }
        command.requestId?.let {
            if (!taskIdRegex.matches(it)) {
                return CommandValidationResult.Invalid("INVALID_REQUEST_ID", "request_id must match ${taskIdRegex.pattern}", action = action)
            }
        }

        val allowedParams = allowedParamKeys.getValue(action)
        val unknownParams = command.parameters.keys - allowedParams
        if (unknownParams.isNotEmpty()) {
            return CommandValidationResult.Invalid(
                "UNKNOWN_PARAMETER",
                "Unknown parameter(s) for '${action.wireName}': ${unknownParams.sorted().joinToString()}",
                action = action,
                expectedSchema = BridgeActionRegistry.schemaHintForError(action),
            )
        }

        val paramError = validateParameters(action, command.parameters)
        if (paramError != null) {
            return paramError.copy(
                action = action,
                expectedSchema = BridgeActionRegistry.schemaHintForError(action),
            )
        }

        return CommandValidationResult.Valid(command.copy(action = action.wireName), action)
    }

    private fun validateParameters(action: BridgeAction, params: JsonObject): CommandValidationResult.Invalid? {
        fun str(key: String): String? = (params[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        fun intVal(key: String): Int? = (params[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        fun longVal(key: String): Long? = (params[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        fun boolVal(key: String): Boolean? = (params[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

        return when (action) {
            BridgeAction.OPEN_APP -> {
                val pkg = str("package")
                    ?: return CommandValidationResult.Invalid("MISSING_PACKAGE", "open_app requires string parameter 'package'")
                if (pkg.length > 160 || !packageRegex.matches(pkg)) {
                    CommandValidationResult.Invalid("INVALID_PACKAGE", "Invalid Android package name '$pkg'")
                } else null
            }
            BridgeAction.READ_SCREEN, BridgeAction.INSPECT_SCREEN -> {
                if ("max_nodes" in params) {
                    val maxNodes = intVal("max_nodes")
                        ?: return CommandValidationResult.Invalid("INVALID_MAX_NODES", "max_nodes must be an integer")
                    if (maxNodes !in 10..2000) {
                        return CommandValidationResult.Invalid("INVALID_MAX_NODES", "max_nodes must be in 10..2000")
                    }
                }
                if ("include_bounds" in params && boolVal("include_bounds") == null) {
                    return CommandValidationResult.Invalid("INVALID_INCLUDE_BOUNDS", "include_bounds must be a boolean")
                }
                null
            }
            BridgeAction.SCROLL -> {
                val dir = str("direction")?.lowercase(Locale.ROOT)
                    ?: return CommandValidationResult.Invalid("MISSING_DIRECTION", "scroll requires string parameter 'direction'")
                if (dir !in validDirections) {
                    return CommandValidationResult.Invalid("INVALID_DIRECTION", "direction must be one of $validDirections")
                }
                if ("amount" in params) {
                    val amount = intVal("amount")
                        ?: return CommandValidationResult.Invalid("INVALID_AMOUNT", "amount must be an integer")
                    if (amount !in 1..10) {
                        return CommandValidationResult.Invalid("INVALID_AMOUNT", "amount must be in 1..10")
                    }
                }
                if ("slow" in params && boolVal("slow") == null) {
                    return CommandValidationResult.Invalid("INVALID_SLOW", "slow must be a boolean")
                }
                null
            }
            BridgeAction.TYPE_TEXT, BridgeAction.ENTER_TEXT -> {
                val text = str("text")
                    ?: return CommandValidationResult.Invalid("MISSING_TEXT", "${action.wireName} requires string parameter 'text'")
                if (text.length > 2000) {
                    return CommandValidationResult.Invalid("TEXT_TOO_LONG", "${action.wireName} exceeds 2000 chars")
                }
                if ("index" in params && (intVal("index") == null || intVal("index")!! < 0)) {
                    return CommandValidationResult.Invalid("INVALID_INDEX", "index must be a non-negative integer")
                }
                if ("target_hint" in params && str("target_hint") == null) {
                    return CommandValidationResult.Invalid("INVALID_TARGET_HINT", "target_hint must be a string")
                }
                if ("resource_id" in params && str("resource_id") == null) {
                    return CommandValidationResult.Invalid("INVALID_RESOURCE_ID", "resource_id must be a string")
                }
                if ("content_desc" in params && str("content_desc") == null) {
                    return CommandValidationResult.Invalid("INVALID_CONTENT_DESC", "content_desc must be a string")
                }
                null
            }
            BridgeAction.TAP -> {
                val hasIndex = "index" in params
                val hasText = "target_text" in params
                val hasCoords = "x" in params || "y" in params
                if (!hasIndex && !hasText && !hasCoords) {
                    return CommandValidationResult.Invalid("MISSING_TARGET", "tap requires 'index', 'target_text', or both 'x' and 'y'")
                }
                if (hasIndex && (intVal("index") == null || intVal("index")!! < 0)) {
                    return CommandValidationResult.Invalid("INVALID_INDEX", "index must be a non-negative integer")
                }
                if (hasText && str("target_text").isNullOrBlank()) {
                    return CommandValidationResult.Invalid("INVALID_TARGET_TEXT", "target_text must be a non-blank string")
                }
                if (hasCoords) {
                    val x = intVal("x")
                    val y = intVal("y")
                    if (x == null || y == null || x !in 0..10_000 || y !in 0..10_000) {
                        return CommandValidationResult.Invalid("INVALID_COORDS", "tap coordinates require integer x,y in 0..10000")
                    }
                }
                null
            }
            BridgeAction.CLICK_ELEMENT -> {
                val hasSemantic = "index" in params || "target_text" in params || "resource_id" in params || "content_desc" in params
                if (!hasSemantic) {
                    return CommandValidationResult.Invalid(
                        "MISSING_TARGET",
                        "click_element requires 'target_text', 'content_desc', 'resource_id', or 'index'",
                    )
                }
                if ("index" in params && (intVal("index") == null || intVal("index")!! < 0)) {
                    return CommandValidationResult.Invalid("INVALID_INDEX", "index must be a non-negative integer")
                }
                if ("target_text" in params && str("target_text").isNullOrBlank()) {
                    return CommandValidationResult.Invalid("INVALID_TARGET_TEXT", "target_text must be a non-blank string")
                }
                if ("resource_id" in params && str("resource_id").isNullOrBlank()) {
                    return CommandValidationResult.Invalid("INVALID_RESOURCE_ID", "resource_id must be a non-blank string")
                }
                if ("content_desc" in params && str("content_desc").isNullOrBlank()) {
                    return CommandValidationResult.Invalid("INVALID_CONTENT_DESC", "content_desc must be a non-blank string")
                }
                null
            }
            BridgeAction.WAIT -> {
                val ms = longVal("duration_ms")
                    ?: return CommandValidationResult.Invalid("MISSING_DURATION", "wait requires integer 'duration_ms'")
                if (ms !in 100L..10_000L) {
                    CommandValidationResult.Invalid("INVALID_DURATION", "duration_ms must be in 100..10000")
                } else null
            }
            BridgeAction.SEARCH_WEB -> {
                val q = str("query")
                    ?: return CommandValidationResult.Invalid("MISSING_QUERY", "search_web requires string parameter 'query'")
                if (q.isBlank() || q.length > 300) {
                    return CommandValidationResult.Invalid("INVALID_QUERY", "query must be 1..300 non-blank chars")
                }
                if ("browser_package" in params) {
                    val bp = str("browser_package").orEmpty()
                    if (!packageRegex.matches(bp)) {
                        return CommandValidationResult.Invalid("INVALID_PACKAGE", "Invalid browser_package '$bp'")
                    }
                }
                null
            }
            BridgeAction.SPEAK -> {
                val text = str("text")
                    ?: return CommandValidationResult.Invalid("MISSING_TEXT", "speak requires string parameter 'text'")
                if (text.isBlank() || text.length > 1000) {
                    return CommandValidationResult.Invalid("INVALID_TEXT", "speak text must be 1..1000 chars")
                }
                if ("language" in params && str("language") == null) {
                    return CommandValidationResult.Invalid("INVALID_LANGUAGE", "language must be a BCP-47 string")
                }
                null
            }
            BridgeAction.REQUEST_CONFIRMATION -> {
                val reason = str("reason")
                    ?: return CommandValidationResult.Invalid("MISSING_REASON", "request_confirmation requires string parameter 'reason'")
                if (reason.isBlank() || reason.length > 500) {
                    return CommandValidationResult.Invalid("INVALID_REASON", "reason must be 1..500 chars")
                }
                str("category")?.let { cat ->
                    if (cat.uppercase(Locale.ROOT) !in validConfirmCategories) {
                        return CommandValidationResult.Invalid("INVALID_CATEGORY", "category must be one of $validConfirmCategories")
                    }
                }
                null
            }
            BridgeAction.FINISH, BridgeAction.TASK_COMPLETE -> {
                if ("summary" in params && str("summary") == null) {
                    CommandValidationResult.Invalid("INVALID_SUMMARY", "summary must be a string")
                } else null
            }
            BridgeAction.TASK_FAILED -> {
                if (str("reason").isNullOrBlank()) {
                    CommandValidationResult.Invalid("MISSING_REASON", "task_failed requires non-blank string 'reason'")
                } else null
            }
            BridgeAction.NOOP -> {
                if ("reason" in params && str("reason") == null) {
                    CommandValidationResult.Invalid("INVALID_REASON", "reason must be a string")
                } else null
            }
            BridgeAction.GET_BATTERY_INFO,
            BridgeAction.GET_MEMORY_INFO,
            BridgeAction.GET_STORAGE_INFO,
            BridgeAction.GET_DEVICE_INFO,
            BridgeAction.GET_NETWORK_INFO,
            BridgeAction.GET_FOREGROUND_ACTIVITY,
            -> null
            BridgeAction.RESOLVE_INSTALLED_APP -> {
                val q = str("query")
                if (q.isNullOrBlank() || q.length > 80) {
                    CommandValidationResult.Invalid("INVALID_QUERY", "resolve_installed_app requires non-blank 'query' (1..80 chars)")
                } else null
            }
            BridgeAction.OPEN_SETTINGS -> {
                val dest = str("destination")?.lowercase(Locale.ROOT)
                    ?: return CommandValidationResult.Invalid("MISSING_DESTINATION", "open_settings requires string parameter 'destination'")
                val allowed = MultiIntentPlanner.settingsDestinations.mapTo(HashSet()) { it.key }
                if (dest !in allowed) {
                    CommandValidationResult.Invalid("INVALID_DESTINATION", "destination must be one of ${allowed.sorted()}")
                } else null
            }
            BridgeAction.SCROLL_AND_CLICK -> {
                val hasTarget = "target_text" in params || "content_desc" in params || "resource_id" in params
                if (!hasTarget) {
                    return CommandValidationResult.Invalid(
                        "MISSING_TARGET",
                        "scroll_and_click requires 'target_text', 'content_desc', or 'resource_id'",
                    )
                }
                if ("target_text" in params && str("target_text").isNullOrBlank()) {
                    return CommandValidationResult.Invalid("INVALID_TARGET_TEXT", "target_text must be a non-blank string")
                }
                if ("content_desc" in params && str("content_desc").isNullOrBlank()) {
                    return CommandValidationResult.Invalid("INVALID_CONTENT_DESC", "content_desc must be a non-blank string")
                }
                if ("resource_id" in params && str("resource_id").isNullOrBlank()) {
                    return CommandValidationResult.Invalid("INVALID_RESOURCE_ID", "resource_id must be a non-blank string")
                }
                if ("direction" in params) {
                    val dir = str("direction")?.lowercase(Locale.ROOT)
                    if (dir == null || dir !in validDirections) {
                        return CommandValidationResult.Invalid("INVALID_DIRECTION", "direction must be one of $validDirections")
                    }
                }
                if ("max_scrolls" in params) {
                    val ms = intVal("max_scrolls")
                    if (ms == null || ms !in 1..6) {
                        return CommandValidationResult.Invalid("INVALID_MAX_SCROLLS", "max_scrolls must be in 1..6")
                    }
                }
                null
            }
            BridgeAction.ENTER_KEYPAD_SEQUENCE -> {
                val expr = str("expression")
                    ?: return CommandValidationResult.Invalid("MISSING_EXPRESSION", "enter_keypad_sequence requires string parameter 'expression'")
                if (!KeypadPlanner.isValidExpression(expr)) {
                    return CommandValidationResult.Invalid(
                        "INVALID_EXPRESSION",
                        "expression must be 1..64 valid math characters [0-9+-*/×÷.%() ]",
                    )
                }
                if ("clear_first" in params && boolVal("clear_first") == null) {
                    return CommandValidationResult.Invalid("INVALID_CLEAR_FIRST", "clear_first must be a boolean")
                }
                if ("press_equals" in params && boolVal("press_equals") == null) {
                    return CommandValidationResult.Invalid("INVALID_PRESS_EQUALS", "press_equals must be a boolean")
                }
                null
            }
            BridgeAction.EXECUTE_BATCH -> {
                val stepsEl = params["steps"] as? kotlinx.serialization.json.JsonArray
                    ?: return CommandValidationResult.Invalid("MISSING_STEPS", "execute_batch requires JSON array parameter 'steps'")
                if (stepsEl.isEmpty() || stepsEl.size > 8) {
                    return CommandValidationResult.Invalid("INVALID_STEPS", "execute_batch requires 1..8 sub-commands")
                }
                val seenIds = HashSet<String>()
                for ((idx, item) in stepsEl.withIndex()) {
                    val obj = item as? JsonObject
                        ?: return CommandValidationResult.Invalid("INVALID_STEP", "execute_batch steps[$idx] must be a JSON object")
                    val subCmd = try {
                        BridgeJson.strict.decodeFromString(BridgeCommand.serializer(), obj.toString())
                    } catch (e: Exception) {
                        return CommandValidationResult.Invalid("INVALID_STEP", "execute_batch steps[$idx] decode failed: ${e.message?.take(100)}")
                    }
                    if (!seenIds.add(subCmd.taskId)) {
                        return CommandValidationResult.Invalid("DUPLICATE_TASK_ID", "execute_batch steps[$idx] reuses task_id '${subCmd.taskId}'")
                    }
                    when (val subVal = validate(subCmd, obj)) {
                        is CommandValidationResult.Invalid -> {
                            return CommandValidationResult.Invalid(
                                subVal.errorCode,
                                "execute_batch steps[$idx] invalid: ${subVal.reason}",
                                action = subVal.action,
                                expectedSchema = subVal.expectedSchema,
                            )
                        }
                        is CommandValidationResult.Valid -> {
                            if (subVal.action == BridgeAction.EXECUTE_BATCH) {
                                return CommandValidationResult.Invalid("NESTED_BATCH", "execute_batch steps[$idx] cannot nest execute_batch")
                            }
                        }
                    }
                }
                null
            }
            BridgeAction.BACK, BridgeAction.GO_BACK, BridgeAction.HOME, BridgeAction.GO_HOME -> null
        }
    }

    fun fingerprint(command: BridgeCommand): String = buildJsonObject {
        put("p", command.protocol)
        put("a", command.action.lowercase(Locale.ROOT))
        put("params", command.parameters)
    }.toString()
}
