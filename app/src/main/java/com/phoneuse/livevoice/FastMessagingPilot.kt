package com.phoneuse.livevoice

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.screenintel.CrossScriptMatcher
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.delay
import java.net.URLEncoder

/**
 * Zero-screenshot, zero-extra-LLM fast messaging pilot (inspired by DeepX Jarvis's
 * `ContactsAndCommsHub` + `SmartTaskPilot`).
 *
 * - Phone number given -> opens `https://api.whatsapp.com/send?phone=...&text=...` or `smsto:`
 *   directly in 1 step (~1-2s instead of a 9-step screenshot/cloud-LLM AgentLoop).
 * - Contact name given -> launches WhatsApp and walks the Accessibility UI tree directly
 *   (no screenshots, no cloud vision calls) to Search -> contact -> composer -> Send.
 */
object FastMessagingPilot {

    data class ParsedCommand(
        val channel: String, // "whatsapp" or "sms"
        val recipient: String,
        val message: String,
    )

    data class FastResult(
        val handled: Boolean,
        val ok: Boolean,
        val message: String,
        val stayedInApp: Boolean = true,
    )

    private val WA_TRIGGERS = Regex("""(?i)\b(whatsapp|what's\s*app|whats\s*app|হোয়াটসঅ্যাপ|হোয়াটসঅ্যাপ|व्हाट्सएप)\b""")
    private val SMS_TRIGGERS = Regex("""(?i)\b(sms|text\s+message|text\s+msg)\b""")
    private val DIGIT_RUN_RX = Regex("""(?:\+?\d[\d\s\-]{7,17}\d)""")
    private val SPLIT_MSG_RX = Regex(
        """(?i)(?:message\s+likh(?:e|o|kar)?|msg\s+likh(?:e|o|kar)?|likh(?:e|o|kar|un|ুন)|send(?:\s+(?:a|this|the)\s+(?:message|msg))?|saying|bol(?:o|e)|বলো|বলে|লিখে|লিখো|লিখুন|भेजो|लिखकर|saying|:)\s+(.+)$""",
    )
    private val SEND_LABELS = listOf("send", "পাঠান", "সেন্ড", "भेजें")
    private val SEARCH_LABELS = listOf("search", "খুঁজুন", "সার্চ", "खोजें")
    private val WA_PACKAGES = listOf("com.whatsapp", "com.whatsapp.w4b")

    /** Normalizes phone digits for WhatsApp (`api.whatsapp.com/send`), prepending `91` for 10-digit IN numbers. */
    fun normalizeWhatsAppPhone(raw: String): String? {
        val digits = raw.filter { it.isDigit() }
        return when {
            digits.length == 10 -> "91$digits"
            digits.length in 11..15 -> digits
            else -> null
        }
    }

    fun normalizeSmsPhone(raw: String): String? {
        val cleaned = raw.trim().filter { it.isDigit() || it == '+' }
        val digits = cleaned.filter { it.isDigit() }
        return if (digits.length in 5..15) cleaned else null
    }

    fun buildWhatsAppUri(phoneDigits: String, message: String): String {
        val encoded = URLEncoder.encode(message.trim(), "UTF-8").replace("+", "%20")
        return "https://api.whatsapp.com/send?phone=$phoneDigits&text=$encoded"
    }

    fun parseFastWhatsApp(raw: String): ParsedCommand? {
        val text = raw.trim()
        if (!WA_TRIGGERS.containsMatchIn(text)) return null
        val phoneMatch = DIGIT_RUN_RX.find(text) ?: return null
        val phoneDigits = normalizeWhatsAppPhone(phoneMatch.value) ?: return null
        val afterPhone = text.substring(phoneMatch.range.last + 1).trim()
        val msgMatch = SPLIT_MSG_RX.find(afterPhone) ?: SPLIT_MSG_RX.find(text)
        val body = msgMatch?.groupValues?.getOrNull(1)
            ?.replace(Regex("""(?i)\b(reply\s+karo|send\s+karo|pathao|pathiye\s+dao|পাঠাও|পাঠিয়ে\s+দাও|ভেজো)\s*[.!?।]*$"""), "")
            ?.trim()
            .orEmpty()
        if (body.isBlank()) return null
        return ParsedCommand(channel = "whatsapp", recipient = phoneDigits, message = body)
    }

