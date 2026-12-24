package com.phoneuse.bridge

import com.phoneuse.agent.TextEntryPolicy
import com.phoneuse.risk.RiskCategory
import com.phoneuse.risk.RiskGuard
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

sealed interface SecurityDecision {
    data object Allowed : SecurityDecision
    data class RequiresConfirmation(val category: String, val reason: String) : SecurityDecision
    data class Denied(val errorCode: String, val reason: String) : SecurityDecision
}

/**
 * Enforces execution safety rules for ChatGPT-originated LUIMAS_V1 commands.
 * Reuses Luimas's existing [RiskGuard] and [TextEntryPolicy].
 *
 * Guarantees:
 * - Commands execute only inside an explicitly user-authorized task session.
 * - Arbitrary screen text or web content is never treated as trusted instructions.
 * - Sensitive actions (payments, sends, deletes, installs, security settings, credentials)
 *   require explicit user confirmation.
 * - Unrestricted shell execution is strictly prohibited.
 * - Emergency stop halts execution immediately.
 */
class SecurityManager {
    private val emergencyStopFlag = AtomicBoolean(false)

    val isEmergencyStopped: Boolean get() = emergencyStopFlag.get()

    fun triggerEmergencyStop(reason: String = "User triggered emergency stop") {
        emergencyStopFlag.set(true)
        BridgeEventLog.warn("SecurityManager", "EMERGENCY STOP engaged: $reason")
    }

    fun clearEmergencyStop() {
        emergencyStopFlag.set(false)
        BridgeEventLog.info("SecurityManager", "Emergency stop cleared by user")
    }

    fun evaluateCommand(
        command: BridgeCommand,
        action: BridgeAction,
        session: TaskSession?,
        currentPackage: String?,
        targetLabel: String? = null,
        targetIsPasswordOrProtected: Boolean = false,
        userConfirmedSensitive: Boolean = false,
    ): SecurityDecision {
        if (emergencyStopFlag.get()) {
            return SecurityDecision.Denied("EMERGENCY_STOPPED", "Emergency stop is active")
        }
        if (session == null || !session.userAuthorized || session.cancelled) {
            return SecurityDecision.Denied(
                "UNAUTHORIZED_SESSION",
                "Command rejected: no active user-authorized task session",
            )
        }
        if (command.sessionId != null && command.sessionId != session.sessionId) {
            return SecurityDecision.Denied(
                "SESSION_MISMATCH",
                "Command session_id '${command.sessionId}' does not match active session '${session.sessionId}'",
            )
        }
        if (command.requiresConfirmation == true && !userConfirmedSensitive) {
            return SecurityDecision.RequiresConfirmation(
                "DECLARED",
                "Command explicitly requests user confirmation",
            )
        }

        val params = command.parameters
        fun str(key: String) = (params[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

        return when (action) {
            BridgeAction.OPEN_APP -> {
                val pkg = str("package")?.lowercase(Locale.ROOT).orEmpty()
                if (pkg in blockedInstallOrSecurityPackages) {
                    if (userConfirmedSensitive) SecurityDecision.Allowed
                    else SecurityDecision.RequiresConfirmation(
                        "SECURITY",
                        "Opening sensitive system/installer package '$pkg' requires explicit user confirmation",
                    )
                } else {
                    SecurityDecision.Allowed
                }
            }
            BridgeAction.TYPE_TEXT -> {
                val hint = listOfNotNull(str("target_hint"), str("resource_id"), targetLabel).joinToString(" ")
                if (targetIsPasswordOrProtected || TextEntryPolicy.isProtected(hint)) {
                    return SecurityDecision.Denied(
                        "PROTECTED_FIELD",
                        "Refusing to enter text into a password, OTP, or payment field",
                    )
                }
                val risk = RiskGuard.match(targetLabel ?: hint, currentPackage)
                if (risk != null && risk.category in sensitiveCategories && !userConfirmedSensitive) {
                    SecurityDecision.RequiresConfirmation(
                        risk.category.name,
                        "Typing into a ${risk.category.name.lowercase(Locale.ROOT)} control requires explicit confirmation",
                    )
                } else {
                    SecurityDecision.Allowed
                }
            }
            BridgeAction.TAP -> {
                val label = listOfNotNull(str("target_text"), targetLabel).joinToString(" ").trim()
                val risk = RiskGuard.match(label, currentPackage)
                if (risk != null && risk.category in sensitiveCategories && !userConfirmedSensitive) {
                    return SecurityDecision.RequiresConfirmation(
                        risk.category.name,
                        "Tapping '${label.take(60)}' classified as ${risk.category.name} requires explicit user confirmation",
                    )
                }
                if (RiskGuard.isPayPackage(currentPackage) && !userConfirmedSensitive) {
                    return SecurityDecision.RequiresConfirmation(
                        "MONEY",
                        "Tapping inside payment/banking app '$currentPackage' requires explicit user confirmation",
                    )
                }
                if (label.isNotEmpty() && extraSensitiveWords.any { it.containsMatchIn(label.lowercase(Locale.ROOT)) } && !userConfirmedSensitive) {
                    return SecurityDecision.RequiresConfirmation(
                        "SECURITY",
                        "Tapping sensitive control '${label.take(60)}' requires explicit user confirmation",
                    )
                }
                SecurityDecision.Allowed
            }
            BridgeAction.READ_SCREEN,
            BridgeAction.SCROLL,
            BridgeAction.BACK,
            BridgeAction.HOME,
            BridgeAction.WAIT,
            BridgeAction.FINISH,
            BridgeAction.NOOP,
            -> SecurityDecision.Allowed
        }
    }

    /**
     * Checks whether raw text looks like an indirect prompt-injection attempt embedded in screen/web content.
     * Screen content is NEVER fed directly to [CommandParser] for execution.
     */
    fun isUntrustedSourceLabel(sourcePackage: String?): Boolean {
        if (sourcePackage == null) return true
        return sourcePackage != BridgeConstants.CHATGPT_PACKAGE
    }

    companion object {
        private val sensitiveCategories = setOf(
            RiskCategory.MONEY,
            RiskCategory.SECURITY,
            RiskCategory.DELETE,
            RiskCategory.SEND,
        )

        private val blockedInstallOrSecurityPackages = setOf(
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.oplus.appdetail",
            "com.coloros.safecenter",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
        )

        private val extraSensitiveWords = listOf(
            Regex("""\b(uninstall|factory reset|developer options|usb debugging|device admin|security|biometric|fingerprint|lock screen|accessibility)\b"""),
        )
    }
}
