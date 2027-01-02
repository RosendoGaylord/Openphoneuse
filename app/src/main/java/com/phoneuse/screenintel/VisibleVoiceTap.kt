package com.phoneuse.screenintel

import com.phoneuse.overlay.LuimasCursorManager
import com.phoneuse.overlay.NumberBadgeItem
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.screen.UiNode
import com.phoneuse.service.PhoneUseAccessibilityService

data class NumberCommand(val number: Int?, val clear: Boolean = false)

/**
 * Voice-driven numbered screen control (`show numbers` -> `tap number 3` -> `hide numbers`).
 * Supports English, Hindi, and Bengali commands and digits.
 */
object VisibleVoiceTap {
    private val showSet = setOf(
        "show numbers", "number buttons", "number screen", "show badges",
        "numbers dikhao", "number dikhao", "नंबर दिखाओ", "নম্বর দেখাও", "নাম্বার দেখাও",
    )
    private val hideSet = setOf(
        "hide numbers", "clear numbers", "remove numbers", "close numbers",
        "number hatao", "numbers hatao", "নম্বর সরাও", "নাম্বার সরাও", "নাম্বার বন্ধ করো",
    )
    private val prefixRegex = Regex("""(?:click|tap|press|select) (?:on )?(?:number|badge|num) (\S+)""")
    private val suffixRegex = Regex("""(?:number|নম্বর|নাম্বার|नंबर|नम्बर) (\S+) (?:(?:pe|par|te|e|पर|पे|তে) )?(?:click|tap|press|क्लिक|टैप|ক্লিক|ট্যাপ)(?: karo| koro| करो| করো)?""")
    private val shortTapRegex = Regex("""(\S+) (?:number|নম্বর|নাম্বার|नंबर) (?:tap|click|press|ক্লিক|ট্যাপ)(?: karo| koro| করো)?""")

    private var activePkg: String = ""
    private var activeBadges: List<Pair<NumberBadgeItem, UiNode>> = emptyList()
    private var createdAtMs: Long = 0L

    fun parseCommand(raw: String): NumberCommand? {
        val s = SpokenNumberNormalizer.normalizeDigits(raw)
            .lowercase()
            .trim()
            .trimEnd('.', '!', '?', '।')
            .replace(Regex("""\s+"""), " ")
        if (s in showSet) return NumberCommand(number = null, clear = false)
        if (s in hideSet) return NumberCommand(number = null, clear = true)
        val token = (prefixRegex.matchEntire(s) ?: suffixRegex.matchEntire(s) ?: shortTapRegex.matchEntire(s))
            ?.groupValues?.get(1) ?: return null
        val n = SpokenNumberNormalizer.parseSingleInt(token) ?: return null
        return if (n in 1..48) NumberCommand(number = n) else null
    }

    suspend fun showNumbers(maxBadges: Int = 48): Pair<Boolean, String> {
        val svc = PhoneUseAccessibilityService.instance ?: return false to "Accessibility service is off."
        val snap = svc.controller.snapshot()
        val pkg = snap.packageName.orEmpty()
        val compressed = TreeCompressor.compress(snap, maxElements = 220)
        val items = ArrayList<Pair<NumberBadgeItem, UiNode>>()
        var num = 1
        for ((idx, node) in compressed.elements) {
            if (num > maxBadges.coerceIn(1, 48)) break
            if (node.password || (!node.clickable && !node.editable)) continue
            val b = node.bounds
            if ((b.right - b.left) < 20 || (b.bottom - b.top) < 20) continue
            val label = compressed.fullLabels[idx].orEmpty().ifBlank { node.text.orEmpty() }
            val badge = NumberBadgeItem(
                number = num++,
                label = label.take(28),
                left = b.left,
                top = b.top,
                right = b.right,
                bottom = b.bottom,
            )
            items.add(badge to node)
        }
        if (items.isEmpty()) return false to "No interactive controls found on this screen."
        activePkg = pkg
        activeBadges = items
        createdAtMs = System.currentTimeMillis()
        LuimasCursorManager.showBadges(items.map { it.first }, autoClearMs = 30_000L)
        val sample = items.take(5).filter { it.first.label.isNotBlank() }
            .joinToString(", ") { "${it.first.number}: ${it.first.label}" }
        return true to "Showing ${items.size} numbered controls. $sample"
    }

    suspend fun tapNumber(number: Int): Pair<Boolean, String> {
        val svc = PhoneUseAccessibilityService.instance ?: return false to "Accessibility service is off."
        val now = System.currentTimeMillis()
        if (activeBadges.isEmpty() || now - createdAtMs > 35_000L) {
            LuimasCursorManager.clearBadges()
            return false to "Number badges expired. Say 'show numbers' again."
        }
        val pair = activeBadges.firstOrNull { it.first.number == number }
            ?: return false to "Number $number is not on this screen."
        val (badge, node) = pair
        LuimasCursorManager.clearBadges()
        activeBadges = emptyList()
        val ok = svc.controller.click(node) || svc.controller.tap(badge.centerX, badge.centerY)
        val name = badge.label.ifBlank { "control $number" }
        return ok to if (ok) "Tapped number $number ($name)." else "Could not tap number $number."
    }

    fun hideNumbers(): Pair<Boolean, String> {
        activeBadges = emptyList()
        LuimasCursorManager.clearBadges()
        return true to "Hidden number badges."
    }
}
