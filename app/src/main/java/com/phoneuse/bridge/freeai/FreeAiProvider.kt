package com.phoneuse.bridge.freeai

import com.phoneuse.bridge.BridgeConstants
import com.phoneuse.bridge.CommandParseResult
import com.phoneuse.bridge.CommandParser
import com.phoneuse.bridge.SecurityManager
import java.util.UUID

sealed interface FreeAiCommandOutcome {
    data class ValidCommand(
        val parsed: CommandParseResult.Success,
        val requestId: String,
        val model: String,
        val latencyMs: Long,
        val source: String,
    ) : FreeAiCommandOutcome

    data class ProtocolError(
        val errorCode: String,
        val reason: String,
        val expectedSchema: String?,
        val requestId: String,
        val latencyMs: Long,
    ) : FreeAiCommandOutcome

    data class ProviderFailure(
        val errorCode: String,
        val message: String,
        val retryable: Boolean,
        val requestId: String,
        val latencyMs: Long,
    ) : FreeAiCommandOutcome
}

/**
 * Integrates the FreeAi background worker with Luimas's exact strict LUIMAS_V1 pipeline:
 * prompt redaction -> authenticated loopback worker -> strict JSON parse ->
 * stale/duplicate guard -> structured error handling.
 *
 * Never executes arbitrary commands or weakens security validation.
 */
class FreeAiProvider(
    val prefs: FreeAiPrefs,
    val client: FreeAiClient = FreeAiClient(
        portProvider = { prefs.port },
        tokenProvider = { prefs.authToken },
        timeoutMsProvider = { prefs.timeoutMs },
    ),
    private val securityManager: SecurityManager = SecurityManager(),
) {
    private val processedFingerprints = LinkedHashSet<String>()

    fun resetRoundState() {
        processedFingerprints.clear()
    }

    suspend fun requestJsonCommand(
        prompt: String,
        requestId: String = "fai_${UUID.randomUUID().toString().take(8)}",
        model: String = prefs.selectedModel,
        requirePrivacyConsent: Boolean = true,
    ): FreeAiCommandOutcome {
        if (requirePrivacyConsent && !prefs.privacyAcknowledged) {
            return FreeAiCommandOutcome.ProviderFailure(
                errorCode = "PRIVACY_ACK_REQUIRED",
                message = "Acknowledge third-party FreeAi privacy notice in FreeAi Settings first",
                retryable = false,
                requestId = requestId,
                latencyMs = 0L,
            )
        }
        // Always redact OTPs, tokens, passwords, and card-like digits before sending externally.
        val redactedPrompt = securityManager.redactSensitiveScreenText(prompt)
        val gen = client.generate(requestId = requestId, prompt = redactedPrompt, model = model)
        if (!gen.ok) {
            return FreeAiCommandOutcome.ProviderFailure(
                errorCode = gen.errorCode ?: "WORKER_ERROR",
                message = gen.message,
                retryable = gen.retryable,
                requestId = requestId,
                latencyMs = gen.latencyMs,
            )
        }
        // Reject duplicate / stale verbatim payloads.
        val fp = gen.reply.trim()
        if (!processedFingerprints.add(fp)) {
            return FreeAiCommandOutcome.ProtocolError(
                errorCode = "STALE_OR_DUPLICATE_RESPONSE",
                reason = "Worker returned a previously processed identical reply",
                expectedSchema = null,
                requestId = requestId,
                latencyMs = gen.latencyMs,
            )
        }
        return when (val parsed = CommandParser.parseFirst(gen.reply)) {
            is CommandParseResult.Success -> FreeAiCommandOutcome.ValidCommand(
                parsed = parsed,
                requestId = requestId,
                model = gen.model,
                latencyMs = gen.latencyMs,
                source = gen.source,
            )
            is CommandParseResult.Rejected -> FreeAiCommandOutcome.ProtocolError(
                errorCode = parsed.errorCode,
                reason = parsed.reason,
                expectedSchema = parsed.expectedSchema,
                requestId = requestId,
                latencyMs = gen.latencyMs,
            )
            is CommandParseResult.NotFound -> FreeAiCommandOutcome.ProtocolError(
                errorCode = "NO_LUIMAS_JSON",
                reason = parsed.reason,
                expectedSchema = null,
                requestId = requestId,
                latencyMs = gen.latencyMs,
            )
        }
    }

    suspend fun runRoundTripTest(): FreeAiCommandOutcome {
        val id = "fai_rt_${UUID.randomUUID().toString().take(6)}"
        val probe = BridgeConstants.buildDiagProbeMessage(id)
        return requestJsonCommand(prompt = probe, requestId = id, requirePrivacyConsent = false)
    }

    fun cancelActive() {
        client.cancelActive()
    }
}
