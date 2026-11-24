package com.cirava.app.features.automation

import com.cirava.app.domain.automation.AutomationCondition
import com.cirava.app.domain.automation.AutomationTrigger
import java.time.DayOfWeek
import java.time.LocalTime

/** The builder's times, kept out of the composable so they can be checked without a device (2026-11-24). */
object AutomationTimes {
    /** What the pickers open on. */
    val MORNING: LocalTime = LocalTime.of(8, 0)
    val EVENING: LocalTime = LocalTime.of(18, 0)

    /** Every day at [time] — or on the days a rule being edited already names. */
    fun trigger(current: AutomationTrigger?, time: LocalTime, zone: String): AutomationTrigger.AtTime =
        (current as? AutomationTrigger.AtTime)?.copy(time = time) ?: AutomationTrigger.AtTime(time, DayOfWeek.entries.toSet(), zone)

    /** "After [from]", until midnight. After midnight itself is all day, which is no condition at all. */
    fun after(from: LocalTime, zone: String): AutomationCondition.TimeWindow? =
        if (from == LocalTime.MIDNIGHT) null else AutomationCondition.TimeWindow(from, LocalTime.MIDNIGHT, zone)
}
