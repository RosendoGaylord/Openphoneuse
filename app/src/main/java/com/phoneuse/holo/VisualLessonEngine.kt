package com.phoneuse.holo

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

enum class LessonKind { FLASHCARDS, NUMBER_GRID, TABLE, STEPS }

data class VisualLessonCard(
    val badge: String,
    val title: String,
    val subtitle: String,
    val emoji: String = "",
    val accentHex: Long = 0xFF38BDF8L,
    val example: String = "",
    val numericValue: Int? = null,
)

data class VisualLesson(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val subtitle: String,
    val kind: LessonKind,
    val cards: List<VisualLessonCard>,
    val activeIndex: Int = 0,
) {
    val activeCard: VisualLessonCard?
        get() = cards.getOrNull(activeIndex.coerceIn(0, (cards.size - 1).coerceAtLeast(0)))

    fun spokenLine(index: Int = activeIndex): String {
        val c = cards.getOrNull(index) ?: return title
        return when (kind) {
            LessonKind.FLASHCARDS -> if (c.badge.length == 1) "${c.badge} for ${c.title}" else c.title
            LessonKind.NUMBER_GRID -> "${c.badge}. ${c.title}"
            LessonKind.TABLE -> "${c.badge} equals ${c.title}"
            LessonKind.STEPS -> "${c.badge}: ${c.title}. ${c.subtitle}".trim()
        }
    }
}

object VisualLessonState {
    private val _lesson = MutableStateFlow<VisualLesson?>(null)
    val lesson: StateFlow<VisualLesson?> = _lesson.asStateFlow()

    fun show(newLesson: VisualLesson) {
        if (newLesson.cards.isEmpty()) return
        _lesson.value = newLesson.copy(activeIndex = newLesson.activeIndex.coerceIn(0, newLesson.cards.lastIndex))
    }

    fun step(delta: Int): VisualLesson? {
        val cur = _lesson.value ?: return null
        if (cur.cards.isEmpty()) return null
        val next = cur.copy(activeIndex = (cur.activeIndex + delta).coerceIn(0, cur.cards.lastIndex))
        _lesson.value = next
        return next
    }

    fun jumpToLabel(rawLabel: String): VisualLesson? {
        val cur = _lesson.value ?: return null
        val q = rawLabel.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return cur
        val num = q.toIntOrNull()
        val idx = cur.cards.indexOfFirst {
            it.badge.equals(q, ignoreCase = true) ||
                it.title.equals(q, ignoreCase = true) ||
                (num != null && it.numericValue == num)
        }.takeIf { it >= 0 } ?: return cur
        val next = cur.copy(activeIndex = idx)
        _lesson.value = next
        return next
    }

    fun dismiss() {
        _lesson.value = null
    }
}

/**
 * 100% offline interactive flashcard generators:
 * English Alphabet (A–Z), Bengali Vowels (অ–ঔ), Numbers (1–100), Multiplication Tables (2–20), Solar System.
 */
object VisualLessonEngine {
    private val ALPHABET = listOf(
        Triple("A", "Apple", "🍎"), Triple("B", "Ball", "⚽"), Triple("C", "Cat", "🐱"),
        Triple("D", "Dog", "🐶"), Triple("E", "Elephant", "🐘"), Triple("F", "Fish", "🐟"),
        Triple("G", "Grapes", "🍇"), Triple("H", "House", "🏠"), Triple("I", "Ice Cream", "🍦"),
        Triple("J", "Juice", "🧃"), Triple("K", "Kite", "🪁"), Triple("L", "Lion", "🦁"),
        Triple("M", "Mango", "🥭"), Triple("N", "Nest", "🪹"), Triple("O", "Orange", "🍊"),
        Triple("P", "Parrot", "🦜"), Triple("Q", "Queen", "👑"), Triple("R", "Rabbit", "🐰"),
        Triple("S", "Sun", "☀️"), Triple("T", "Tiger", "🐯"), Triple("U", "Umbrella", "☂️"),
        Triple("V", "Van", "🚐"), Triple("W", "Watch", "⌚"), Triple("X", "Xylophone", "🎵"),
        Triple("Y", "Yacht", "⛵"), Triple("Z", "Zebra", "🦓"),
    )

