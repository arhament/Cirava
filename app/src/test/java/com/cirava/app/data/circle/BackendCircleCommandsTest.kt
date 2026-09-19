package com.cirava.app.data.circle

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.InvitationLink
import com.cirava.app.domain.circle.InvitationRejection
import com.cirava.app.domain.circle.InvitationState
import com.cirava.app.domain.circle.InvitationToken
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.permission.DenialReason
import com.cirava.contract.v1.ChangeRoleRequest
import com.cirava.contract.v1.CircleDto
import com.cirava.contract.v1.CircleEventDto
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CircleReasons
import com.cirava.contract.v1.CircleView
import com.cirava.contract.v1.CirclesSnapshot
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.InvitationDto
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.MembershipDto
import com.cirava.contract.v1.RenameCircleRequest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** Commands over a scripted server: refusals map exactly, offline never changes the cache, answers replace it. */
@OptIn(ExperimentalCoroutinesApi::class)
class BackendCircleCommandsTest {

    private val now = Instant.parse("2026-09-19T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val me = AccountId("11111111-1111-1111-1111-111111111111")
    private val other = AccountId("22222222-2222-2222-2222-222222222222")
    private val circleId = "33333333-3333-3333-3333-333333333333"

    private class MemoryStore : CircleCacheStore {
        var bytes: ByteArray? = null
        override fun read() = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes }
        override fun clear() { bytes = null }
    }

    /** Always signed in; reports what the server said without any session verdict. */
    private class Access : SessionAccess {
        var offline = false
        override suspend fun <T> withAccess(call: suspend (Secret) -> ApiResult<T>): AccountOutcome<T> {
            if (offline) return AccountOutcome.Offline
            return when (val r = call(Secret("access"))) {
                is ApiResult.Ok -> AccountOutcome.Ok(r.value)
                is ApiResult.Refused -> if (r.status == 401) AccountOutcome.SignedOut else AccountOutcome.Failed(r.message)
                is ApiResult.Unreachable -> AccountOutcome.Offline
            }
        }
    }

    private fun view(vararg members: Pair<AccountId, String>, invitations: List<InvitationDto> = emptyList(), events: List<CircleEventDto> = emptyList()) = CircleView(
        CircleDto(circleId, "Family", "Permanent", null, me.value, now, "Active"),
        members.map { (a, s) -> MembershipDto(circleId, a.value, if (a == me) "Owner" else "Member", s, now, now) },
        invitations, events
    )

    private class Api(var next: ApiResult<CircleView>? = null, var invitationToken: String = "tok-" + "x".repeat(40)) : CircleApi {
        val calls = mutableListOf<String>()
        private fun answer(name: String): ApiResult<CircleMutationResponse> {
            calls += name
            return when (val n = next) {
                is ApiResult.Ok -> ApiResult.Ok(CircleMutationResponse(n.value))
                is ApiResult.Refused -> n
                is ApiResult.Unreachable -> n
                null -> ApiResult.Unreachable(IllegalStateException("unscripted"))
            }
        }
        override suspend fun snapshot(access: Secret) = ApiResult.Ok(CirclesSnapshot(emptyList(), Instant.EPOCH))
        override suspend fun create(access: Secret, key: String, request: CreateCircleRequest) = answer("create:${request.displayName}:$key")
        override suspend fun rename(access: Secret, key: String, circleId: String, request: RenameCircleRequest) = answer("rename:${request.displayName}")
        override suspend fun dissolve(access: Secret, key: String, circleId: String) = answer("dissolve")
        override suspend fun leave(access: Secret, key: String, circleId: String) = answer("leave")
        override suspend fun confirm(access: Secret, key: String, circleId: String, accountId: String) = answer("confirm:$accountId")
        override suspend fun remove(access: Secret, key: String, circleId: String, accountId: String) = answer("remove:$accountId")
        override suspend fun changeRole(access: Secret, key: String, circleId: String, accountId: String, request: ChangeRoleRequest) = answer("role:$accountId:${request.role}")
        override suspend fun transferOwnership(access: Secret, key: String, circleId: String, accountId: String) = answer("transfer:$accountId")
        override suspend fun invite(access: Secret, key: String, circleId: String, request: CreateInvitationRequest): ApiResult<CreateInvitationResponse> {
            calls += "invite"
            return when (val n = next) {
                is ApiResult.Ok -> ApiResult.Ok(CreateInvitationResponse(n.value.invitations.first(), invitationToken, n.value))
                is ApiResult.Refused -> n
                is ApiResult.Unreachable -> n
                null -> ApiResult.Unreachable(IllegalStateException("unscripted"))
            }
        }
        override suspend fun accept(access: Secret, key: String, request: InvitationTokenRequest) = answer("accept:${request.token}")
        override suspend fun revoke(access: Secret, invitationId: String) = answer("revoke:$invitationId")
    }

    private fun refused(reason: String, status: Int = 403) = ApiResult.Refused(status, "Forbidden", reason, "no", null)

