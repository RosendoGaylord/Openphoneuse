package com.phoneuse.taskmemory

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal data class LocalResult(val message: String, val verified: Boolean)

internal data class WindowState(val pkg: String, val id: Int, val keyboard: Boolean)
internal enum class BackEffect { KEYBOARD, WINDOW }

internal fun WindowState.backEffect(next: WindowState): BackEffect? = when {
    next.pkg == "com.android.systemui" || next.pkg.endsWith("permissioncontroller") -> null
    keyboard && !next.keyboard -> BackEffect.KEYBOARD
    !keyboard && !next.keyboard && (pkg != next.pkg || id != next.id) -> BackEffect.WINDOW
    else -> null
}

/** Only repeat observations. Require consecutive samples, even across transient null roots. */
internal suspend fun <T : Any> stableObservation(
    timeoutMs: Long, intervalMs: Long = 85, sample: () -> T?,
): T? = withTimeoutOrNull(timeoutMs) {
    var previous: T? = null
    var confirmed: T? = null
    while (confirmed == null) {
        val current = sample()
        if (current != null && previous == current) confirmed = current
        else delay(intervalMs)
        previous = current
    }
    confirmed
}
