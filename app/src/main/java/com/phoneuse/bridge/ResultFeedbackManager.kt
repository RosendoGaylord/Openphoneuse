package com.phoneuse.bridge

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

data class FeedbackDeliveryOutcome(
    val deliveredToChatGPT: Boolean,
    val copiedToClipboard: Boolean,
    val formattedPayload: String,
    val message: String,
)

/**
 * Formats execution results as strict LUIMAS_V1 JSON payloads and delivers them back to ChatGPT
 * (via Accessibility bridge injection when permitted, otherwise safe foreground clipboard fallback).
 */
class ResultFeedbackManager(private val context: Context) {

    fun formatForChatGPT(result: BridgeResult, fenced: Boolean = true): String {
        val raw = result.toJson(pretty = false)
        val safe = if (raw.length > BridgeConstants.MAX_RESULT_CHARS) {
            result.copy(
                result = result.result.take(BridgeConstants.MAX_RESULT_CHARS / 2) + " [truncated]",
                truncated = true,
                data = null,
            ).toJson(pretty = false)
        } else {
            raw
        }
        return if (fenced) "```json\n$safe\n```" else safe
    }

    fun copyToClipboard(label: String, text: String): Boolean = try {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return false
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        true
    } catch (_: Throwable) {
        false
    }

    suspend fun deliverResult(
        result: BridgeResult,
        bridge: ChatGPTCommunicationBridge,
        sendToChatGPT: Boolean,
        autoSubmit: Boolean = false,
    ): FeedbackDeliveryOutcome {
        val payload = formatForChatGPT(result, fenced = false)
        val copied = copyToClipboard("LUIMAS_V1 Result ${result.taskId}", payload)

        if (!sendToChatGPT) {
            return FeedbackDeliveryOutcome(
                deliveredToChatGPT = false,
                copiedToClipboard = copied,
                formattedPayload = payload,
                message = if (copied) "Result formatted and copied to clipboard" else "Result formatted (clipboard unavailable)",
            )
        }

        val sendOutcome = bridge.sendMessageToChatGPT(payload, autoSubmit = autoSubmit)
        return FeedbackDeliveryOutcome(
            deliveredToChatGPT = sendOutcome.ok,
            copiedToClipboard = copied,
            formattedPayload = payload,
            message = if (sendOutcome.ok) {
                if (autoSubmit) "Result inserted and sent to ChatGPT" else "Result inserted into ChatGPT input field (not auto-sent)"
            } else {
                "Could not inject into ChatGPT (${sendOutcome.message}); copied=$copied"
            },
        )
    }
}
