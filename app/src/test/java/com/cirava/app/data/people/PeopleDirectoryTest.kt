package com.cirava.app.data.people

import com.cirava.app.data.circle.LocalCircleRepository
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.getOrNull
import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.circle.service.CircleService
import com.cirava.app.domain.circle.service.InvitationService
import com.cirava.app.domain.circle.service.MembershipService
import com.cirava.app.domain.identity.AccountId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** When the names this person may see have to be read again (docs/adr/0053). */
@OptIn(ExperimentalCoroutinesApi::class)
class PeopleDirectoryTest {
    private val clock = Clock.fixed(Instant.parse("2026-11-24T12:00:00Z"), ZoneOffset.UTC)
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")

    @Test
    fun `somebody joining, being confirmed and leaving each ask for the names again, and a rename does not`() = runTest {
        val repo = LocalCircleRepository()
        val authz = CircleAuthorization(repo, clock)
        val circles = CircleService(repo, authz, clock)
        val invitations = InvitationService(repo, authz, clock)
        val members = MembershipService(repo, authz, clock)
        val seen = ArrayList<Set<String>>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { PeopleDirectory.standings(repo, me).collect { seen += it } }
        assertEquals(listOf(emptySet<String>()), seen)

        val c = circles.create(me, "Family", CircleKind.Permanent).getOrNull()!!
        advanceUntilIdle()
        val link = invitations.create(me, c.id, recipient = null).getOrNull()!!
        assertTrue(invitations.accept(sara, link.token).isOk)
        advanceUntilIdle()
        assertTrue("a joiner waiting to be confirmed", seen.last().any { it.contains("acct_sara:Pending") })

        val before = seen.size
        assertTrue(members.confirm(me, c.id, sara).isOk)
        advanceUntilIdle()
        assertTrue("confirmed: the bug was that this read nothing again", seen.size > before && seen.last().any { it.contains("acct_sara:Active") })

        val settled = seen.size
        circles.rename(me, c.id, "Us")
        advanceUntilIdle()
        assertEquals(settled, seen.size)

        members.leave(sara, c.id)
        advanceUntilIdle()
        assertTrue(seen.size > settled && seen.last().none { it.contains("acct_sara:Active") })
        job.cancel()
    }
}
