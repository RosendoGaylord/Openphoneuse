package com.phoneuse.bridge

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

sealed interface CommandParseResult {
    data class Success(val command: BridgeCommand, val action: BridgeAction, val rawJson: String) : CommandParseResult
    data class NotFound(val reason: String) : CommandParseResult
    data class Rejected(
        val errorCode: String,
        val reason: String,
        val rawCandidate: String,
        val action: BridgeAction? = null,
        val expectedSchema: String? = null,
    ) : CommandParseResult
}

/**
 * Extracts and strictly validates LUIMAS_V1 structured commands from assistant text.
 * Supports fenced JSON blocks and balanced inline JSON objects declaring "protocol": "LUIMAS_V1".
 * Never treats arbitrary prose as executable instructions.
 */
object CommandParser {
    private val fencedBlockRegex = Regex("""```(?:json)?\s*\n?([\s\S]*?)```""", RegexOption.IGNORE_CASE)
    private val lenientJson = Json { ignoreUnknownKeys = true; isLenient = false }

    fun parseFirst(text: String): CommandParseResult {
        if (text.isBlank()) return CommandParseResult.NotFound("Empty text")
        if (text.length > BridgeConstants.MAX_COMMAND_CHARS * 4) {
            return CommandParseResult.Rejected("PAYLOAD_TOO_LARGE", "Assistant message exceeds parser limit", "")
        }

        val candidates = extractCandidates(text)
        if (candidates.isEmpty()) {
            return CommandParseResult.NotFound("No LUIMAS_V1 JSON block found")
        }
        // Only the last LUIMAS_V1 candidate in a message is considered if multiple examples appear.
        var lastRejection: CommandParseResult.Rejected? = null
        for (candidate in candidates) {
            when (val result = parseSingle(candidate)) {
                is CommandParseResult.Success -> return result
                is CommandParseResult.Rejected -> lastRejection = result
                is CommandParseResult.NotFound -> Unit
            }
        }
        return lastRejection ?: CommandParseResult.NotFound("No valid LUIMAS_V1 command found")
    }

    fun parseSingle(rawJson: String): CommandParseResult {
        val trimmed = rawJson.trim()
        if (trimmed.length > BridgeConstants.MAX_COMMAND_CHARS) {
            return CommandParseResult.Rejected("PAYLOAD_TOO_LARGE", "Command JSON exceeds ${BridgeConstants.MAX_COMMAND_CHARS} chars", trimmed.take(120))
        }
        val jsonObj = try {
            val el = lenientJson.parseToJsonElement(trimmed)
            if (el !is JsonObject) {
                return CommandParseResult.Rejected("NOT_JSON_OBJECT", "Command must be a JSON object", trimmed.take(120))
            }
            el
        } catch (e: SerializationException) {
            return CommandParseResult.Rejected("MALFORMED_JSON", "Invalid JSON: ${e.message?.take(120)}", trimmed.take(120))
        } catch (e: IllegalArgumentException) {
            return CommandParseResult.Rejected("MALFORMED_JSON", "Invalid JSON: ${e.message?.take(120)}", trimmed.take(120))
        }

        if ("protocol" !in jsonObj) {
            return CommandParseResult.NotFound("JSON object has no protocol field")
        }

        val hintedAction = (jsonObj["action"] as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeIf { it.isString }?.content?.let { BridgeAction.fromWire(it) }

        val command = try {
            BridgeJson.strict.decodeFromString(BridgeCommand.serializer(), trimmed)
        } catch (e: SerializationException) {
            return CommandParseResult.Rejected(
                "SCHEMA_ERROR",
                "Schema decode failed: ${e.message?.take(160)}",
                trimmed.take(160),
                action = hintedAction,
                expectedSchema = BridgeActionRegistry.schemaHintForError(hintedAction),
            )
        } catch (e: IllegalArgumentException) {
            return CommandParseResult.Rejected(
                "SCHEMA_ERROR",
                "Schema decode failed: ${e.message?.take(160)}",
                trimmed.take(160),
                action = hintedAction,
                expectedSchema = BridgeActionRegistry.schemaHintForError(hintedAction),
            )
        }

        return when (val validation = BridgeSchemaValidator.validate(command, jsonObj)) {
            is CommandValidationResult.Valid -> CommandParseResult.Success(validation.command, validation.action, trimmed)
            is CommandValidationResult.Invalid -> CommandParseResult.Rejected(
                validation.errorCode,
                validation.reason,
                trimmed.take(160),
                action = validation.action,
                expectedSchema = validation.expectedSchema,
            )
        }
    }

    internal fun extractCandidates(text: String): List<String> {
        val out = ArrayList<String>()
        for (match in fencedBlockRegex.findAll(text)) {
            val body = match.groupValues[1].trim()
            if (body.startsWith("{") && body.contains("\"protocol\"")) {
                out.add(body)
            }
        }
        if (out.isNotEmpty()) return out

        // Fallback: scan for balanced JSON objects mentioning "protocol".
        var i = 0
        while (i < text.length) {
            val start = text.indexOf('{', i)
            if (start < 0) break
            val end = findMatchingBrace(text, start)
            if (end < 0) break
            val slice = text.substring(start, end + 1)
            if (slice.contains("\"protocol\"")) {
                out.add(slice)
            }
            i = end + 1
        }
        return out
    }

    private fun findMatchingBrace(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (idx in start until text.length) {
            val ch = text[idx]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inString) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (inString) continue
            when (ch) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return idx
                }
            }
        }
        return -1
    }
}