    @Test
    fun `a created circle lands in the cache from the server's answer, with the server's id`() = runTest {
        val api = Api(ApiResult.Ok(view(me to "Active", events = listOf(CircleEventDto("e1", circleId, "CircleCreated", me.value, now, null, null, null, null, null)))))
        val cache = CachedCircleRepository(MemoryStore(), backgroundScope)
        val commands = BackendCircleCommands(api, Access(), cache, clock)
        val created = commands.create(me, "  Family ", CircleKind.Permanent)
        assertTrue(created is CircleOutcome.Ok)
        assertEquals(CircleId(circleId), (created as CircleOutcome.Ok).value.id)
        assertEquals(listOf(CircleId(circleId)), cache.observeCirclesFor(me).first().map { it.id })
        assertEquals(Role.Owner, cache.getMembership(CircleId(circleId), me)!!.role)
        assertEquals(1, cache.eventsFor(CircleId(circleId)).size)
        assertTrue(api.calls.single().startsWith("create:Family:"))
        assertTrue("a fresh idempotency key per attempt", api.calls.single().substringAfterLast(':').length >= 32)
    }

    @Test
    fun `every server refusal maps back onto the exact CircleError`() = runTest {
        val api = Api()
        val commands = BackendCircleCommands(api, Access(), CachedCircleRepository(MemoryStore(), backgroundScope), clock)
        api.next = refused(CircleReasons.DENIED_PREFIX + "InsufficientRole")
        assertEquals(CircleOutcome.Err(CircleError.Denied(DenialReason.InsufficientRole)), commands.remove(me, CircleId(circleId), other))
        api.next = refused(CircleReasons.INVITATION_PREFIX + "Exhausted", 409)
        assertEquals(CircleOutcome.Err(CircleError.InvitationRejected(InvitationRejection.Exhausted)), commands.join(me, InvitationToken.fromExposed("t".repeat(32))))
        api.next = refused(CircleReasons.MEMBERSHIP_TRANSITION_PREFIX + "Active>Active", 409)
        assertEquals(CircleOutcome.Err(CircleError.InvalidMembershipTransition(MembershipState.Active, MembershipState.Active)), commands.confirm(me, CircleId(circleId), other))
        api.next = refused(CircleReasons.INVITATION_TRANSITION_PREFIX + "Revoked>Revoked", 409)
        assertEquals(CircleOutcome.Err(CircleError.InvalidInvitationTransition(InvitationState.Revoked, InvitationState.Revoked)), commands.revokeInvitation(me, InvitationId("i")))
        api.next = refused(CircleReasons.CIRCLE_NOT_FOUND, 404)
        assertEquals(CircleOutcome.Err(CircleError.CircleNotFound), commands.dissolve(me, CircleId(circleId)))
        api.next = ApiResult.Refused(400, "ValidationFailed", CircleReasons.INVALID_INPUT, "A circle needs a name", null)
        assertEquals(CircleOutcome.Err(CircleError.InvalidInput("A circle needs a name")), commands.rename(me, CircleId(circleId), " "))
        assertEquals(CircleOutcome.Err(CircleError.InvalidInput("Use ownership transfer to make someone the owner")), commands.changeRole(me, CircleId(circleId), other, Role.Owner))
    }

    @Test
    fun `offline changes nothing and says so`() = runTest {
        val api = Api(ApiResult.Ok(view(me to "Active")))
        val access = Access()
        val cache = CachedCircleRepository(MemoryStore(), backgroundScope)
        val commands = BackendCircleCommands(api, access, cache, clock)
        commands.create(me, "Family", CircleKind.Permanent)
        access.offline = true
        assertEquals(CircleOutcome.Err(CircleError.Unavailable), commands.leave(me, CircleId(circleId)))
        assertEquals(MembershipState.Active, cache.getMembership(CircleId(circleId), me)!!.state)
        access.offline = false
        api.next = ApiResult.Unreachable(java.io.IOException("no route"))
        assertEquals(CircleOutcome.Err(CircleError.Unavailable), commands.leave(me, CircleId(circleId)))
    }

    @Test
    fun `an invitation link carries the token once and the cache remembers it for sharing`() = runTest {
        val invitationDto = InvitationDto("inv-1", circleId, me.value, null, now, now.plusSeconds(86_400), "Pending", 1, 0)
        val api = Api(ApiResult.Ok(view(me to "Active", invitations = listOf(invitationDto))))
        val cache = CachedCircleRepository(MemoryStore(), backgroundScope)
        val commands = BackendCircleCommands(api, Access(), cache, clock)
        commands.create(me, "Family", CircleKind.Permanent)
        val created = commands.createInvitationLink(me, CircleId(circleId)) as CircleOutcome.Ok
        assertEquals(api.invitationToken, created.value.token.expose())
        assertEquals(api.invitationToken, cache.getInvitation(InvitationId("inv-1"))!!.token.expose())
        val link = InvitationLink.build(created.value.token)
        assertEquals("cirava://join/${api.invitationToken}", link)
        assertEquals(created.value.token, InvitationLink.parse(link))
        assertEquals(created.value.token, InvitationLink.parse("  https://cirava.example/join/${api.invitationToken}?utm=x "))
        assertNull(InvitationLink.parse("not a link"))
        assertNull(InvitationLink.parse("cirava://join/short"))
    }

    @Test
    fun `joining lands the person in the server's view of the circle`() = runTest {
        val api = Api(ApiResult.Ok(view(other to "Active", me to "Pending")))
        val cache = CachedCircleRepository(MemoryStore(), backgroundScope)
        val commands = BackendCircleCommands(api, Access(), cache, clock)
        val joined = commands.join(me, InvitationToken.fromExposed("t".repeat(40))) as CircleOutcome.Ok
        assertEquals(MembershipState.Pending, joined.value.state)
        assertEquals(listOf(CircleId(circleId)), cache.observeCirclesFor(me).first().map { it.id })
        assertEquals("accept:" + "t".repeat(40), api.calls.single())
    }
}
