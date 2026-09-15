package com.cirava.app.domain.circle

import com.cirava.app.domain.identity.AccountId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class CircleLifecyclePolicyTest {

    private val created = Instant.parse("2026-09-15T10:00:00Z")
    private val expires = Instant.parse("2026-09-15T18:00:00Z")
    private val owner = AccountId("acct_owner")

    private fun permanent() = Circle(CircleId("c1"), "Family", CircleKind.Permanent, owner, created)
    private fun temporary() = Circle(CircleId("c2"), "Wedding", CircleKind.Temporary(expires), owner, created)

    @Test
    fun `permanent circle is active regardless of time`() {
        assertEquals(CircleLifecycle.Active, CircleLifecyclePolicy.evaluate(permanent(), created.plusSeconds(1)))
        assertEquals(CircleLifecycle.Active, CircleLifecyclePolicy.evaluate(permanent(), created.plusSeconds(86_400 * 3650)))
    }

    @Test
    fun `temporary circle is active before expiry`() {
        assertTrue(CircleLifecyclePolicy.isActive(temporary(), expires.minusSeconds(1)))
    }

    @Test
    fun `temporary circle is expired at and after expiry - the boundary is exclusive`() {
        assertEquals(CircleLifecycle.Expired, CircleLifecyclePolicy.evaluate(temporary(), expires))
        assertEquals(CircleLifecycle.Expired, CircleLifecyclePolicy.evaluate(temporary(), expires.plusSeconds(3600)))
        assertFalse(CircleLifecyclePolicy.isActive(temporary(), expires))
    }

    @Test
    fun `expiry is computed, so a stale Active record still reads as Expired`() {
        // The stored lifecycle says Active; the clock says otherwise. The clock wins,
        // which is what makes expiry unable to silently fail.
        val stale = temporary().copy(lifecycle = CircleLifecycle.Active)
        assertEquals(CircleLifecycle.Expired, CircleLifecyclePolicy.evaluate(stale, expires.plusSeconds(1)))
    }

    @Test
    fun `dissolved is terminal regardless of kind or time`() {
        val dissolved = permanent().copy(lifecycle = CircleLifecycle.Dissolved)
        assertEquals(CircleLifecycle.Dissolved, CircleLifecyclePolicy.evaluate(dissolved, created))
        val dissolvedTemp = temporary().copy(lifecycle = CircleLifecycle.Dissolved)
        assertEquals(CircleLifecycle.Dissolved, CircleLifecyclePolicy.evaluate(dissolvedTemp, expires.minusSeconds(1)))
    }

    @Test
    fun `a temporary circle cannot be created already expired`() {
        assertThrows(IllegalArgumentException::class.java) {
            Circle(CircleId("c3"), "Past", CircleKind.Temporary(created.minusSeconds(1)), owner, created)
        }
    }

    @Test
    fun `a circle needs a non-blank name within the limit`() {
        assertThrows(IllegalArgumentException::class.java) {
            Circle(CircleId("c4"), "   ", CircleKind.Permanent, owner, created)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Circle(CircleId("c5"), "x".repeat(Circle.MAX_NAME_LENGTH + 1), CircleKind.Permanent, owner, created)
        }
    }
}
