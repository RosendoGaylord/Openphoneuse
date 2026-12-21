package com.phoneuse.agent

import com.phoneuse.phone.PhoneReply

/** Stable wire names. Raw output stays unchanged for the UI, journal and route recorder. */
enum class ToolStatus {
    SUCCESS, FAILED, CANCELLED, PERMISSION_REQUIRED, USER_INPUT_REQUIRED, CARD_ERROR,
    ACTION_REQUESTED, VERIFICATION_FAILED,
}

internal fun PhoneReply.statusForModel(): ToolStatus = when (this) {
    PhoneReply.Cancelled -> ToolStatus.CANCELLED
    is PhoneReply.Failed -> ToolStatus.FAILED
    is PhoneReply.PermissionNeeded -> ToolStatus.PERMISSION_REQUIRED
    is PhoneReply.Ok -> when {
        card != null -> ToolStatus.USER_INPUT_REQUIRED
        outcome?.verificationFailed == true -> ToolStatus.VERIFICATION_FAILED
        outcome?.unverified == true -> ToolStatus.ACTION_REQUESTED
        else -> ToolStatus.SUCCESS
    }
}

/** Only structured facts produce a header. Never classify a screen, message or translated string. */
internal fun ToolResult.outputForModel(): String {
    val status = modelStatus ?: when (fact) {
        ActionFact.Permission -> ToolStatus.PERMISSION_REQUIRED
        else -> return output
    }
    return """{"status":"${status.name}"}""" + "\n" + output
}
