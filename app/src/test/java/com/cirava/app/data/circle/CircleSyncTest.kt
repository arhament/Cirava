package com.cirava.app.data.circle

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.contract.v1.ChangeRoleRequest
import com.cirava.contract.v1.CirclesSnapshot
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.RenameCircleRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional

/**
 * The cold start, which is the one thing `CircleSync` gets to do exactly once per process.
 *
 * `sessionState` is a `StateFlow` whose initial value is the `Unauthenticated` placeholder, and the
 * identity repository restores the stored session asynchronously. `CircleSync` treats that value as
 * a sign-out and calls `cache.clear()`, which deletes the Keystore cache record — so before the fix
 * every cold start threw this phone's circles away and the app had nothing to show anyone offline.
 *
 * The two cases below are a pair on purpose: the first says a cold start must not clear, the second
 * says a real sign-out still must. Either alone would pass against a `CircleSync` that had simply
 * stopped clearing anything.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CircleSyncTest {

    private val now = Instant.parse("2026-10-05T09:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val me = AccountId("acct-me")
    private fun session() = Session(me, DeviceId("d"), AuthenticationMethod.Passkey, now, now.plusSeconds(3600))

    /**
     * The real repository's shape: a placeholder flow, and the stored session only evaluated when
     * somebody asks for it. The ordinary test double cannot model this — it reports whatever its flow
     * already holds, which makes "the placeholder" and "a real sign-out" the same value, and a test
     * written against it passes with the fix and without it.
     */
    private class RestoringIdentity(private val restored: SessionState) : IdentityRepository {
        val state = MutableStateFlow<SessionState>(SessionState.Unauthenticated)

        /**
         * Every approach to this repository, in order. The wipe is a *consequence* of the ordering,
         * and a consequence can be hidden by a race — `CachedCircleRepository.clear` finishes on
         * `Dispatchers.IO`, which is how the first draft of this test passed without the fix. The
         * ordering itself cannot be: if the line that awaits the stored session is ever removed,
         * `read` lands first and the assertion fails, whatever the IO thread was doing.
         */
        val order = mutableListOf<String>()
        val reads: Int get() = order.count { it == "await" }
        private val flow = state.asStateFlow()
        override val sessionState: StateFlow<SessionState> get() { order += "read"; return flow }
        override suspend fun awaitSessionState(): SessionState { order += "await"; state.value = restored; return restored }
        override suspend fun startEmailSignIn(email: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun verifyEmailCode(code: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun cancelSignIn() = Unit
        override suspend fun startPasskeySignIn() = com.cirava.app.domain.identity.PasskeyCeremonyStart.NotStarted(AuthAttemptState.Unavailable(UnavailableReason.NoBackend))
        override suspend fun completePasskeySignIn(challengeId: String, credentialJson: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun signOut() { state.value = SessionState.Unauthenticated }
    }

    private class MemoryStore : CircleCacheStore {
        var bytes: ByteArray? = null
        var cleared = 0
        override fun read(): ByteArray? = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes }
        override fun clear() { bytes = null; cleared++ }
    }

    /** Signed in as far as the network is concerned; never reached here, because the app is not in front. */
    private class Access : SessionAccess {
        override suspend fun <T> withAccess(call: suspend (Secret) -> ApiResult<T>): AccountOutcome<T> =
            when (val r = call(Secret("access"))) {
                is ApiResult.Ok -> AccountOutcome.Ok(r.value)
                is ApiResult.Refused -> AccountOutcome.Failed(r.message)
                is ApiResult.Unreachable -> AccountOutcome.Offline
            }
    }

    /** A backend has to exist, or `start` marks the cache local-only and installs no collector at all. */
    private class Api : CircleApi {
        var snapshots = 0
        private fun <T> unreachable(): ApiResult<T> = ApiResult.Unreachable(IllegalStateException("not part of this test"))
        override suspend fun snapshot(access: Secret): ApiResult<CirclesSnapshot> { snapshots++; return ApiResult.Ok(CirclesSnapshot(emptyList(), Instant.EPOCH)) }
        override suspend fun create(access: Secret, key: String, request: CreateCircleRequest) = unreachable<com.cirava.contract.v1.CircleMutationResponse>()
        override suspend fun rename(access: Secret, key: String, circleId: String, request: RenameCircleRequest) = unreachable<com.cirava.contract.v1.CircleMutationResponse>()
        override suspend fun dissolve(access: Secret, key: String, circleId: String) = unreachable<com.cirava.contract.v1.CircleMutationResponse>()
        override suspend fun leave(access: Secret, key: String, circleId: String) = unreachable<com.cirava.contract.v1.CircleMutationResponse>()
        override suspend fun confirm(access: Secret, key: String, circleId: String, accountId: String) = unreachable<com.cirava.contract.v1.CircleMutationResponse>()
        override suspend fun remove(access: Secret, key: String, circleId: String, accountId: String) = unreachable<com.cirava.contract.v1.CircleMutationResponse>()
        override suspend fun changeRole(access: Secret, key: String, circleId: String, accountId: String, request: ChangeRoleRequest) = unreachable<com.cirava.contract.v1.CircleMutationResponse>()
        override suspend fun transferOwnership(access: Secret, key: String, circleId: String, accountId: String) = unreachable<com.cirava.contract.v1.CircleMutationResponse>()
        override suspend fun invite(access: Secret, key: String, circleId: String, request: CreateInvitationRequest) = unreachable<CreateInvitationResponse>()
        override suspend fun accept(access: Secret, key: String, request: InvitationTokenRequest) = unreachable<com.cirava.contract.v1.CircleMutationResponse>()
        override suspend fun revoke(access: Secret, invitationId: String) = unreachable<com.cirava.contract.v1.CircleMutationResponse>()
    }

    private fun sync(scope: CoroutineScope, identity: IdentityRepository, store: MemoryStore, api: Api = Api()) =
        CircleSync(identity, CachedCircleRepository(store, scope), Optional.of(api), Access(), AppForegroundState(), clock, scope)

    /**
     * Real time, on purpose. `CachedCircleRepository.clear` deletes the record inside
     * `withContext(Dispatchers.IO)`, which `advanceUntilIdle` does not wait for — so an assertion
     * made straight after it races the deletion and passes whether or not the wipe was ordered.
     * That is how the first draft of this test passed without the fix.
     */
    private suspend fun clearsWithin(store: MemoryStore, expected: Int, millis: Long = 3_000): Boolean =
        withContext(Dispatchers.Default) {
            withTimeoutOrNull(millis) { while (store.cleared < expected) delay(10); true } == true
        }

    @Test
    fun `a cold start does not clear this phone's circles, and a real sign-out still does`() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        try {
            val store = MemoryStore()
            val identity = RestoringIdentity(SessionState.Authenticated(session()))
            sync(scope, identity, store).start()
            advanceUntilIdle()

            assertEquals("the stored session is read before anything observes the flow", "await", identity.order.firstOrNull())
            assertEquals("and read exactly once", 1, identity.reads)
            // Given the same budget the sign-out below needs, nothing is deleted.
            assertFalse("a cold start must not clear the circle cache", clearsWithin(store, 1))

            // And the branch still works, which is what stops the test above passing against a
            // `CircleSync` that had simply stopped clearing anything.
            identity.signOut()
            advanceUntilIdle()
            assertTrue("nothing of a signed-out account's circles stays on this phone", clearsWithin(store, 1))
        } finally { scope.cancel() }
    }
}
