package com.cirava.app.domain.notification

import com.cirava.app.domain.event.EventCategory
import kotlinx.coroutines.flow.StateFlow
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/**
 * A daily window in which routine notifications are held back, evaluated in the
 * zone the phone is in *at that moment* — never a stored UTC assumption. [start] may
 * be later than [end] (22:00 → 07:00), in which case the window crosses midnight and
 * belongs to the day it started on.
 *
 * Whether a future safety event may cross this window is that phase's decision
 * (docs/adr/0016); nothing here bypasses it yet because nothing yet needs to.
 */
data class QuietPeriod(
    val enabled: Boolean,
    val days: Set<DayOfWeek>,
    val start: LocalTime,
    val end: LocalTime
) {
    init {
        require(start != end) { "a quiet period must have some length" }
    }

    fun isActive(now: Instant, zone: ZoneId): Boolean {
        if (!enabled || days.isEmpty()) return false
        val local = now.atZone(zone)
        val time = local.toLocalTime()
        return if (start.isBefore(end)) {
            local.dayOfWeek in days && !time.isBefore(start) && time.isBefore(end)
        } else {
            (local.dayOfWeek in days && !time.isBefore(start)) ||
                (local.dayOfWeek.minus(1) in days && time.isBefore(end))
        }
    }

    companion object {
        /** Off by default; a sensible window once switched on. INITIAL DEFAULT. */
        val Default = QuietPeriod(enabled = false, days = DayOfWeek.entries.toSet(), start = LocalTime.of(22, 0), end = LocalTime.of(7, 0))
    }
}

/**
 * One switch per category that actually produces events, plus the quiet period.
 * Security has no switch: a session ending is something a person must not be able to
 * mute by accident; the OS channel remains their escape hatch (docs/adr/0016).
 */
data class NotificationPreferences(
    val circleEnabled: Boolean = true,
    val locationEnabled: Boolean = true,
    val quiet: QuietPeriod = QuietPeriod.Default
) {
    fun isEnabled(category: EventCategory): Boolean = when (category) {
        EventCategory.Circle -> circleEnabled
        EventCategory.Location -> locationEnabled
        EventCategory.Security -> true
    }

    companion object {
        val Default = NotificationPreferences()
    }
}

/** Preferences are not secrets; whatever backs this may be plain app-private storage. */
interface NotificationPreferencesStore {
    val preferences: StateFlow<NotificationPreferences>
    fun update(transform: (NotificationPreferences) -> NotificationPreferences)
}
