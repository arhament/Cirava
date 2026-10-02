package com.cirava.app.features.location

import com.cirava.app.domain.activity.ActivityCertainty
import com.cirava.app.domain.activity.ActivityKind
import com.cirava.app.domain.activity.ActivityReading
import java.time.Duration
import java.time.Instant

/**
 * Words for an automatic activity (docs/adr/0046), following the same rule as [LocationCopy]: the
 * copy claims exactly what the model knows, and never rounds a reading up.
 *
 * The product shape this serves is one line beside a name — `Live · Driving` — so the words are short
 * and the hedging lives in [certaintyNote] rather than in the label, which must stay readable at a
 * glance and must not depend on colour to be understood.
 */
object ActivityCopy {

    /** The label. Null when there is nothing honest to say, so a caller omits the line entirely. */
    fun label(reading: ActivityReading?): String? = when (reading?.kind) {
        null, ActivityKind.Unknown -> null
        ActivityKind.Stationary -> "Stationary"
        ActivityKind.Walking -> "Walking"
        ActivityKind.Cycling -> "Cycling"
        ActivityKind.Driving -> "Driving"
    }

    /**
     * The label for a reading that may be stale, with the staleness in it.
     *
     * [observedWithin] is deliberately short. An activity ages faster than a position: knowing
     * somebody was at a junction four minutes ago is useful, and knowing they were "driving" four
     * minutes ago is nearly worthless and reads as current. So past that window this says when rather
     * than what, and a caller can still show the position.
     */
    fun labelAt(reading: ActivityReading?, now: Instant, observedWithin: Duration = Duration.ofMinutes(2)): String? {
        val label = label(reading) ?: return null
        val age = Duration.between(reading!!.observedAt, now)
        return if (age <= observedWithin) label else "$label ${LocationCopy.age(age.toKotlinDuration())} ago"
    }

    /**
     * What to add when the model is not confident, or null when it is.
     *
     * `Low` says so plainly. `Medium` on cycling says *why* it cannot be more, because "probably
     * cycling" with no reason reads as vagueness rather than as the specific, permanent limit it is:
     * a fast walk and a slow bicycle overlap, and so do a bicycle and congested traffic.
     */
    fun certaintyNote(reading: ActivityReading?): String? {
        val r = reading ?: return null
        if (r.kind == ActivityKind.Unknown) return null
        return when {
            r.certainty == ActivityCertainty.High -> null
            r.kind == ActivityKind.Cycling ->
                "Cycling and a brisk walk look alike at this speed, so Cirava doesn't claim to be sure."
            r.certainty == ActivityCertainty.Low -> "Just one reading so far."
            else -> "Not certain yet."
        }
    }

    /**
     * What to say when there is no reading at all — and it is never "stationary".
     *
     * This is the distinction the whole model protects: a tunnel, a flat battery and a closed app all
     * produce no reading, and showing "stationary" for any of them would be Cirava inventing a claim
     * about somebody's body from the absence of data.
     */
    const val NOT_KNOWN = "Cirava can't tell what they're doing right now."

    /** A duration helper, so this file does not depend on kotlin.time at its call sites. */
    private fun Duration.toKotlinDuration(): kotlin.time.Duration = kotlin.time.Duration.parse("PT${seconds}S")
}