    fun parseFastSms(raw: String): ParsedCommand? {
        val text = raw.trim()
        if (!SMS_TRIGGERS.containsMatchIn(text)) return null
        val phoneMatch = DIGIT_RUN_RX.find(text) ?: return null
        val phone = normalizeSmsPhone(phoneMatch.value) ?: return null
        val afterPhone = text.substring(phoneMatch.range.last + 1).trim()
        val msgMatch = SPLIT_MSG_RX.find(afterPhone) ?: SPLIT_MSG_RX.find(text)
        val body = msgMatch?.groupValues?.getOrNull(1)
            ?.replace(Regex("""(?i)\b(send\s+karo|pathao|pathiye\s+dao|পাঠাও|পাঠিয়ে\s+দাও)\s*[.!?।]*$"""), "")
            ?.trim()
            .orEmpty()
        if (body.isBlank()) return null
        return ParsedCommand(channel = "sms", recipient = phone, message = body)
    }

    fun parseFastCommand(raw: String): ParsedCommand? =
        parseFastWhatsApp(raw) ?: parseFastSms(raw)

    /** Entry point called by Home Screen `AgentRunner` before starting the slow screenshot/LLM AgentLoop. */
    suspend fun tryHandleFastCommand(context: Context, goal: String): FastResult {
        val cmd = parseFastCommand(goal) ?: return FastResult(handled = false, ok = false, message = "")
        return when (cmd.channel) {
            "whatsapp" -> {
                val r = sendWhatsAppDirect(context, cmd.recipient, cmd.message, autoSend = true)
                FastResult(handled = true, ok = r.first, message = r.second)
            }
            "sms" -> {
                val r = sendSmsDirect(cmd.recipient, cmd.message, autoSend = true)
                FastResult(handled = true, ok = r.first, message = r.second)
            }
            else -> FastResult(handled = false, ok = false, message = "")
        }
    }

    suspend fun sendWhatsAppDirect(
        context: Context,
        recipient: String,
        message: String,
        autoSend: Boolean = true,
    ): Pair<Boolean, String> {
        val svc = PhoneUseAccessibilityService.instance
            ?: return false to "Accessibility service is off."
        val cleanMsg = message.trim()
        if (cleanMsg.isEmpty()) return false to "Message text is empty."

        val phoneDigits = normalizeWhatsAppPhone(recipient)
        val installedWa = findInstalledWhatsApp(svc)
        if (phoneDigits != null) {
            val uri = buildWhatsAppUri(phoneDigits, cleanMsg)
            val opened = launchWhatsAppDeepLink(context, uri, installedWa) || svc.controller.openUri(uri)
            if (!opened) return false to "Could not open WhatsApp."
            if (!autoSend) return true to "WhatsApp chat opened with pre-filled message."
            val sent = waitAndTapSend(svc, targetPackages = WA_PACKAGES.toSet(), timeoutMs = 5_000L)
            return if (sent) {
                true to "WhatsApp message sent to $phoneDigits: \"$cleanMsg\""
            } else {
                true to "WhatsApp opened with message ready for $phoneDigits (tap Send to confirm)."
            }
        }

        // Contact name path: deterministic UI-tree navigation (no screenshots, no extra LLM calls).
        val pkg = installedWa ?: return false to "WhatsApp is not installed."
        if (!svc.controller.launchApp(pkg)) return false to "Could not launch WhatsApp."
        delay(900L)

        // 1. Tap Search icon/button
        if (!waitAndTapLabel(svc, SEARCH_LABELS, timeoutMs = 3_000L)) {
            return false to "Opened WhatsApp, but couldn't locate Search button."
        }
        delay(350L)

        // 2. Type recipient name into focused search field
        if (!typeIntoFocusedEditable(svc, recipient.trim())) {
            return false to "Opened WhatsApp search, but couldn't type contact name."
        }
        delay(750L)

        // 3. Tap best matching contact row via BN/HI/EN CrossScriptMatcher
        val contactSnap = TreeCompressor.compress(svc.controller.snapshot(), maxElements = 220)
        val match = CrossScriptMatcher.rankCandidates(
            recipient.trim(),
            contactSnap.fullLabels.entries
                .filter { (idx, _) -> contactSnap.elements[idx]?.editable != true }
                .map { (idx, lbl) -> idx.toString() to lbl },
            minScore = 0.65f,
        ).firstOrNull() ?: return false to "Couldn't find '$recipient' in WhatsApp search."
        val cIdx = match.id.toIntOrNull() ?: return false to "Invalid WhatsApp contact match."
        val cNode = contactSnap.elements[cIdx] ?: return false to "Contact row vanished."
        val (cx, cy) = contactSnap.tapPoint(cIdx)
        if (!(svc.controller.click(cNode) || svc.controller.tap(cx, cy))) {
            return false to "Couldn't open chat with '${match.label}'."
        }
        delay(550L)

        // 4. Type message into composer
        if (!typeIntoFocusedEditable(svc, cleanMsg)) {
            return false to "Opened chat with '${match.label}', but couldn't type message."
        }
        if (!autoSend) return true to "WhatsApp draft ready for ${match.label}."

        // 5. Tap Send
        val sent = waitAndTapSend(svc, targetPackages = WA_PACKAGES.toSet(), timeoutMs = 3_000L)
        return if (sent) {
            true to "WhatsApp message sent to ${match.label}: \"$cleanMsg\""
        } else {
            true to "Message typed for ${match.label} (tap Send to confirm)."
        }
    }

