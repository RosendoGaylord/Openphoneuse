package com.phoneuse.security

import android.content.Context
import android.provider.Telephony
import com.phoneuse.agent.GlobalAction
import com.phoneuse.phone.PhoneUseNotificationListener
import com.phoneuse.screen.CompressedScreen
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.screen.UiNode
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.delay

/**
 * On-device, zero-server OTP reader & Accessibility injector + Password keyboard handoff.
 *
 * Security model:
 * - Neither SMS text nor OTP digits are ever returned to the cloud LLM or written to disk/logs.
 * - Prefers RAM [LocalOtpVault] filled by [PhoneUseNotificationListener] (zero `READ_SMS` permission needed).
 * - If RAM vault is empty and `readMessagesIfEmpty = true`, briefly opens the default Messages app,
 *   reads visible message text locally via Accessibility, extracts the OTP straight into RAM, returns
 *   back to the previous app, and injects it via `ACTION_SET_TEXT` (`setTextAllowingPassword`).
 */
object LocalOtpInjector {

    data class OtpInjectResult(
        val ok: Boolean,
        val entered: Boolean,
        val digits: Int,
        val source: String,
        val message: String,
    )

    data class PasswordHandoffResult(
        val ok: Boolean,
        val focused: Boolean,
        val prompt: String,
    )

    suspend fun focusPasswordFieldAndPrompt(languageHint: String): PasswordHandoffResult {
        val prompt = LocalOtpVault.passwordKeyboardPrompt(languageHint)
        val svc = PhoneUseAccessibilityService.instance
            ?: return PasswordHandoffResult(ok = false, focused = false, prompt = "Accessibility service is off.")
        val compressed = TreeCompressor.compress(svc.controller.snapshot(), maxElements = 220)
        val targetEntry = findPasswordField(compressed)
            ?: return PasswordHandoffResult(ok = false, focused = false, prompt = prompt)

        val (x, y) = compressed.tapPoint(targetEntry.key)
        val clicked = svc.controller.click(targetEntry.value) || svc.controller.tap(x, y)
        return PasswordHandoffResult(ok = clicked, focused = clicked, prompt = prompt)
    }

    suspend fun injectLatestOtpLocally(
        context: Context,
        readMessagesIfEmpty: Boolean = true,
    ): OtpInjectResult {
        val svc = PhoneUseAccessibilityService.instance
            ?: return OtpInjectResult(false, false, 0, "none", "Accessibility service is off.")

        val startSnap = svc.controller.snapshot()
        val returnPkg = startSnap.packageName

        var meta = LocalOtpVault.peekMetadata()
        var source = meta?.sourceKind ?: "none"

        if (meta == null && readMessagesIfEmpty) {
            val found = readLatestOtpFromMessagesLocally(context, svc, returnPkg)
            if (found) {
                meta = LocalOtpVault.peekMetadata()
                source = "sms_screen"
            }
        }

        val otp = LocalOtpVault.peekCode()
        if (otp.isNullOrEmpty() || meta == null) {
            val notifHint = if (!PhoneUseNotificationListener.enabled(context)) {
                " Notification access is off — enable it for instant background OTP detection, or type the OTP manually."
            } else {
                " Please type the OTP manually or wait for the SMS."
            }
            return OtpInjectResult(false, false, 0, source, "No recent OTP found on device.$notifHint")
        }

        val compressed = TreeCompressor.compress(svc.controller.snapshot(), maxElements = 220)
        val entered = writeOtpIntoScreen(svc, compressed, otp)
        if (entered) {
            LocalOtpVault.clear()
            return OtpInjectResult(
                ok = true,
                entered = true,
                digits = otp.length,
                source = source,
                message = "Entered ${otp.length}-digit OTP locally without sending digits to the server.",
            )
        }
        return OtpInjectResult(
            ok = false,
            entered = false,
            digits = otp.length,
            source = source,
            message = "OTP is ready locally (${otp.length} digits), but no OTP input field was found on screen.",
        )
    }

