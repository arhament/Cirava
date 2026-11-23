package com.cirava.app.features.planner

import com.cirava.app.R
import com.cirava.app.core.text.UiText
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

class BirthdayInputTest {

    private val today = LocalDate.of(2026, 11, 23)

    private fun reason(r: BirthdayInput.Result): Int? = ((r as? BirthdayInput.Result.Invalid)?.reason as? UiText.Res)?.id

    @Test
    fun `a real date goes through, trimmed, with or without a year`() {
        assertEquals(BirthdayInput.Result.Ok(BirthdayInput.Valid("Ami", 3, 14, null)), BirthdayInput.check("  Ami ", "14", "3", "", today))
        assertEquals(BirthdayInput.Result.Ok(BirthdayInput.Valid("Ami", 2, 29, 2000)), BirthdayInput.check("Ami", "29", "2", "2000", today))
        // 29 February without a year is a birthday like any other.
        assertEquals(BirthdayInput.Result.Ok(BirthdayInput.Valid("Ami", 2, 29, null)), BirthdayInput.check("Ami", "29", "2", "", today))
    }

    @Test
    fun `half a form is incomplete, not wrong`() {
        assertEquals(BirthdayInput.Result.Incomplete, BirthdayInput.check("", "14", "3", "", today))
        assertEquals(BirthdayInput.Result.Incomplete, BirthdayInput.check("Ami", "", "3", "", today))
        assertEquals(BirthdayInput.Result.Incomplete, BirthdayInput.check("Ami", "14", "", "", today))
    }

    @Test
    fun `an impossible date says which part is wrong`() {
        assertEquals(R.string.birthday_input_day, reason(BirthdayInput.check("Ami", "31", "2", "", today)))
        assertEquals(R.string.birthday_input_day, reason(BirthdayInput.check("Ami", "0", "2", "", today)))
        assertEquals(R.string.birthday_input_month, reason(BirthdayInput.check("Ami", "3", "13", "", today)))
        assertEquals(R.string.birthday_input_day, reason(BirthdayInput.check("Ami", "29", "2", "2023", today)))
        assertEquals(R.string.birthday_input_year, reason(BirthdayInput.check("Ami", "1", "1", "2027", today)))
        assertEquals(R.string.birthday_input_year, reason(BirthdayInput.check("Ami", "24", "11", "2026", today)))
        assertEquals(R.string.birthday_input_year, reason(BirthdayInput.check("Ami", "1", "1", "18", today)))
    }
}