    suspend fun sendSmsDirect(
        recipient: String,
        message: String,
        autoSend: Boolean = true,
    ): Pair<Boolean, String> {
        val svc = PhoneUseAccessibilityService.instance
            ?: return false to "Accessibility service is off."
        val cleanMsg = message.trim()
        if (cleanMsg.isEmpty()) return false to "Message text is empty."
        val uri = LivePhoneTools.buildSmsUri(recipient, cleanMsg)
        if (!svc.controller.openUri(uri)) return false to "Could not open SMS app."
        if (!autoSend) return true to "SMS composer opened with pre-filled message."
        delay(600L)
        val sent = waitAndTapSend(svc, targetPackages = null, timeoutMs = 3_500L)
        return if (sent) {
            true to "SMS sent to $recipient: \"$cleanMsg\""
        } else {
            true to "SMS opened with message ready for $recipient (tap Send to confirm)."
        }
    }

    private suspend fun findInstalledWhatsApp(svc: PhoneUseAccessibilityService): String? {
        val installed = svc.controller.installedApps().map { it.packageName }.toSet()
        return WA_PACKAGES.firstOrNull { it in installed }
    }

    private fun launchWhatsAppDeepLink(context: Context, uri: String, pkg: String?): Boolean =
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (pkg != null) setPackage(pkg)
            }
            context.applicationContext.startActivity(intent)
            true
        }.getOrDefault(false)

    private suspend fun waitAndTapSend(
        svc: PhoneUseAccessibilityService,
        targetPackages: Set<String>?,
        timeoutMs: Long,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val snap = TreeCompressor.compress(svc.controller.snapshot(), maxElements = 220)
            val inTarget = targetPackages == null || snap.packageName in targetPackages
            if (inTarget) {
                // Fast resource-id check first (WhatsApp's exact Send button)
                val byId = snap.elements.entries.firstOrNull { (_, node) ->
                    val id = node.viewId?.lowercase().orEmpty()
                    id.endsWith(":id/send") || id == "send"
                }
                if (byId != null) {
                    val (x, y) = snap.tapPoint(byId.key)
                    if (svc.controller.click(byId.value) || svc.controller.tap(x, y)) return true
                }
                // Fallback: content-desc / label match (EN/BN/HI)
                val byLabel = snap.fullLabels.entries.firstOrNull { (idx, lbl) ->
                    val node = snap.elements[idx]
                    if (node?.editable == true) return@firstOrNull false
                    val l = lbl.trim().lowercase()
                    SEND_LABELS.any { l == it || l.startsWith("$it ") || l == "send sms" || l == "send message" }
                }
                if (byLabel != null) {
                    val node = snap.elements[byLabel.key]
                    if (node != null) {
                        val (x, y) = snap.tapPoint(byLabel.key)
                        if (svc.controller.click(node) || svc.controller.tap(x, y)) return true
                    }
                }
            }
            delay(220L)
        }
        return false
    }

    private suspend fun waitAndTapLabel(
        svc: PhoneUseAccessibilityService,
        labels: List<String>,
        timeoutMs: Long,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val snap = TreeCompressor.compress(svc.controller.snapshot(), maxElements = 220)
            val hit = snap.fullLabels.entries.firstOrNull { (_, lbl) ->
                val low = lbl.trim().lowercase()
                labels.any { low == it || low.startsWith("$it ") }
            }
            if (hit != null) {
                val node = snap.elements[hit.key]
                if (node != null) {
                    val (x, y) = snap.tapPoint(hit.key)
                    if (svc.controller.click(node) || svc.controller.tap(x, y)) return true
                }
            }
            delay(200L)
        }
        return false
    }

    private suspend fun typeIntoFocusedEditable(svc: PhoneUseAccessibilityService, text: String): Boolean {
        val snap = TreeCompressor.compress(svc.controller.snapshot(), maxElements = 220)
        val entry = snap.elements.entries.firstOrNull { it.value.editable && it.value.focused }
            ?: snap.elements.entries.firstOrNull { it.value.editable }
            ?: return false
        return svc.controller.setText(entry.value, text)
    }
}
