package com.cirava.app.domain.automation

import com.cirava.app.domain.activity.ActivityKind
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalTime
import java.time.format.TextStyle
import java.util.Locale

/**
 * One readable sentence per rule, generated from the typed rule (docs/adr/0046).
 *
 * ## Why this lives in `shared`
 *
 * The builder shows a preview and the server writes the notification that says which rule fired. Two
 * generators would drift, and the drift would land on the person who had read one and then received
 * the other. One generator means the preview and the notification cannot disagree.
 *
 * ## What it must never do
 *
 * No JSON, no SQL, no expression syntax, no internal fact names, no identifiers. A person reading
 * their own rule should see the sentence they meant. Where a name is needed — a member, a place, a
 * circle — the caller supplies it through [Names], because this file has no way to look one up and
 * guessing would produce "notify acct_7f3a…".
 */
object AutomationSummary {

    /**
     * Names for the things a rule points at. Anything absent is rendered as a neutral noun rather
     * than an identifier: "someone", "a place". A missing name is a gap in the caller's data, and
     * showing an opaque id instead would be worse than admitting it.
     */
    data class Names(
        val members: Map<String, String> = emptyMap(),
        val places: Map<String, String> = emptyMap(),
        val circle: String? = null,
        /** How the reader's clock writes a time. Null leaves it to the locale, which cannot know a phone's 12/24-hour choice. */
        val clock: ((LocalTime) -> String)? = null
    ) {
        fun member(id: String): String = members[id] ?: "someone"
        fun place(id: String): String = places[id] ?: "a place"
    }

    /** The whole rule: "When Mum arrives Home after 6:00 PM, notify Arham." */
    fun of(rule: Automation, names: Names = Names(), locale: Locale = Locale.getDefault()): String {
        val subject = subjectOf(rule, names)
        val when0 = trigger(rule.trigger, subject, names, locale)
        val ifs = rule.conditions.mapNotNull { condition(it, names, locale) }
        val then = action(rule.action, names)
        val middle = if (ifs.isEmpty()) "" else " " + ifs.joinToString(" and ")
        return "When $when0$middle, $then."
    }

    /**
     * The three parts separately, for a builder that lays them out in rows rather than a sentence.
     * Same generator, so the rows and the sentence cannot disagree either.
     */
    fun parts(rule: Automation, names: Names = Names(), locale: Locale = Locale.getDefault()): Triple<String, List<String>, String> =
        Triple(
            trigger(rule.trigger, subjectOf(rule, names), names, locale),
            rule.conditions.mapNotNull { condition(it, names, locale) },
            action(rule.action, names)
        )

    /**
     * How the rule refers to whose facts it watches. "I" when it is the owner's own, because "when
     * Arham starts driving" read by Arham is oddly distant.
     */
    private fun subjectOf(rule: Automation, names: Names): String =
        if (rule.subject == rule.owner) "I" else names.member(rule.subject.value)

    private fun trigger(trigger: AutomationTrigger, subject: String, names: Names, locale: Locale): String {
        val they = if (subject == "I") "I" else subject
        val verb = { base: String, s: String -> if (they == "I") base else s }
        return when (trigger) {
            is AutomationTrigger.EntersPlace -> "$they ${verb("arrive at", "arrives at")} ${names.place(trigger.placeId)}"
            is AutomationTrigger.LeavesPlace -> "$they ${verb("leave", "leaves")} ${names.place(trigger.placeId)}"
            AutomationTrigger.StartsDriving -> "$they ${verb("start", "starts")} driving"
            AutomationTrigger.StopsDriving -> "$they ${verb("stop", "stops")} driving"
            is AutomationTrigger.BecomesActivity -> "$they ${verb("start", "starts")} ${activityVerb(trigger.activity)}"
            AutomationTrigger.TripStarts -> "$they ${verb("start", "starts")} a trip"
            is AutomationTrigger.TripWithin -> "${possessive(they)} trip is ${duration(trigger.eta)} from arriving"
            AutomationTrigger.TripArrives -> "$they ${verb("arrive", "arrives")}"
            AutomationTrigger.TripCompletes -> "${possessive(they)} trip finishes"
            is AutomationTrigger.GatheringSoon ->
                if (trigger.lead.isZero) "a plan starts" else "a plan starts in ${duration(trigger.lead)}"
            AutomationTrigger.GatheringCancelled -> "a plan is cancelled"
            AutomationTrigger.GatheringBegins -> "a plan begins"
            is AutomationTrigger.AtTime -> "it is ${time(trigger.time, names, locale)} on ${days(trigger.days, locale)}"
        }
    }

