package com.cirava.app.features.planner

import com.cirava.app.R
import com.cirava.app.core.text.UiText
import com.cirava.app.core.text.res
import java.time.DateTimeException
import java.time.LocalDate
import java.time.MonthDay

/**
 * Checks a typed birthday before it is sent (2026-11-23).
 *
 * The form used to send whatever was typed and clear itself straight away: "31 / 2" was refused by
 * the view model with a message only Today showed, and the person's typing was already gone. Now the
 * button stays off until the date is real, and says which part is wrong.
 */
object BirthdayInput {

    data class Valid(val name: String, val month: Int, val day: Int, val year: Int?)

    sealed interface Result {
        data class Ok(val value: Valid) : Result
        /** Nothing typed yet in a required field: not an error worth shouting about. */
        data object Incomplete : Result
        data class Invalid(val reason: UiText) : Result
    }

    fun check(name: String, day: String, month: String, year: String, today: LocalDate): Result {
        if (name.isBlank() || day.isBlank() || month.isBlank()) return Result.Incomplete
        val d = day.toIntOrNull() ?: return Result.Invalid(res(R.string.birthday_input_day))
        val m = month.toIntOrNull() ?: return Result.Invalid(res(R.string.birthday_input_month))
        if (m !in 1..12) return Result.Invalid(res(R.string.birthday_input_month))
        // MonthDay knows 29 February is a day and 30 February is not.
        try { MonthDay.of(m, d) } catch (e: DateTimeException) { return Result.Invalid(res(R.string.birthday_input_day)) }
        val y = if (year.isBlank()) null else year.toIntOrNull() ?: return Result.Invalid(res(R.string.birthday_input_year))
        if (y != null) {
            val born = try { LocalDate.of(y, m, d) } catch (e: DateTimeException) {
                // 29 February in a year that had none.
                return Result.Invalid(res(R.string.birthday_input_day))
            }
            if (y < EARLIEST_YEAR || born.isAfter(today)) return Result.Invalid(res(R.string.birthday_input_year))
        }
        return Result.Ok(Valid(name.trim(), m, d, y))
    }

    private const val EARLIEST_YEAR = 1900
}