    private val BENGALI_VOWELS = listOf(
        Triple("অ", "অজগর", "Python"), Triple("আ", "আম", "Mango"), Triple("ই", "ইঁদুর", "Mouse"),
        Triple("ঈ", "ঈগল", "Eagle"), Triple("উ", "উট", "Camel"), Triple("ঊ", "ঊষা", "Dawn"),
        Triple("ঋ", "ঋতু", "Season"), Triple("এ", "একতারা", "Ektara"), Triple("ঐ", "ঐরাবত", "Elephant"),
        Triple("ও", "ওল", "Yam"), Triple("ঔ", "ঔষধ", "Medicine"),
    )

    private val SOLAR_SYSTEM = listOf(
        Triple("1", "Mercury", "Closest planet to the Sun · 88-day orbit"),
        Triple("2", "Venus", "Hottest planet · thick CO2 atmosphere"),
        Triple("3", "Earth", "Our home · liquid water & oxygen"),
        Triple("4", "Mars", "The Red Planet · Olympus Mons"),
        Triple("5", "Jupiter", "Largest planet · Great Red Spot"),
        Triple("6", "Saturn", "Iconic icy ring system"),
        Triple("7", "Uranus", "Ice giant tilted on its side"),
        Triple("8", "Neptune", "Farthest planet · supersonic winds"),
    )

    fun alphabetLesson(): VisualLesson = VisualLesson(
        title = "English Alphabet (A–Z)",
        subtitle = "26 interactive flashcards",
        kind = LessonKind.FLASHCARDS,
        cards = ALPHABET.map { (ch, word, emoji) ->
            VisualLessonCard(badge = ch, title = word, subtitle = "$ch for $word", emoji = emoji, example = "$ch is for $word")
        },
    )

    fun bengaliVowelsLesson(): VisualLesson = VisualLesson(
        title = "বাংলা স্বরবর্ণ (অ–ঔ)",
        subtitle = "11 interactive Bengali vowel flashcards",
        kind = LessonKind.FLASHCARDS,
        cards = BENGALI_VOWELS.map { (ch, bnWord, en) ->
            VisualLessonCard(badge = ch, title = bnWord, subtitle = "$ch-এ $bnWord ($en)", example = "$ch দিয়ে $bnWord")
        },
    )

    fun numbersLesson(start: Int = 1, end: Int = 100): VisualLesson {
        val lo = start.coerceIn(0, 999)
        val hi = end.coerceIn(lo, lo + 199)
        return VisualLesson(
            title = "Numbers ($lo–$hi)",
            subtitle = "${hi - lo + 1} counting cards",
            kind = LessonKind.NUMBER_GRID,
            cards = (lo..hi).map { n ->
                VisualLessonCard(badge = n.toString(), title = "Number $n", subtitle = if (n % 2 == 0) "Even" else "Odd", numericValue = n)
            },
        )
    }

    fun multiplicationTable(number: Int, upTo: Int = 10): VisualLesson {
        val n = number.coerceIn(1, 100)
        val max = upTo.coerceIn(1, 20)
        return VisualLesson(
            title = "Table of $n",
            subtitle = "$n × 1 to $n × $max",
            kind = LessonKind.TABLE,
            cards = (1..max).map { i ->
                VisualLessonCard(badge = "$n × $i", title = (n * i).toString(), subtitle = "$n times $i equals ${n * i}", numericValue = i)
            },
        )
    }

    fun solarSystemLesson(): VisualLesson = VisualLesson(
        title = "Solar System",
        subtitle = "8 planets from the Sun",
        kind = LessonKind.STEPS,
        cards = SOLAR_SYSTEM.mapIndexed { idx, (pos, name, info) ->
            VisualLessonCard(badge = "Planet $pos", title = name, subtitle = info, emoji = "🪐", numericValue = idx + 1)
        },
    )

    fun listBuiltIns(): List<String> = listOf("alphabet", "bengali_vowels", "numbers", "table", "solar_system")

    fun buildByName(raw: String, param: Int = 2): VisualLesson = when (raw.trim().lowercase(Locale.ROOT)) {
        "alphabet", "abc", "a-z" -> alphabetLesson()
        "bengali_vowels", "swaraborno", "bangla" -> bengaliVowelsLesson()
        "numbers", "counting", "1-100" -> numbersLesson(1, 100)
        "table", "multiplication" -> multiplicationTable(param)
        "solar_system", "planets", "space" -> solarSystemLesson()
        else -> alphabetLesson()
    }
}