    private fun condition(condition: AutomationCondition, names: Names, locale: Locale): String? = when (condition) {
        is AutomationCondition.TimeWindow ->
            if (condition.to == LocalTime.MIDNIGHT) "after ${time(condition.from, names, locale)}"
            else "between ${time(condition.from, names, locale)} and ${time(condition.to, names, locale)}"
        is AutomationCondition.OnDays -> "on ${days(condition.days, locale)}"
        is AutomationCondition.AboutMember -> "and it is ${names.member(condition.member.value)}"
        is AutomationCondition.AtPlace -> "and they are at ${names.place(condition.placeId)}"
        is AutomationCondition.IsActivity -> "and they are ${activityVerb(condition.activity)}"
        AutomationCondition.OnATrip -> "and they are on a trip"
        AutomationCondition.InvitedToGathering -> "and I am invited"
        is AutomationCondition.BatteryBelow -> "and my battery is under ${condition.percent}%"
        AutomationCondition.Charging -> "and my phone is charging"
    }

    private fun action(action: AutomationAction, names: Names): String = when (action) {
        is AutomationAction.Notify -> "notify ${names.member(action.recipient.value)}"
        AutomationAction.NotifyCircle -> "notify ${names.circle ?: "my circle"}"
        AutomationAction.RemindMe -> "remind me"
        // The author's own words, shown back to them. Quoted so it is clear which part is theirs.
        is AutomationAction.CreateTask -> "add the task “${action.title}”"
        is AutomationAction.Announce -> "announce “${action.text}”"
        is AutomationAction.SendMessage -> "send “${action.body}”"
        is AutomationAction.StartCheckIn -> "check on me for ${durationWords(action.duration)}" +
            (action.arriveAtPlaceId?.let { " or until I reach ${names.place(it)}" } ?: "")
    }

    private fun durationWords(d: java.time.Duration): String {
        val h = d.toHours(); val m = d.toMinutes() % 60
        val hours = if (h == 0L) "" else if (h == 1L) "1 hour" else "$h hours"
        val minutes = if (m == 0L) "" else "$m minutes"
        return listOf(hours, minutes).filter { it.isNotEmpty() }.joinToString(" ")
    }

    private fun activityVerb(activity: ActivityKind): String = when (activity) {
        ActivityKind.Driving -> "driving"
        ActivityKind.Walking -> "walking"
        ActivityKind.Cycling -> "cycling"
        ActivityKind.Stationary -> "still"
        // Unreachable through the typed rule, which refuses it. Worded so that if it ever appears it
        // reads as an admission rather than a claim.
        ActivityKind.Unknown -> "doing something Cirava can't tell"
    }

    private fun possessive(they: String): String = if (they == "I") "my" else "${they}'s"

    /**
     * 12- or 24-hour, by the **reader's** locale. Never a zone: the rule carries its own, and showing
     * it would turn a sentence into a configuration dump.
     *
     * `withLocale` is not optional and was missing at first: `ofLocalizedTime` falls back to the JVM
     * default, so a summary rendered on a server in one locale and previewed on a phone in another
     * would disagree about the very thing this one generator exists to keep identical.
     */
    private fun time(t: LocalTime, names: Names, locale: Locale): String =
        names.clock?.invoke(t) ?: java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT).withLocale(locale).format(t)

    /**
     * "weekdays", "weekends", "every day", or a list. Named sets first, because "Monday, Tuesday,
     * Wednesday, Thursday and Friday" is a sentence nobody reads.
     */
    private fun days(days: Set<DayOfWeek>, locale: Locale): String {
        val weekdays = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)
        val weekend = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
        return when (days) {
            DayOfWeek.entries.toSet() -> "every day"
            weekdays -> "weekdays"
            weekend -> "weekends"
            else -> days.sorted().map { it.getDisplayName(TextStyle.FULL, locale) }.let { list ->
                if (list.size == 1) list.single() else list.dropLast(1).joinToString(", ") + " and " + list.last()
            }
        }
    }

    /** "10 minutes", "1 hour 30 minutes". No "about": a threshold the author typed is exact. */
    private fun duration(d: Duration): String {
        val minutes = d.toMinutes()
        return when {
            minutes < 60 -> "$minutes minute${plural(minutes)}"
            minutes % 60 == 0L -> "${minutes / 60} hour${plural(minutes / 60)}"
            else -> "${minutes / 60} hour${plural(minutes / 60)} ${minutes % 60} minute${plural(minutes % 60)}"
        }
    }

    private fun plural(n: Long) = if (n == 1L) "" else "s"
}
