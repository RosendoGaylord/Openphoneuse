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
 * Enforces execution safety and privacy rules for ChatGPT-originated LUIMAS_V1 commands.
 * Reuses Luimas's existing [RiskGuard] and [TextEntryPolicy].
 *
 * Guarantees:
 * - Commands execute only inside an explicitly user-authorized task session.
 * - Arbitrary screen text or web content is never treated as trusted instructions.
 * - Explicit confirmation required for: payments/purchases, ticket booking confirmations,
 *   sending emails/messages, deleting files/data, sensitive security settings, and external
 *   sharing of private data.
 * - Passwords, OTPs, auth tokens, and sensitive screen contents are redacted before outbound transfer.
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
            BridgeAction.REQUEST_CONFIRMATION -> {
                if (userConfirmedSensitive) SecurityDecision.Allowed
                else SecurityDecision.RequiresConfirmation(
                    str("category")?.uppercase(Locale.ROOT) ?: "OTHER",
                    str("reason") ?: "AI requested explicit confirmation before continuing",
                )
            }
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
            BridgeAction.TYPE_TEXT, BridgeAction.ENTER_TEXT -> {
                val hint = listOfNotNull(str("target_hint"), str("content_desc"), str("resource_id"), targetLabel).joinToString(" ")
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
                        "Entering text into a ${risk.category.name.lowercase(Locale.ROOT)} control requires explicit confirmation",
                    )
                } else {
                    SecurityDecision.Allowed
                }
            }
            BridgeAction.TAP, BridgeAction.CLICK_ELEMENT -> {
                val label = listOfNotNull(str("target_text"), str("content_desc"), targetLabel).joinToString(" ").trim()
                val risk = RiskGuard.match(label, currentPackage)
                if (risk != null && risk.category in sensitiveCategories && !userConfirmedSensitive) {
                    return SecurityDecision.RequiresConfirmation(
                        risk.category.name,
                        "Activating '${label.take(60)}' classified as ${risk.category.name} requires explicit user confirmation",
                    )
                }
                if (RiskGuard.isPayPackage(currentPackage) && !userConfirmedSensitive) {
                    return SecurityDecision.RequiresConfirmation(
                        "MONEY",
                        "Activating control inside payment/banking app '$currentPackage' requires explicit user confirmation",
                    )
                }
                val low = label.lowercase(Locale.ROOT)
                if (label.isNotEmpty() && bookingOrShareWords.any { it.containsMatchIn(low) } && !userConfirmedSensitive) {
                    return SecurityDecision.RequiresConfirmation(
                        "BOOKING",
                        "Activating booking/sharing control '${label.take(60)}' requires explicit user confirmation",
                    )
                }
                if (label.isNotEmpty() && extraSensitiveWords.any { it.containsMatchIn(low) } && !userConfirmedSensitive) {
                    return SecurityDecision.RequiresConfirmation(
                        "SECURITY",
                        "Activating sensitive control '${label.take(60)}' requires explicit user confirmation",
                    )
                }
                SecurityDecision.Allowed
            }
            BridgeAction.SEARCH_WEB -> {
                val q = str("query").orEmpty()
                if (looksLikeSensitiveSecret(q) && !userConfirmedSensitive) {
                    SecurityDecision.RequiresConfirmation(
                        "PRIVACY",
                        "Search query appears to contain sensitive data (token/password/OTP/card); confirm before sending externally",
                    )
                } else {
                    SecurityDecision.Allowed
                }
            }
            BridgeAction.SCROLL_AND_CLICK -> {
                val label = listOfNotNull(str("target_text"), str("content_desc"), targetLabel).joinToString(" ").trim()
                val risk = RiskGuard.match(label, currentPackage)
                if (risk != null && risk.category in sensitiveCategories && !userConfirmedSensitive) {
                    return SecurityDecision.RequiresConfirmation(
                        risk.category.name,
                        "Scrolling to and clicking '${label.take(60)}' classified as ${risk.category.name} requires explicit user confirmation",
                    )
                }
                if (RiskGuard.isPayPackage(currentPackage) && !userConfirmedSensitive) {
                    return SecurityDecision.RequiresConfirmation(
                        "MONEY",
                        "Clicking inside payment/banking app '$currentPackage' requires explicit user confirmation",
                    )
                }
                val low = label.lowercase(Locale.ROOT)
                if (label.isNotEmpty() && bookingOrShareWords.any { it.containsMatchIn(low) } && !userConfirmedSensitive) {
                    return SecurityDecision.RequiresConfirmation(
                        "BOOKING",
                        "Clicking booking/sharing control '${label.take(60)}' requires explicit user confirmation",
                    )
                }
                if (label.isNotEmpty() && extraSensitiveWords.any { it.containsMatchIn(low) } && !userConfirmedSensitive) {
                    return SecurityDecision.RequiresConfirmation(
                        "SECURITY",
                        "Clicking sensitive control '${label.take(60)}' requires explicit user confirmation",
                    )
                }
                SecurityDecision.Allowed
            }
            BridgeAction.ENTER_KEYPAD_SEQUENCE -> {
                val expr = str("expression").orEmpty()
                if (!KeypadPlanner.isValidExpression(expr)) {
                    SecurityDecision.Denied("INVALID_EXPRESSION", "Keypad sequence accepts math expression characters only")
                } else if (RiskGuard.isPayPackage(currentPackage) && !userConfirmedSensitive) {
                    SecurityDecision.RequiresConfirmation(
                        "MONEY",
                        "Keypad input inside payment/banking app '$currentPackage' requires explicit user confirmation",
                    )
                } else {
                    SecurityDecision.Allowed
                }
            }
            BridgeAction.EXECUTE_BATCH -> {
                // Individual sub-commands are validated and security-gated independently inside BridgeActionExecutor.
                SecurityDecision.Allowed
            }
            BridgeAction.OPEN_SETTINGS -> {
                val dest = str("destination")?.lowercase(Locale.ROOT).orEmpty()
                if (dest == "accessibility" && !userConfirmedSensitive) {
                    SecurityDecision.RequiresConfirmation(
                        "SECURITY",
                        "Opening Accessibility settings requires explicit user confirmation",
                    )
                } else {
                    SecurityDecision.Allowed
                }
            }
            BridgeAction.SPEAK,
            BridgeAction.READ_SCREEN,
            BridgeAction.INSPECT_SCREEN,
            BridgeAction.GET_BATTERY_INFO,
            BridgeAction.GET_MEMORY_INFO,
            BridgeAction.GET_STORAGE_INFO,
            BridgeAction.GET_DEVICE_INFO,
            BridgeAction.GET_NETWORK_INFO,
            BridgeAction.RESOLVE_INSTALLED_APP,
            BridgeAction.GET_FOREGROUND_ACTIVITY,
            BridgeAction.SCROLL,
            BridgeAction.BACK,
            BridgeAction.GO_BACK,
            BridgeAction.HOME,
            BridgeAction.GO_HOME,
            BridgeAction.WAIT,
            BridgeAction.FINISH,
            BridgeAction.TASK_COMPLETE,
            BridgeAction.TASK_FAILED,
            BridgeAction.NOOP,
            -> SecurityDecision.Allowed
        }
    }

    /** Redacts OTPs, API tokens, passwords, and card-like digits before sending screen text to ChatGPT. */
    fun redactSensitiveScreenText(raw: String): String {
        var out = BridgeEventLog.redact(raw)
        out = otpPattern.replace(out, "[OTP_REDACTED]")
        out = cardPattern.replace(out, "[CARD_REDACTED]")
        out = emailSecretPattern.replace(out) { m -> m.groupValues[1] + "[REDACTED]" }
        return out
    }

    fun looksLikeSensitiveSecret(text: String): Boolean =
        otpPattern.containsMatchIn(text) ||
            cardPattern.containsMatchIn(text) ||
            Regex("""\b(sk-[a-zA-Z0-9_\-]{12,}|Bearer\s+[a-zA-Z0-9._\-]{12,}|password\s*[:=])\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)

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

        private val bookingOrShareWords = listOf(
            Regex("""\b(confirm booking|book now|place order|proceed to pay|make payment|checkout|share location|send email|send message)\b"""),
        )

        private val extraSensitiveWords = listOf(
            Regex("""\b(uninstall|factory reset|developer options|usb debugging|device admin|security|biometric|fingerprint|lock screen|accessibility|delete account|erase all)\b"""),
        )

        private val otpPattern = Regex("""\b(?:otp|verification code|one[- ]time password|passcode|pin)\s*(?:is|:|-)?\s*[0-9]{4,8}\b""", RegexOption.IGNORE_CASE)
        private val cardPattern = Regex("""\b(?:[0-9]{4}[ -]){3}[0-9]{4}\b""")
        private val emailSecretPattern = Regex("""((?:password|passwd|pwd|cvv|cvc)\s*[:=]\s*)[^\s,;]+""", RegexOption.IGNORE_CASE)
    }
}
