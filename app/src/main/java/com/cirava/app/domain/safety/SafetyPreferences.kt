package com.cirava.app.domain.safety

import com.cirava.app.domain.circle.CircleId
import kotlinx.coroutines.flow.StateFlow
import java.time.Duration

/**
 * The two defaults the start screen pre-fills. Both are conveniences, not
 * authorization: the audience is re-checked when a session starts, and a default
 * that names a circle the person is no longer in is simply not offered.
 */
data class SafetyPreferences(
    val defaultAudience: CircleId? = null,
    val defaultDuration: Duration = DEFAULT_DURATION
) {
    init {
        require(defaultDuration in DURATION_CHOICES) { "defaultDuration must be one of the offered choices" }
    }

    companion object {
        /** INITIAL DEFAULTS — SUBJECT TO UX VALIDATION. */
        val DURATION_CHOICES: List<Duration> = listOf(
            Duration.ofMinutes(30), Duration.ofHours(1), Duration.ofHours(2), Duration.ofHours(4)
        )
        val DEFAULT_DURATION: Duration = Duration.ofHours(1)
        val Default = SafetyPreferences()
    }
}

/** Preferences are not secrets; whatever backs this may be plain app-private storage. */
interface SafetyPreferencesStore {
    val preferences: StateFlow<SafetyPreferences>
    fun update(transform: (SafetyPreferences) -> SafetyPreferences)
}
