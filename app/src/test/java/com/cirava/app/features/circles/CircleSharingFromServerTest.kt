package com.cirava.app.features.circles

import com.cirava.app.data.circle.CircleSyncSource
import com.cirava.app.data.circle.LocalCircleRepository
import com.cirava.app.data.location.LocalLocationShareRepository
import com.cirava.app.data.location.cloud.GivenGrants
import com.cirava.app.data.location.cloud.ServerGrantSource
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.getOrNull
import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.circle.service.CircleService
import com.cirava.app.domain.circle.service.InvitationService
import com.cirava.app.domain.circle.service.LocalCircleCommands
import com.cirava.app.domain.circle.service.MembershipService
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import com.cirava.app.domain.location.share.GrantId
import com.cirava.app.domain.location.share.GrantState
import com.cirava.app.domain.location.share.LocationShareGrant
import com.cirava.app.domain.location.share.LocationShareScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * "What is shared" on a circle comes from the server's grants (two phones, 2026-11-28: it read a local store the
 * location service never fills, and said nobody shared while both people did).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CircleSharingFromServerTest {
    private val t0 = Instant.parse("2026-11-28T10:00:00Z")
    private val clock = Clock.fixed(t0, ZoneOffset.UTC)
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")

    @Before fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun reset() = Dispatchers.resetMain()

    private class Identity(account: AccountId, at: Instant) : IdentityRepository {
        override val sessionState: StateFlow<SessionState> =
            MutableStateFlow<SessionState>(SessionState.Authenticated(Session(account, DeviceId("d"), AuthenticationMethod.EmailCode, at, at.plusSeconds(3600)))).asStateFlow()
        override suspend fun awaitSessionState() = sessionState.value
        override suspend fun startEmailSignIn(email: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun verifyEmailCode(code: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun cancelSignIn() = Unit
        override suspend fun startPasskeySignIn() = com.cirava.app.domain.identity.PasskeyCeremonyStart.NotStarted(AuthAttemptState.Unavailable(UnavailableReason.NoBackend))
        override suspend fun completePasskeySignIn(challengeId: String, credentialJson: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun signOut() = Unit
    }

    private class Server : ServerGrantSource { override val givenGrants = MutableStateFlow<GivenGrants?>(null) }

    private fun grant(id: String, from: AccountId, to: AccountId, circle: com.cirava.app.domain.circle.CircleId) =
        LocationShareGrant(GrantId(id), from, to, circle, LocationShareScope.Continuous, t0.minusSeconds(60), null, GrantState.Granted)

    @Test
    fun `the circle shows sharing as the server holds it, both ways, and follows it when it changes`() = runTest {
        val repo = LocalCircleRepository()
        val authz = CircleAuthorization(repo, clock)
        val circles = CircleService(repo, authz, clock)
        val invitations = InvitationService(repo, authz, clock)
        val members = MembershipService(repo, authz, clock)
        val c = circles.create(me, "Test", CircleKind.Permanent).getOrNull()!!
        val link = invitations.create(me, c.id, recipient = null).getOrNull()!!
        invitations.accept(sara, link.token)
        members.confirm(me, c.id, sara)

        val server = Server()
        val vm = CirclesViewModel(Identity(me, t0), repo, LocalCircleCommands(circles, members, invitations), LocalLocationShareRepository(), clock, CircleSyncSource.None, serverGrants = server)
        vm.select(c.id)
        fun row() = (vm.detail.value as CircleDetailState.Content).sharing.single()
        vm.detail.first { it is CircleDetailState.Content }

        // Before the server has answered: nothing known, nothing claimed.
        assertNull(row().iShareWithThem); assertNull(row().theyShareWithMe)

        server.givenGrants.value = GivenGrants(listOf(grant("g1", me, sara, c.id)), listOf(grant("g2", sara, me, c.id)), t0)
        assertNotNull("I share with Sara", row().iShareWithThem)
        assertNotNull("Sara shares with me", row().theyShareWithMe)

        // Sara stops: the server's answer no longer has her grant, and the circle says so.
        server.givenGrants.value = GivenGrants(listOf(grant("g1", me, sara, c.id)), emptyList(), t0)
        assertNotNull(row().iShareWithThem)
        assertNull(row().theyShareWithMe)
        assertEquals(sara, row().member)
    }
}
