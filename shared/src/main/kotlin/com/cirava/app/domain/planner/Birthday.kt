package com.cirava.app.domain.planner

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import java.time.Instant
import java.time.LocalDate
import java.time.MonthDay
import java.time.Period

@JvmInline
value class BirthdayId(val value: String) {
    init {
        require(value.isNotBlank()) { "BirthdayId must not be blank" }
    }
}

/**
 * Whose birthday it is.
 *
 * [Person] carries a plain name so a circle can record a grandmother, a cousin or a
 * child who has no Cirava account. **No contacts permission is requested for this** and
 * none ever will be: reading a person's entire address book to store a handful of dates
 * they could type in thirty seconds is exactly the kind of trade Cirava refuses.
 */
sealed interface BirthdaySubject {
    data class Member(val accountId: AccountId) : BirthdaySubject
    data class Person(val name: String) : BirthdaySubject {
        init {
            require(name.isNotBlank() && name.length <= MAX_NAME_LENGTH) {
                "a name is 1 to $MAX_NAME_LENGTH characters"
            }
        }
    }

    companion object {
        const val MAX_NAME_LENGTH = 120
    }
}

/**
 * A birthday a circle keeps (docs/adr/0044).
 *
 * [day] is a [MonthDay] because a birthday is a day of the year, not a date: storing it
 * as a `LocalDate` would force an arbitrary year and invite off-by-one bugs every time it
 * was compared. [year] is separate and optional — knowing someone's age is useful and
 * knowing their birthday does not require it.
 */
data class Birthday(
    val id: BirthdayId,
    val circleId: CircleId,
    val subject: BirthdaySubject,
    val day: MonthDay,
    val year: Int? = null,
    val note: String? = null,
    val remind: Boolean = true,
    val addedBy: AccountId,
    val createdAt: Instant,
    val updatedAt: Instant
) {
    init {
        require(year == null || year in MIN_YEAR..MAX_YEAR) { "an unlikely birth year" }
        require(note == null || note.length <= MAX_NOTE_LENGTH) { "birthday note too long" }
        require(!updatedAt.isBefore(createdAt)) { "a birthday cannot be updated before it was created" }
    }

    /**
     * The next time this comes round on or after [onOrAfter].
     *
     * 29 February is handled explicitly: in a common year it is observed on the 28th,
     * rather than silently throwing or skipping three years out of four.
     */
    fun nextOccurrence(onOrAfter: LocalDate): LocalDate {
        val thisYear = observedIn(onOrAfter.year)
        return if (!thisYear.isBefore(onOrAfter)) thisYear else observedIn(onOrAfter.year + 1)
    }

    private fun observedIn(year: Int): LocalDate =
        if (day.month == java.time.Month.FEBRUARY && day.dayOfMonth == 29 && !java.time.Year.isLeap(year.toLong())) {
            LocalDate.of(year, 2, 28)
        } else {
            day.atYear(year)
        }

    /** The age they are turning on [nextOccurrence], where the year is known. */
    fun turningAgeOn(onOrAfter: LocalDate): Int? {
        val birthYear = year ?: return null
        return Period.between(LocalDate.of(birthYear, 1, 1), nextOccurrence(onOrAfter)).years
    }

    /** A name is personal data, so it does not go to a log. */
    override fun toString(): String =
        "Birthday(id=${id.value}, circleId=${circleId.value}, member=${subject is BirthdaySubject.Member})"

    companion object {
        const val MAX_NOTE_LENGTH = 280
        const val MIN_YEAR = 1900
        const val MAX_YEAR = 2200
    }
}
