package com.cirava.app.domain.circle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The exhaustive transition tables. Every (from, to) pair is asserted, so adding a
 * state without deciding its edges fails here rather than in a user's circle.
 */
class StateMachineTest {

    @Test
    fun `membership - every valid edge is allowed`() {
        val valid = listOf(
            MembershipState.Invited to MembershipState.Pending,
            MembershipState.Invited to MembershipState.Expired,
            MembershipState.Pending to MembershipState.Active,
            MembershipState.Pending to MembershipState.Expired,
            MembershipState.Active to MembershipState.Suspended,
            MembershipState.Active to MembershipState.Left,
            MembershipState.Active to MembershipState.Removed,
            MembershipState.Active to MembershipState.Expired,
            MembershipState.Suspended to MembershipState.Active,
            MembershipState.Suspended to MembershipState.Removed,
            MembershipState.Suspended to MembershipState.Expired
        )
        valid.forEach { (from, to) ->
            assertTrue("$from -> $to should be valid", MembershipTransitions.canTransition(from, to))
        }
    }

    @Test
    fun `membership - every other edge is rejected`() {
        val valid = setOf(
            MembershipState.Invited to MembershipState.Pending,
            MembershipState.Invited to MembershipState.Expired,
            MembershipState.Pending to MembershipState.Active,
            MembershipState.Pending to MembershipState.Expired,
            MembershipState.Active to MembershipState.Suspended,
            MembershipState.Active to MembershipState.Left,
            MembershipState.Active to MembershipState.Removed,
            MembershipState.Active to MembershipState.Expired,
            MembershipState.Suspended to MembershipState.Active,
            MembershipState.Suspended to MembershipState.Removed,
            MembershipState.Suspended to MembershipState.Expired
        )
        var checked = 0
        MembershipState.entries.forEach { from ->
            MembershipState.entries.forEach { to ->
                if ((from to to) !in valid) {
                    assertFalse("$from -> $to must be rejected", MembershipTransitions.canTransition(from, to))
                    checked += 1
                }
            }
        }
        assertEquals(49 - valid.size, checked)
    }

    @Test
    fun `membership - terminal states have no exits, including to themselves`() {
        listOf(MembershipState.Removed, MembershipState.Left, MembershipState.Expired).forEach { terminal ->
            assertTrue(terminal.isTerminal)
            MembershipState.entries.forEach { to ->
                assertFalse("$terminal must not exit to $to", MembershipTransitions.canTransition(terminal, to))
            }
        }
    }

    @Test
    fun `membership - a skipped step is not a shortcut`() {
        // Invited must pass through Pending; a removed member cannot be re-activated.
        assertFalse(MembershipTransitions.canTransition(MembershipState.Invited, MembershipState.Active))
        assertFalse(MembershipTransitions.canTransition(MembershipState.Removed, MembershipState.Active))
        assertFalse(MembershipTransitions.canTransition(MembershipState.Left, MembershipState.Pending))
    }

    @Test
    fun `invitation - every valid edge is allowed and every other edge is rejected`() {
        val valid = setOf(
            InvitationState.Created to InvitationState.Pending,
            InvitationState.Created to InvitationState.Revoked,
            InvitationState.Pending to InvitationState.Accepted,
            InvitationState.Pending to InvitationState.Declined,
            InvitationState.Pending to InvitationState.Expired,
            InvitationState.Pending to InvitationState.Revoked
        )
        InvitationState.entries.forEach { from ->
            InvitationState.entries.forEach { to ->
                assertEquals(
                    "$from -> $to",
                    (from to to) in valid,
                    InvitationTransitions.canTransition(from, to)
                )
            }
        }
    }

    @Test
    fun `invitation - accepted cannot be revoked or re-accepted`() {
        assertFalse(InvitationTransitions.canTransition(InvitationState.Accepted, InvitationState.Revoked))
        assertFalse(InvitationTransitions.canTransition(InvitationState.Accepted, InvitationState.Accepted))
        assertFalse(InvitationTransitions.canTransition(InvitationState.Revoked, InvitationState.Pending))
        assertTrue(InvitationState.Accepted.isTerminal)
        assertTrue(InvitationState.Revoked.isTerminal)
        assertFalse(InvitationState.Pending.isTerminal)
    }
}
