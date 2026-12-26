package com.phoneuse.bridge

import java.util.Locale

enum class TransitionClassification {
    SAME_TARGET,
    AUTHORIZED_DELEGATION,
    IGNORED_OVERLAY_OR_AI,
    UNEXPECTED_PACKAGE,
}

data class TargetTransition(
    val fromPackage: String?,
    val toPackage: String,
    val triggerAction: String,
    val classification: TransitionClassification,
    val reason: String,
    val destinationActivity: String? = null,
    val timestampMs: Long = System.currentTimeMillis(),
)

/**
 * Navigation-aware dynamic target tracker for the experimental bridge.
 *
 * Solves cross-package navigation failures such as Android Settings (`com.android.settings`)
 * delegating Battery settings to OnePlus's OEM package (`com.oplus.battery`), browser handoffs,
 * document viewers, and system pickers — while strictly refusing to adopt unrelated apps,
 * ChatGPT, Luimas, or status-bar overlays.
 */
class TargetNavigationTracker {
    var originalTargetPackage: String? = null
        private set
    var activeTargetPackage: String? = null
        private set
    var activeTargetActivity: String? = null
        private set
    var lastObservedForeground: String? = null
        private set
    var lastCapturedPackage: String? = null
        private set

    private val _history = ArrayList<TargetTransition>()
    val history: List<TargetTransition> get() = _history.toList()

    fun reset() {
        originalTargetPackage = null
        activeTargetPackage = null
        activeTargetActivity = null
        lastObservedForeground = null
        lastCapturedPackage = null
        _history.clear()
    }

    /** Sets an explicit user/AI-requested root target package (e.g. from `open_app`). */
    fun setExplicitTarget(pkg: String, activity: String? = null, triggerAction: String = "open_app") {
        if (pkg.isBlank() || pkg in excludedTargetPackages) return
        val prev = activeTargetPackage
        if (originalTargetPackage == null) originalTargetPackage = pkg
        activeTargetPackage = pkg
        activeTargetActivity = activity
        lastObservedForeground = pkg
        if (prev != pkg) {
            record(
                TargetTransition(
                    fromPackage = prev,
                    toPackage = pkg,
                    triggerAction = triggerAction,
                    classification = if (prev == null) TransitionClassification.SAME_TARGET else TransitionClassification.AUTHORIZED_DELEGATION,
                    reason = "Explicitly opened target package '$pkg'",
                    destinationActivity = activity,
                ),
            )
        }
    }

    fun recordCaptured(pkg: String?) {
        lastCapturedPackage = pkg
    }

    fun clearTarget(reason: String = "Returned home") {
        val prev = activeTargetPackage
        activeTargetPackage = null
        activeTargetActivity = null
        if (prev != null) {
            BridgeEventLog.info("TargetTracker", "Cleared active target '$prev': $reason")
        }
    }

    /**
     * Evaluates a foreground package observed right after [triggerAction].
     * Updates [activeTargetPackage] ONLY when strong delegation evidence matches.
     */
    fun observeTransition(
        observedPackage: String?,
        observedActivity: String? = null,
        triggerAction: String,
        targetLabel: String? = null,
        ownPackage: String = "ai.luimas.assistant",
    ): TargetTransition? {
        val pkg = observedPackage?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        lastObservedForeground = pkg
        val current = activeTargetPackage

        val classification = classifyTransition(
            currentTarget = current,
            observedPackage = pkg,
            triggerAction = triggerAction,
            targetLabel = targetLabel,
            ownPackage = ownPackage,
        )
        val transition = TargetTransition(
            fromPackage = current,
            toPackage = pkg,
            triggerAction = triggerAction,
            classification = classification.first,
            reason = classification.second,
            destinationActivity = observedActivity,
        )

        when (transition.classification) {
            TransitionClassification.SAME_TARGET -> {
                if (observedActivity != null) activeTargetActivity = observedActivity
            }
            TransitionClassification.AUTHORIZED_DELEGATION -> {
                if (originalTargetPackage == null) originalTargetPackage = current ?: pkg
                activeTargetPackage = pkg
                activeTargetActivity = observedActivity
                record(transition)
            }
            TransitionClassification.IGNORED_OVERLAY_OR_AI,
            TransitionClassification.UNEXPECTED_PACKAGE,
            -> {
                record(transition)
            }
        }
        return transition
    }

    /** Returns ordered restoration candidates: exact active destination first, then parent/original target. */
    fun restorationCandidates(): List<String> = buildList {
        activeTargetPackage?.let(::add)
        originalTargetPackage?.let { if (it !in this) add(it) }
        for (t in _history.asReversed()) {
            if (t.classification == TransitionClassification.AUTHORIZED_DELEGATION && t.fromPackage != null && t.fromPackage !in this) {
                add(t.fromPackage)
            }
        }
    }.filterNot { it in excludedTargetPackages }

    fun snapshotLabel(): String =
        "orig=${originalTargetPackage ?: "none"} active=${activeTargetPackage ?: "none"}" +
            (activeTargetActivity?.let { " act=${it.substringAfterLast('.')}" } ?: "") +
            " fg=${lastObservedForeground ?: "?"} cap=${lastCapturedPackage ?: "?"} hops=${_history.size}"

