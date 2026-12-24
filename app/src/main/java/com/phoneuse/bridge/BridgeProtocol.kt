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

enum class BridgeAction(val wireName: String) {
    OPEN_APP("open_app"),
    READ_SCREEN("read_screen"),
    SCROLL("scroll"),
    TYPE_TEXT("type_text"),
    TAP("tap"),
    BACK("back"),
    HOME("home"),
    WAIT("wait"),
    FINISH("finish"),
    NOOP("noop");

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
        ) = BridgeResult(
            taskId = taskId,
            status = STATUS_SUCCESS,
            result = result,
            executorUsed = executor?.name?.lowercase(Locale.ROOT),
            verified = verified,
            truncated = truncated.takeIf { it },
            data = data,
        )

        fun failure(
            taskId: String,
            status: String,
            result: String,
            errorCode: String,
            executor: ExecutionBackend? = null,
        ) = BridgeResult(
            taskId = taskId,
            status = status,
            result = result,
            errorCode = errorCode,
            executorUsed = executor?.name?.lowercase(Locale.ROOT),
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
    data class Invalid(val errorCode: String, val reason: String) : CommandValidationResult
}

/**
 * Strict schema validator for LUIMAS_V1 commands.
 * Rejects unknown top-level keys, unknown parameter keys, shell actions, and malformed bounds.
 */
object BridgeSchemaValidator {
    private val taskIdRegex = Regex("""^[a-zA-Z0-9._-]{1,64}$""")
    private val packageRegex = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$""")
    private val validDirections = setOf("up", "down", "left", "right")

    private val allowedTopKeys = setOf(
        "protocol", "task_id", "action", "parameters",
        "step_index", "session_id", "requires_confirmation", "timestamp_ms",
    )

    private val allowedParamKeys: Map<BridgeAction, Set<String>> = mapOf(
        BridgeAction.OPEN_APP to setOf("package"),
        BridgeAction.READ_SCREEN to setOf("max_nodes", "include_bounds"),
        BridgeAction.SCROLL to setOf("direction", "amount"),
        BridgeAction.TYPE_TEXT to setOf("text", "target_hint", "resource_id", "index"),
        BridgeAction.TAP to setOf("index", "target_text", "x", "y"),
        BridgeAction.BACK to emptySet(),
        BridgeAction.HOME to emptySet(),
        BridgeAction.WAIT to setOf("duration_ms"),
        BridgeAction.FINISH to setOf("summary"),
        BridgeAction.NOOP to setOf("reason"),
    )

    private val forbiddenActions = setOf(
        "shell", "exec", "sh", "bash", "cmd", "su", "run_shell", "adb", "eval", "install_apk", "uninstall_app",
    )

    fun validate(command: BridgeCommand, rawObject: JsonObject? = null): CommandValidationResult {
        if (rawObject != null) {
            val unknownTop = rawObject.keys - allowedTopKeys
            if (unknownTop.isNotEmpty()) {
                return CommandValidationResult.Invalid(
                    "UNKNOWN_FIELD",
                    "Unknown command field(s): ${unknownTop.sorted().joinToString()}",
                )
            }
        }
        if (command.protocol != BridgeConstants.PROTOCOL_VERSION) {
            return CommandValidationResult.Invalid(
                "UNSUPPORTED_PROTOCOL",
                "Expected protocol '${BridgeConstants.PROTOCOL_VERSION}', got '${command.protocol}'",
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
                "Action '$normalizedAction' is prohibited: unrestricted shell/system execution is not exposed",
            )
        }
        val action = BridgeAction.fromWire(normalizedAction)
            ?: return CommandValidationResult.Invalid(
                "UNKNOWN_ACTION",
                "Unsupported action '${command.action}'",
            )
        if (command.stepIndex != null && command.stepIndex !in 0..1000) {
            return CommandValidationResult.Invalid("INVALID_STEP_INDEX", "step_index out of range 0..1000")
        }
        val sessionId = command.sessionId
        if (sessionId != null && !taskIdRegex.matches(sessionId)) {
            return CommandValidationResult.Invalid("INVALID_SESSION_ID", "session_id must match ${taskIdRegex.pattern}")
        }

        val allowedParams = allowedParamKeys.getValue(action)
        val unknownParams = command.parameters.keys - allowedParams
        if (unknownParams.isNotEmpty()) {
            return CommandValidationResult.Invalid(
                "UNKNOWN_PARAMETER",
                "Unknown parameter(s) for '${action.wireName}': ${unknownParams.sorted().joinToString()}",
            )
        }

        val paramError = validateParameters(action, command.parameters)
        if (paramError != null) return paramError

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
            BridgeAction.READ_SCREEN -> {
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
                    if (amount !in 1..5) {
                        return CommandValidationResult.Invalid("INVALID_AMOUNT", "amount must be in 1..5")
                    }
                }
                null
            }
            BridgeAction.TYPE_TEXT -> {
                val text = str("text")
                    ?: return CommandValidationResult.Invalid("MISSING_TEXT", "type_text requires string parameter 'text'")
                if (text.length > 2000) {
                    return CommandValidationResult.Invalid("TEXT_TOO_LONG", "type_text exceeds 2000 chars")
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
            BridgeAction.WAIT -> {
                val ms = longVal("duration_ms")
                    ?: return CommandValidationResult.Invalid("MISSING_DURATION", "wait requires integer 'duration_ms'")
                if (ms !in 100L..10_000L) {
                    CommandValidationResult.Invalid("INVALID_DURATION", "duration_ms must be in 100..10000")
                } else null
            }
            BridgeAction.FINISH -> {
                if ("summary" in params && str("summary") == null) {
                    CommandValidationResult.Invalid("INVALID_SUMMARY", "summary must be a string")
                } else null
            }
            BridgeAction.NOOP -> {
                if ("reason" in params && str("reason") == null) {
                    CommandValidationResult.Invalid("INVALID_REASON", "reason must be a string")
                } else null
            }
            BridgeAction.BACK, BridgeAction.HOME -> null
        }
    }

    fun fingerprint(command: BridgeCommand): String = buildJsonObject {
        put("p", command.protocol)
        put("a", command.action.lowercase(Locale.ROOT))
        put("params", command.parameters)
    }.toString()
}
