package com.phoneuse.bridge

import android.content.Context
import com.phoneuse.taskmemory.PhoneIndex
import java.util.Locale

data class InstalledAppEntry(
    val label: String,
    val packageName: String,
)

sealed interface AppResolveResult {
    data class Exact(val app: InstalledAppEntry) : AppResolveResult
    data class Ambiguous(val query: String, val candidates: List<InstalledAppEntry>) : AppResolveResult
    data class NotFound(val query: String, val suggestions: List<InstalledAppEntry> = emptyList()) : AppResolveResult
}

/**
 * Resolves user-facing app labels & common aliases to **actual installed package names**,
 * reusing Luimas's existing [PhoneIndex] catalog (never guessing OEM package names).
 */
class BridgeAppResolver(private val context: Context) {

    fun loadInstalledApps(forceRefresh: Boolean = false): List<InstalledAppEntry> {
        val catalog = PhoneIndex.scan(context, force = forceRefresh) ?: return emptyList()
        return catalog.apps.map { InstalledAppEntry(it.label, it.pkg) }.distinctBy { it.packageName }
    }

    fun resolve(query: String): AppResolveResult =
        resolveFromCatalog(query, loadInstalledApps())

    /**
     * Returns a compact list of installed apps relevant to [userGoal] (never dumps the full inventory).
     */
    fun relevantAppsForGoal(userGoal: String, maxApps: Int = 5): List<InstalledAppEntry> =
        findRelevantInCatalog(userGoal, loadInstalledApps(), maxApps)

    companion object {
        private val aliases: Map<String, List<String>> = mapOf(
            "calculator" to listOf("calculator", "calc"),
            "settings" to listOf("settings", "android settings", "system settings"),
            "chrome" to listOf("chrome", "google chrome"),
            "browser" to listOf("chrome", "browser", "internet", "firefox", "brave", "edge"),
            "gmail" to listOf("gmail", "mail", "email"),
            "maps" to listOf("maps", "google maps"),
            "youtube" to listOf("youtube", "youtube revanced", "youtube vanced", "revanced", "vanced"),
            "camera" to listOf("camera"),
            "clock" to listOf("clock", "alarm", "timer"),
            "calendar" to listOf("calendar"),
            "notes" to listOf("notes", "keep"),
            "files" to listOf("files", "my files", "file manager"),
            "photos" to listOf("photos", "gallery"),
        )

        private val stopWords = setOf(
            "open", "launch", "start", "the", "and", "then", "tell", "what", "you", "see",
            "for", "into", "from", "with", "that", "this", "app", "find", "click", "search",
            "calculate", "multiplied", "times", "plus", "minus", "divided", "google", "screen",
        )

        fun resolveFromCatalog(query: String, catalog: List<InstalledAppEntry>): AppResolveResult {
            val clean = query.trim().lowercase(Locale.ROOT)
            if (clean.isEmpty() || catalog.isEmpty()) return AppResolveResult.NotFound(query)

            // 1. Direct package match.
            catalog.firstOrNull { it.packageName.lowercase(Locale.ROOT) == clean }?.let {
                return AppResolveResult.Exact(it)
            }

            // 2. Exact label match.
            val exactLabels = catalog.filter { it.label.trim().lowercase(Locale.ROOT) == clean }
            if (exactLabels.size == 1) return AppResolveResult.Exact(exactLabels.first())
            if (exactLabels.size > 1) return AppResolveResult.Ambiguous(query, exactLabels)

            // 3. Alias expansion (e.g. "calc" -> "calculator", "browser" -> installed Chrome/browser).
            val expandedTerms = aliases.entries
                .firstOrNull { (canon, words) -> clean == canon || clean in words }
                ?.let { (canon, words) -> listOf(canon) + words }
                ?: listOf(clean)

            for (term in expandedTerms) {
                val exactTerm = catalog.filter { it.label.trim().lowercase(Locale.ROOT) == term }
                if (exactTerm.size == 1) return AppResolveResult.Exact(exactTerm.first())
                if (exactTerm.size > 1) return AppResolveResult.Ambiguous(query, exactTerm)
            }

            // 4. Package/label contains match.
            val partial = catalog.filter { entry ->
                val lbl = entry.label.lowercase(Locale.ROOT)
                val pkg = entry.packageName.lowercase(Locale.ROOT)
                val youtubeVideo = clean == "youtube"
                (!youtubeVideo || (!lbl.contains("manager") && !lbl.contains("music") &&
                    !pkg.contains(".manager") && !pkg.endsWith(".music"))) &&
                    expandedTerms.any { t ->
                        lbl.contains(t) || pkg.substringAfterLast('.').contains(t)
                    }
            }.distinctBy { it.packageName }

            return when {
                partial.size == 1 -> AppResolveResult.Exact(partial.first())
                partial.size > 1 -> {
                    // Prefer official/system match if exact canonical word appears in label or package suffix.
                    val preferred = partial.firstOrNull { e ->
                        e.packageName.endsWith(".$clean") || e.label.equals(clean, ignoreCase = true)
                    }
                    if (preferred != null && partial.count { it.packageName.endsWith(".$clean") } == 1) {
                        AppResolveResult.Exact(preferred)
                    } else {
                        AppResolveResult.Ambiguous(query, partial.take(5))
                    }
                }
                else -> AppResolveResult.NotFound(query)
            }
        }

        fun findRelevantInCatalog(
            userGoal: String,
            catalog: List<InstalledAppEntry>,
            maxApps: Int = 5,
        ): List<InstalledAppEntry> {
            val low = userGoal.lowercase(Locale.ROOT)
            val found = LinkedHashMap<String, InstalledAppEntry>()

            // Check alias triggers first (highest precision).
            for ((canon, words) in aliases) {
                if (words.any { w -> Regex("""\b${Regex.escape(w)}\b""").containsMatchIn(low) }) {
                    when (val res = resolveFromCatalog(canon, catalog)) {
                        is AppResolveResult.Exact -> found.putIfAbsent(res.app.packageName, res.app)
                        is AppResolveResult.Ambiguous -> res.candidates.take(2).forEach { found.putIfAbsent(it.packageName, it) }
                        is AppResolveResult.NotFound -> Unit
                    }
                }
            }

            // Also check exact multi-char app labels mentioned directly in goal.
            val words = Regex("""[a-z0-9]{3,}""").findAll(low).map { it.value }.filterNot { it in stopWords }.toSet()
            for (entry in catalog) {
                if (found.size >= maxApps) break
                val lbl = entry.label.trim().lowercase(Locale.ROOT)
                if (lbl.length >= 3 && lbl in words) {
                    found.putIfAbsent(entry.packageName, entry)
                }
            }
            return found.values.take(maxApps)
        }

        fun formatPromptHint(apps: List<InstalledAppEntry>): String =
            if (apps.isEmpty()) "" else "Installed apps (use exact package): " +
                apps.joinToString(", ") { "${it.label}=${it.packageName}" } + "."
    }
}