    private fun record(t: TargetTransition) {
        _history.add(t)
        BridgeEventLog.info(
            "TargetTracker",
            "${t.classification}: ${t.fromPackage ?: "none"} -> ${t.toPackage} (via=${t.triggerAction}): ${t.reason}",
        )
    }

    companion object {
        private val excludedTargetPackages = setOf(
            "com.android.systemui",
            BridgeConstants.CHATGPT_PACKAGE,
        )

        private val launcherPackages = setOf(
            "com.android.launcher",
            "com.android.launcher3",
            "com.oplus.launcher",
            "com.oneplus.launcher",
            "com.google.android.apps.nexuslauncher",
            "com.sec.android.app.launcher",
            "com.miui.home",
        )

        private val navigationActions = setOf(
            "open_app",
            "open_settings",
            "click_element",
            "scroll_and_click",
            "tap",
            "search_web",
            "go_back",
            "back",
        )

        private val settingsRootPackages = setOf(
            "com.android.settings",
            "com.oplus.settings",
            "com.coloros.settings",
        )

        private val delegatedOemPrefixes = listOf(
            "com.oplus.",
            "com.coloros.",
            "com.oneplus.",
            "com.heytap.",
            "com.samsung.android.",
            "com.miui.securitycenter",
            "com.android.settings.",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.documentsui",
            "com.google.android.documentsui",
            "com.android.intentresolver",
            "com.google.android.gms",
        )

        private val settingsDelegatedKeywords = listOf(
            "battery", "power", "display", "sound", "notification", "security",
            "privacy", "storage", "memory", "ram", "wifi", "bluetooth", "network",
            "apps", "wellbeing", "accessibility", "location", "account", "about",
            "update", "system", "safety", "emergency", "developer",
        )

        private val browserAndViewerPackages = setOf(
            "com.android.chrome",
            "org.mozilla.firefox",
            "com.brave.browser",
            "com.microsoft.emmx",
            "com.android.browser",
            "com.heytap.browser",
            "com.google.android.apps.docs",
            "com.adobe.reader",
        )

        fun isLauncherPackage(pkg: String?): Boolean =
            pkg != null && pkg.lowercase(Locale.ROOT) in launcherPackages

        fun isSensitiveDelegatedPackage(pkg: String?): Boolean {
            val low = pkg?.lowercase(Locale.ROOT) ?: return false
            return low.contains("permissioncontroller") ||
                low.contains("packageinstaller") ||
                low.contains("safecenter") ||
                low.contains("biometric") ||
                low.contains("wallet") ||
                low.contains("pay")
        }

        fun classifyTransition(
            currentTarget: String?,
            observedPackage: String,
            triggerAction: String,
            targetLabel: String? = null,
            ownPackage: String = "ai.luimas.assistant",
        ): Pair<TransitionClassification, String> {
            val obs = observedPackage.lowercase(Locale.ROOT)
            val cur = currentTarget?.lowercase(Locale.ROOT)

            if (cur != null && obs == cur) {
                return TransitionClassification.SAME_TARGET to "Remained in '$observedPackage'"
            }
            if (obs == ownPackage.lowercase(Locale.ROOT) || obs in excludedTargetPackages) {
                return TransitionClassification.IGNORED_OVERLAY_OR_AI to "Excluded AI/self/SystemUI window '$observedPackage'"
            }
            if (obs in launcherPackages) {
                return TransitionClassification.IGNORED_OVERLAY_OR_AI to "Transient launcher window '$observedPackage' ignored"
            }

            val act = triggerAction.lowercase(Locale.ROOT)
            if (act !in navigationActions) {
                return TransitionClassification.UNEXPECTED_PACKAGE to "Non-navigation action '$act' should not change target to '$observedPackage'"
            }

            if (act == "open_app" || act == "open_settings" || act == "search_web") {
                return TransitionClassification.AUTHORIZED_DELEGATION to "Explicit '$act' launched '$observedPackage'"
            }

            // Settings subpage delegated to an OEM/system package (e.g., com.android.settings -> com.oplus.battery).
            if (cur in settingsRootPackages) {
                val isOemDelegated = delegatedOemPrefixes.any { obs.startsWith(it) }
                val labelHit = targetLabel?.lowercase(Locale.ROOT)?.let { lbl ->
                    settingsDelegatedKeywords.any { lbl.contains(it) && obs.contains(it.take(4)) }
                } == true
                if (isOemDelegated || labelHit) {
                    return TransitionClassification.AUTHORIZED_DELEGATION to "Settings delegated subpage '$observedPackage' after '$act' (${targetLabel ?: "ui"})"
                }
            }

            // Legitimate cross-package handoff after click (file pickers, viewers, browser handoffs, returning to parent).
            if (obs in browserAndViewerPackages || delegatedOemPrefixes.any { obs.startsWith(it) }) {
                return TransitionClassification.AUTHORIZED_DELEGATION to "Authorized delegated handoff '$observedPackage' after '$act'"
            }

            // Returning back to a Settings root via back navigation.
            if ((act == "back" || act == "go_back") && obs in settingsRootPackages) {
                return TransitionClassification.AUTHORIZED_DELEGATION to "Navigated back to Settings root '$observedPackage'"
            }

            return TransitionClassification.UNEXPECTED_PACKAGE to "Unrecognized cross-package shift '$currentTarget' -> '$observedPackage' after '$act'"
        }
    }
}
