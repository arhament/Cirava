package com.cirava.app.domain.location.share

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class LocationShareGrantTest {

    private val now = Instant.parse("2026-09-16T12:00:00Z")
    private val a = AccountId("a")
    private val b = AccountId("b")

    private fun grant(expiresAt: Instant? = null, state: GrantState = GrantState.Granted, revokedAt: Instant? = null) =
        LocationShareGrant(GrantId("g"), a, b, CircleId("c"), LocationShareScope.Continuous, now, expiresAt, state, revokedAt)

    @Test
    fun `a person cannot grant to themselves`() {
        assertThrows(IllegalArgumentException::class.java) {
            LocationShareGrant(GrantId("g"), a, a, CircleId("c"), LocationShareScope.Continuous, now, null, GrantState.Granted)
        }
    }

    @Test
    fun `expiry must be after creation`() {
        assertThrows(IllegalArgumentException::class.java) { grant(expiresAt = now) }
        assertThrows(IllegalArgumentException::class.java) { grant(expiresAt = now.minusSeconds(1)) }
    }

    @Test
    fun `revoked and revokedAt travel together`() {
        assertThrows(IllegalArgumentException::class.java) { grant(state = GrantState.Revoked) }
        assertThrows(IllegalArgumentException::class.java) { grant(state = GrantState.Granted, revokedAt = now) }
    }

    @Test
    fun `expiry is computed at the boundary, never scheduled`() {
        val g = grant(expiresAt = now.plusSeconds(60))
        assertEquals(GrantState.Granted, GrantPolicy.evaluate(g, now.plusSeconds(59)))
        assertEquals(GrantState.Expired, GrantPolicy.evaluate(g, now.plusSeconds(60)))
        assertTrue(GrantPolicy.isEffective(g, now))
        assertFalse(GrantPolicy.isEffective(g, now.plusSeconds(3600)))
    }

    @Test
    fun `revocation outranks expiry and an unbounded grant never expires on its own`() {
        assertEquals(GrantState.Revoked, GrantPolicy.evaluate(grant(expiresAt = now.plusSeconds(1), state = GrantState.Revoked, revokedAt = now), now.plusSeconds(100)))
        assertEquals(GrantState.Granted, GrantPolicy.evaluate(grant(), now.plusSeconds(10L * 365 * 86_400)))
    }

    @Test
    fun `only Continuous exists in this phase`() {
        assertEquals(listOf(LocationShareScope.Continuous), LocationShareScope.entries)
    }
}
