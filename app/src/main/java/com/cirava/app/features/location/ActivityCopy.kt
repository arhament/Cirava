package com.cirava.app.features.location

import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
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
    fun label(reading: ActivityReading?): UiText? = when (reading?.kind) {
        null, ActivityKind.Unknown -> null
        ActivityKind.Stationary -> res(R.string.activity_copy_stationary)
        ActivityKind.Walking -> res(R.string.activity_copy_walking)
        ActivityKind.Cycling -> res(R.string.activity_copy_cycling)
        ActivityKind.Driving -> res(R.string.activity_copy_driving)
    }

    /** [label] inside a sentence, where English writes it in lower case. */
    private fun labelInline(reading: ActivityReading?): UiText? = when (reading?.kind) {
        null, ActivityKind.Unknown -> null
        ActivityKind.Stationary -> res(R.string.activity_copy_stationary_inline)
        ActivityKind.Walking -> res(R.string.activity_copy_walking_inline)
        ActivityKind.Cycling -> res(R.string.activity_copy_cycling_inline)
        ActivityKind.Driving -> res(R.string.activity_copy_driving_inline)
    }

    /**
     * The label for a reading that may be stale, with the staleness in it.
     *
     * [observedWithin] is deliberately short. An activity ages faster than a position: knowing
     * somebody was at a junction four minutes ago is useful, and knowing they were "driving" four
     * minutes ago is nearly worthless and reads as current. So past that window this says when rather
     * than what, and a caller can still show the position.
     */
    fun labelAt(reading: ActivityReading?, now: Instant, observedWithin: Duration = Duration.ofMinutes(2), inline: Boolean = false): UiText? {
        val label = (if (inline) labelInline(reading) else label(reading)) ?: return null
        val age = Duration.between(reading!!.observedAt, now)
        return if (age <= observedWithin) label else res(R.string.activity_copy_label_aged, label, LocationCopy.age(age.toKotlinDuration()))
    }

    /**
     * What to add when the model is not confident, or null when it is.
     *
     * `Low` says so plainly. `Medium` on cycling says *why* it cannot be more, because "probably
     * cycling" with no reason reads as vagueness rather than as the specific, permanent limit it is:
     * a fast walk and a slow bicycle overlap, and so do a bicycle and congested traffic.
     */
    fun certaintyNote(reading: ActivityReading?): UiText? {
        val r = reading ?: return null
        if (r.kind == ActivityKind.Unknown) return null
        return when {
            r.certainty == ActivityCertainty.High -> null
            r.kind == ActivityKind.Cycling -> res(R.string.activity_copy_note_cycling)
            r.certainty == ActivityCertainty.Low -> res(R.string.activity_copy_note_one_reading)
            else -> res(R.string.activity_copy_note_not_certain)
        }
    }

    /**
     * What to say when there is no reading at all — and it is never "stationary".
     *
     * This is the distinction the whole model protects: a tunnel, a flat battery and a closed app all
     * produce no reading, and showing "stationary" for any of them would be Cirava inventing a claim
     * about somebody's body from the absence of data.
     */
    val NOT_KNOWN: UiText = res(R.string.activity_copy_not_known)

    /** A duration helper, so this file does not depend on kotlin.time at its call sites. */
    private fun Duration.toKotlinDuration(): kotlin.time.Duration = kotlin.time.Duration.parse("PT${seconds}S")
}