    private suspend fun readLatestOtpFromMessagesLocally(
        context: Context,
        svc: PhoneUseAccessibilityService,
        returnPkg: String?,
    ): Boolean {
        val smsPkg = runCatching { Telephony.Sms.getDefaultSmsPackage(context) }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: return false

        val alreadyInSms = returnPkg == smsPkg
        if (!alreadyInSms) {
            val opened = svc.controller.launchApp(smsPkg)
            if (!opened) return false
            delay(1_200)
        }

        // First scan the Messages inbox preview list (often contains the OTP immediately).
        var found = scanActiveScreenForOtp(svc, smsPkg)

        // If not found in list preview, tap the newest message row and scan inside the thread.
        if (!found) {
            val listCompressed = TreeCompressor.compress(svc.controller.snapshot(), maxElements = 120)
            val newestRow = listCompressed.elements.entries
                .firstOrNull { (_, n) ->
                    n.clickable && !n.editable && n.bounds.top > 180 &&
                        (n.text.orEmpty() + " " + n.contentDescription.orEmpty()).length >= 6
                }
            if (newestRow != null) {
                val (tx, ty) = listCompressed.tapPoint(newestRow.key)
                if (svc.controller.click(newestRow.value) || svc.controller.tap(tx, ty)) {
                    delay(900)
                    found = scanActiveScreenForOtp(svc, smsPkg)
                    svc.controller.globalAction(GlobalAction.BACK)
                    delay(350)
                }
            }
        }

        // Return straight back to the app waiting for the OTP.
        if (!alreadyInSms && !returnPkg.isNullOrBlank() && returnPkg != smsPkg) {
            svc.controller.globalAction(GlobalAction.BACK)
            delay(350)
            val afterBackPkg = svc.controller.snapshot().packageName
            if (afterBackPkg != returnPkg) {
                svc.controller.launchApp(returnPkg)
                delay(700)
            }
        }
        return found
    }

    private suspend fun scanActiveScreenForOtp(
        svc: PhoneUseAccessibilityService,
        smsPkg: String,
    ): Boolean {
        val snap = svc.controller.snapshot()
        val compressed = TreeCompressor.compress(snap, maxElements = 180)
        val texts = compressed.elements.values
            .mapNotNull { n ->
                val combined = listOfNotNull(n.text, n.contentDescription)
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                combined.takeIf { it.isNotBlank() }
            }
        for (line in texts) {
            if (LocalOtpVault.storeFromLocalSms(line, smsPkg)) return true
        }
        val merged = texts.joinToString("\n")
        return LocalOtpVault.storeFromLocalSms(merged, smsPkg)
    }

    private suspend fun writeOtpIntoScreen(
        svc: PhoneUseAccessibilityService,
        compressed: CompressedScreen,
        otp: String,
    ): Boolean {
        val editables = compressed.elements.entries
            .filter { (_, n) -> n.editable }
            .sortedWith(compareBy({ it.value.bounds.top / 40 }, { it.value.bounds.left }))

        if (editables.isEmpty()) return false

        // 1. Multi-box OTP (e.g. 4 or 6 separate 1-digit input boxes lined up on the same row).
        val otpBoxes = editables.filter { (_, n) ->
            val w = n.bounds.right - n.bounds.left
            w in 30..240
        }
        if (otpBoxes.size == otp.length) {
            var okCount = 0
            otpBoxes.forEachIndexed { idx, (_, box) ->
                if (svc.controller.setTextAllowingPassword(box, otp[idx].toString())) okCount++
            }
            if (okCount == otp.length) return true
        }

        // 2. Single OTP field: explicit OTP label first, then focused editable, then first editable.
        val otpField = editables.firstOrNull { (idx, n) ->
            LocalOtpVault.isOtpField(fieldLabel(compressed, idx, n))
        }?.value
            ?: editables.firstOrNull { (_, n) -> n.focused }?.value
            ?: editables.firstOrNull { (_, n) ->
                !LocalOtpVault.isPasswordOnlyField(n.password, fieldLabel(compressed, -1, n))
            }?.value
            ?: return false

        return svc.controller.setTextAllowingPassword(otpField, otp)
    }

    private fun findPasswordField(compressed: CompressedScreen): Map.Entry<Int, UiNode>? {
        return compressed.elements.entries.firstOrNull { (idx, n) ->
            n.editable && LocalOtpVault.isPasswordOnlyField(n.password, fieldLabel(compressed, idx, n))
        } ?: compressed.elements.entries.firstOrNull { (_, n) -> n.password }
    }

    private fun fieldLabel(compressed: CompressedScreen, idx: Int, n: UiNode): String {
        val extra = if (idx >= 0) compressed.fullLabels[idx].orEmpty() else ""
        return listOfNotNull(n.hint, n.contentDescription, n.viewId, extra)
            .filter { it.isNotBlank() }
            .joinToString(" ")
    }
}
