package com.cirava.app.features.planner

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The arithmetic behind "when" on the create-gathering screen, kept out of the composable so it can
 * be checked without a device.
 *
 * The screen used to step the time half an hour at a time with no AM/PM anywhere: "7:00" could be
 * either, a time could be walked past midnight without the date moving, and a gathering could be
 * created for a moment that had already passed. A real picker answers the first; this answers the rest.
 */
object GatheringSchedule {

    /** Where a new gathering starts before anybody touches it: this evening, or tomorrow's once this evening is close. */
    val EVENING: LocalTime = LocalTime.of(19, 0)

    /** An hour, unless the host says otherwise. Long enough to be useful, short enough to be wrong safely. */
    val DEFAULT_LENGTH: Duration = Duration.ofHours(1)

    /** How close to the evening it may be and still default to it: planning "dinner in ten minutes" is rare. */
    private val LEAD: Duration = Duration.ofMinutes(30)

    fun initialDate(now: Instant, zone: ZoneId): LocalDate {
        val local = now.atZone(zone)
        return if (local.toLocalTime().plus(LEAD).isAfter(EVENING) || local.toLocalTime().plus(LEAD).isBefore(local.toLocalTime())) {
            local.toLocalDate().plusDays(1)
        } else {
            local.toLocalDate()
        }
    }

    /** The window handed to the planner. An all-day gathering starts at midnight in [zone] and has no end. */
    fun window(date: LocalDate, time: LocalTime, allDay: Boolean, zone: ZoneId, length: Duration = DEFAULT_LENGTH): Pair<Instant, Instant?> {
        val start = if (allDay) date.atStartOfDay(zone).toInstant() else date.atTime(time).atZone(zone).toInstant()
        return start to (if (allDay) null else start.plus(length))
    }

    /** Whether the chosen start has already gone. An all-day gathering today has not: today is still on. */
    fun isPast(date: LocalDate, time: LocalTime, allDay: Boolean, zone: ZoneId, now: Instant): Boolean =
        if (allDay) date.isBefore(now.atZone(zone).toLocalDate()) else !window(date, time, false, zone).first.isAfter(now)

    /**
     * A time as the phone's own clock writes it: "19:00" where the person chose a 24-hour clock and
     * "7:00 PM" (in their language's words for AM and PM) where they did not. The locale's default
     * short style alone ignores that choice, which is how "7:00" ended up meaning either.
     */
    fun formatTime(time: LocalTime, is24Hour: Boolean, locale: Locale): String =
        com.cirava.app.core.design.component.ClockFormat.format(time, is24Hour, locale)

    /** The date picker speaks UTC midnights; the screen speaks dates. */
    fun toPickerMillis(date: LocalDate): Long = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    fun fromPickerMillis(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
}
