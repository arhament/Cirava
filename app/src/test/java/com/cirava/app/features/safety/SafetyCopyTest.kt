package com.cirava.app.features.safety

import com.cirava.app.testing.en
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionId
import com.cirava.app.domain.safety.SafetySessionKind
import com.cirava.app.domain.safety.SafetySessionState
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class SafetyCopyTest {
    private val start = Instant.parse("2026-10-31T05:00:00Z")
    private val session = SafetySession(
        SafetySessionId("s1"), AccountId("acct_me"), CircleId("c1"), SafetySessionKind.CheckIn, null,
        createdAt = start, expectedUntil = start.plusSeconds(3600)
    )

    @Test
    fun aCancelledCheckInIsDatedWhenItWasCancelledNotWhenItWouldHaveEnded() {
        val ended = start.plusSeconds(600)
        val line = SafetyCopy.sessionSummary(session.copy(state = SafetySessionState.Cancelled, endedAt = ended)).en()
        assertEquals("Check-in · Cancelled · ${SafetyCopy.time(ended)}", line)
    }

    @Test
    fun aMissedCheckInIsDatedByItsDeadline() {
        val line = SafetyCopy.sessionSummary(session.copy(state = SafetySessionState.Missed, endedAt = start.plusSeconds(4000), missedObservedAt = start.plusSeconds(4000))).en()
        assertEquals("Check-in · Not confirmed in time · ${SafetyCopy.time(session.expectedUntil)}", line)
    }

    @Test
    fun anAlertNamesThePersonWhenTheirNameIsKnown_andNeverShowsACode() {
        val sara = AccountId("b1db57aa-0000-4000-8000-000000000000")
        val alert = com.cirava.app.domain.safety.SafetyAlert(
            com.cirava.app.domain.safety.SafetyAlertId("a1"), sara, CircleId("c1"), com.cirava.app.domain.safety.SafetyAlertCause.HelpRequested, start
        )
        fun title(mine: Boolean = false) = SafetyCopy.alertTitle(AlertRow(alert, com.cirava.app.core.text.UiText.Raw("Family"), isMine = mine, acknowledgedByMe = false)).en()
        val names = com.cirava.app.domain.identity.PersonNames
        try {
            names.directory = emptyMap()
            assertEquals("Someone in Family asked for help", title())
            names.directory = mapOf(sara to "Sara")
            assertEquals("Sara in Family asked for help", title())
            assertEquals("You asked Family for help", title(mine = true))
        } finally { names.directory = emptyMap() }
    }
}
