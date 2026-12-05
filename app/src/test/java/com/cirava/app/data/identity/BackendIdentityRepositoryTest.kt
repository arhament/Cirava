package com.cirava.app.data.identity

import com.cirava.app.core.security.Secret
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthFailure
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.PasskeyCeremonyStart
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import com.cirava.contract.v1.AccountResponse
import com.cirava.contract.v1.AuditResponse
import com.cirava.contract.v1.DeleteAccountResponse
import com.cirava.contract.v1.DeviceDescriptor
import com.cirava.contract.v1.EmailCodeStartResponse
import com.cirava.contract.v1.PasskeyAuthenticationOptionsResponse
import com.cirava.contract.v1.PasskeyRegistrationOptionsResponse
import com.cirava.contract.v1.PasskeyRegistrationResponse
import com.cirava.contract.v1.PasskeySummary
import com.cirava.contract.v1.RefreshResponse
import com.cirava.contract.v1.RevokeAllResponse
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.SessionSummary
import com.cirava.contract.v1.SessionsResponse
import com.cirava.contract.v1.SignInResponse
import com.cirava.contract.v1.WireErrorCodes
import com.cirava.contract.v1.WireReasons
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional

/**
 * The repository's local guarantees (fail closed, sign-out always succeeds) and its
 * server behaviour over a scripted [IdentityApi]: one refresh at a time, verdicts
 * applied only when the server gives one, offline never mistaken for signed-out.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackendIdentityRepositoryTest {

    private val now = Instant.parse("2026-09-15T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val devices = object : DeviceDescriptorProvider {
        override fun describe(deviceId: String) = DeviceDescriptor(deviceId, "Test phone", "android", "1.0")
    }

    private fun session(expiresAt: Instant, accessExpiresAt: Instant = now.plusSeconds(600)) = StoredSession(
        session = Session(AccountId("acct_1"), DeviceId("dev_1"), AuthenticationMethod.Passkey, now.minusSeconds(3600), expiresAt),
        sessionId = "sess_1",
        refreshToken = Secret("refresh_1"),
        accessToken = Secret("access_1"),
        accessExpiresAt = accessExpiresAt
    )

    private fun repository(store: FakeSecureCredentialStore, scope: TestScope, api: IdentityApi? = null, keys: DeviceKeyStore = NoDeviceKeys) =
        BackendIdentityRepository(store = store, clock = clock, scope = scope, api = Optional.ofNullable(api), devices = devices, deviceKeys = keys)

    // ---- local guarantees, unchanged from the pre-backend repository ------------------------------------------------

    @Test
    fun `empty store yields Unauthenticated`() = runTest {
        assertEquals(SessionState.Unauthenticated, repository(FakeSecureCredentialStore(), this).awaitSessionState())
    }

    @Test
    fun `live stored session yields Authenticated`() = runTest {
        val stored = session(expiresAt = now.plusSeconds(3600))
        assertEquals(SessionState.Authenticated(stored.session), repository(FakeSecureCredentialStore(stored), this).awaitSessionState())
    }

    @Test
    fun `expired stored session yields Expired and keeps the record`() = runTest {
        val stored = session(expiresAt = now.minusSeconds(1))
        val store = FakeSecureCredentialStore(stored)
        assertEquals(SessionState.Expired(stored.session), repository(store, this).awaitSessionState())
        assertEquals(stored, store.read())
    }

    @Test
    fun `corrupt store fails closed - Unauthenticated and wiped`() = runTest {
        val store = FakeSecureCredentialStore(failWith = CredentialStoreException.Corrupt())
        assertEquals(SessionState.Unauthenticated, repository(store, this).awaitSessionState())
        assertTrue(store.cleared)
    }

    @Test
    fun `unavailable key fails closed - Unauthenticated and wiped`() = runTest {
        val store = FakeSecureCredentialStore(failWith = CredentialStoreException.KeyUnavailable())
        assertEquals(SessionState.Unauthenticated, repository(store, this).awaitSessionState())
        assertTrue(store.cleared)
    }

    @Test
    fun `an untyped platform failure while reading fails closed`() = runTest {
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600)), failWith = IllegalStateException("Invalid key blob"))
        assertEquals(SessionState.Unauthenticated, repository(store, this).awaitSessionState())
        assertTrue(store.cleared)
    }

    @Test
    fun `signOut wipes the store and becomes Unauthenticated`() = runTest {
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600)))
        val repo = repository(store, this)
        assertTrue(repo.awaitSessionState() is SessionState.Authenticated)
        repo.signOut()
        assertEquals(SessionState.Unauthenticated, repo.sessionState.value)
        assertTrue(store.cleared)
        assertNull(store.read())
    }

    @Test
    fun `signOut succeeds even when the store cannot be cleared`() = runTest {
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600)), clearFailsWith = IllegalStateException("keystore wedged"))
        val repo = repository(store, this)
        repo.awaitSessionState()
        repo.signOut()
        assertEquals(SessionState.Unauthenticated, repo.sessionState.value)
    }

    @Test
    fun `signOut works even when nothing was loaded yet`() = runTest {
        val repo = repository(FakeSecureCredentialStore(failWith = CredentialStoreException.Corrupt()), this)
        repo.signOut()
        assertEquals(SessionState.Unauthenticated, repo.sessionState.value)
    }

    @Test
    fun `signOut tells the server first, best effort, then wipes even if the server is gone`() = runTest {
        val api = FakeIdentityApi()
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600)))
        val repo = repository(store, this, api)
        repo.awaitSessionState()
        api.unreachable = true
        repo.signOut()
        assertEquals(listOf("logout:access_1"), api.calls)
        assertEquals(SessionState.Unauthenticated, repo.sessionState.value)
        assertTrue(store.cleared)
    }

    @Test
    fun `without a backend every sign-in path reports NoBackend rather than pretending`() = runTest {
        val repo = repository(FakeSecureCredentialStore(), this)
        assertEquals(AuthAttemptState.Unavailable(UnavailableReason.NoBackend), repo.startEmailSignIn("a@b.co"))
        assertEquals(AuthAttemptState.Unavailable(UnavailableReason.NoBackend), repo.verifyEmailCode("123456"))
        assertEquals(PasskeyCeremonyStart.NotStarted(AuthAttemptState.Unavailable(UnavailableReason.NoBackend)), repo.startPasskeySignIn())
        assertTrue(repo.account() is AccountOutcome.Failed)
    }

    @Test
    fun `awaitSessionState evaluates the store exactly once`() = runTest {
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600)))
        val repo = repository(store, this)
        repo.awaitSessionState(); repo.awaitSessionState(); repo.sessionState
        assertEquals(1, store.reads)
    }

    @Test
    fun `sessionState accessed cold triggers a background load`() = runTest(StandardTestDispatcher()) {
        val stored = session(now.plusSeconds(3600))
        val repo = repository(FakeSecureCredentialStore(stored), this)
        val flow = repo.sessionState
        assertEquals(SessionState.Unauthenticated, flow.value)
        testScheduler.advanceUntilIdle()
        assertEquals(SessionState.Authenticated(stored.session), flow.value)
    }

    // ---- email sign-in -------------------------------------------------------------------------------------------

    @Test
    fun `email sign-in binds one device id from start to verify and installs the grant`() = runTest {
        val api = FakeIdentityApi()
        val store = FakeSecureCredentialStore()
        val repo = repository(store, this, api)

        val awaiting = repo.startEmailSignIn("  Ana@Example.com ")
        assertEquals(AuthAttemptState.AwaitingCode("Ana@Example.com", now.plusSeconds(600)), awaiting)
        val started = api.calls.single()
        assertTrue(started.startsWith("start:Ana@Example.com:"))
        val deviceId = started.substringAfterLast(':')
        assertTrue(deviceId.length in 8..64)

        assertEquals(AuthAttemptState.Idle, repo.verifyEmailCode("12 34 56"))
        assertEquals("verify:chal-1:123456:$deviceId", api.calls.last())
        val state = repo.sessionState.value as SessionState.Authenticated
        assertEquals(AccountId("acct_9"), state.session.accountId)
        assertEquals(DeviceId(deviceId), state.session.deviceId)
        assertEquals(AuthenticationMethod.EmailCode, state.session.method)
        val stored = store.read()!!
        assertEquals("refresh_new", stored.refreshToken.expose())
        assertEquals("access_new", stored.accessToken.expose())
        assertEquals(now.plusSeconds(900), stored.accessExpiresAt)
        assertEquals(now.plusSeconds(30L * 86_400), stored.session.expiresAt)
    }

    @Test
    fun `email failures map to what the person can act on`() = runTest {
        val api = FakeIdentityApi()
        val repo = repository(FakeSecureCredentialStore(), this, api)
        assertEquals(AuthAttemptState.Failed(AuthFailure.InvalidEmail), repo.startEmailSignIn("nope"))
        api.refuse = ApiResult.Refused(429, WireErrorCodes.RATE_LIMITED, null, "slow down", 60)
        assertEquals(AuthAttemptState.Failed(AuthFailure.RateLimited), repo.startEmailSignIn("a@b.co"))
        api.refuse = null
        api.unreachable = true
        assertEquals(AuthAttemptState.Failed(AuthFailure.NetworkUnavailable), repo.startEmailSignIn("a@b.co"))
        api.unreachable = false

        repo.startEmailSignIn("a@b.co")
        assertEquals(AuthAttemptState.Failed(AuthFailure.InvalidCode), repo.verifyEmailCode("12"))
        api.refuse = ApiResult.Refused(401, WireErrorCodes.UNAUTHORIZED, WireReasons.CODE_INVALID, "wrong", null)
        assertEquals(AuthAttemptState.Failed(AuthFailure.InvalidCode), repo.verifyEmailCode("111111"))
        api.refuse = ApiResult.Refused(401, WireErrorCodes.UNAUTHORIZED, WireReasons.CHALLENGE_EXHAUSTED, "spent", null)
        assertEquals(AuthAttemptState.Failed(AuthFailure.ExpiredCode), repo.verifyEmailCode("111111"))
        api.refuse = null
        assertEquals("a spent code ends the attempt", AuthAttemptState.Failed(AuthFailure.ExpiredCode), repo.verifyEmailCode("123456"))
        assertEquals(SessionState.Unauthenticated, repo.sessionState.value)
    }

    @Test
    fun `a locked account is reported and the state says so`() = runTest {
        val api = FakeIdentityApi()
        val repo = repository(FakeSecureCredentialStore(), this, api)
        repo.startEmailSignIn("a@b.co")
        api.refuse = ApiResult.Refused(403, WireErrorCodes.FORBIDDEN, WireReasons.ACCOUNT_LOCKED, "paused", null)
        assertEquals(AuthAttemptState.Failed(AuthFailure.AccountLocked), repo.verifyEmailCode("123456"))
        assertEquals(SessionState.Locked, repo.sessionState.value)
    }

    // ---- the one refresh path ------------------------------------------------------------------------------------

    @Test
    fun `a fresh access token is used as is`() = runTest {
        val api = FakeIdentityApi()
        val repo = repository(FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.plusSeconds(600))), this, api)
        assertTrue(repo.account() is AccountOutcome.Ok)
        assertEquals(listOf("account:access_1"), api.calls)
    }

    @Test
    fun `an access token about to expire is refreshed first, once, and persisted`() = runTest {
        val api = FakeIdentityApi()
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.plusSeconds(10)))
        val repo = repository(store, this, api)
        val results = listOf(async { repo.account() }, async { repo.sessions() }, async { repo.securityHistory() }).awaitAll()
        assertTrue(results.all { it is AccountOutcome.Ok })
        assertEquals("exactly one refresh for three concurrent callers", 1, api.calls.count { it.startsWith("refresh:") })
        assertEquals("refresh:refresh_1:dev_1", api.calls.first())
        assertTrue(api.calls.drop(1).all { it.endsWith(":access_new") })
        assertEquals("refresh_new", store.read()!!.refreshToken.expose())
        assertEquals(SessionState.Authenticated(store.read()!!.session), repo.sessionState.value)
    }

    @Test
    fun `a 401 SessionExpired on a call triggers one refresh and a retry`() = runTest {
        val api = FakeIdentityApi()
        api.refuseOnce = ApiResult.Refused(401, WireErrorCodes.UNAUTHORIZED, WireReasons.SESSION_EXPIRED, "refresh", null)
        val repo = repository(FakeSecureCredentialStore(session(now.plusSeconds(3600))), this, api)
        assertTrue(repo.account() is AccountOutcome.Ok)
        assertEquals(listOf("account:access_1", "refresh:refresh_1:dev_1", "account:access_new"), api.calls)
    }

    // ---- a refresh whose answer is lost (docs/security/2026-12-refresh-reuse-signout.md) ----------------------------

    @Test
    fun `a refresh its caller stopped waiting for still lands, so the old token is never sent again`() = runTest {
        // A push wake-up gives the circle refresh three seconds; a sleeping network takes longer. The server has
        // already rotated by the time the caller gives up.
        val api = FakeIdentityApi()
        val answer = CompletableDeferred<Unit>()
        api.refreshAnswer = answer
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.plusSeconds(10)))
        val repo = repository(store, this, api)

        assertNull(withTimeoutOrNull(3_000) { repo.account() })
        answer.complete(Unit)
        advanceUntilIdle()

        assertEquals("the rotated pair is kept although nobody was waiting", "refresh_new", store.read()!!.refreshToken.expose())
        assertTrue(repo.account() is AccountOutcome.Ok)
        assertEquals(listOf("refresh:refresh_1:dev_1", "account:access_new"), api.calls)
    }

    @Test
    fun `callers that arrive while a refresh is in flight share it`() = runTest {
        val api = FakeIdentityApi()
        val answer = CompletableDeferred<Unit>()
        api.refreshAnswer = answer
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.plusSeconds(10)))
        val repo = repository(store, this, api)

        val first = async { repo.account() }
        val second = async { repo.sessions() }
        advanceUntilIdle()
        answer.complete(Unit)
        assertTrue(first.await() is AccountOutcome.Ok && second.await() is AccountOutcome.Ok)
        assertEquals(1, api.calls.count { it.startsWith("refresh:") })
    }

    @Test
    fun `a refresh with no answer does not spend an access token that is already dead`() = runTest {
        val api = FakeIdentityApi()
        api.unreachable = true
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.minusSeconds(5)))
        val repo = repository(store, this, api)
        assertEquals(AccountOutcome.Offline, repo.account())
        assertEquals(listOf("refresh:refresh_1:dev_1"), api.calls)
        assertTrue(repo.sessionState.value is SessionState.Authenticated)
        assertEquals("refresh_1", store.read()!!.refreshToken.expose())
    }

    @Test
    fun `a 401 naming no reason is retried through a refresh, not taken as a sign-out`() = runTest {
        // An access token the server no longer knows: rotated by a refresh whose answer this caller never saw.
        val api = FakeIdentityApi()
        api.refuseOnce = ApiResult.Refused(401, WireErrorCodes.UNAUTHORIZED, null, "unknown token", null)
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600)))
        val repo = repository(store, this, api)
        assertTrue(repo.account() is AccountOutcome.Ok)
        assertEquals(listOf("account:access_1", "refresh:refresh_1:dev_1", "account:access_new"), api.calls)
        assertTrue(repo.sessionState.value is SessionState.Authenticated)
    }

    @Test
    fun `a 401 for a token another caller has already replaced is retried with the new one, without a second refresh`() = runTest {
        val api = FakeIdentityApi()
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600)))
        val repo = repository(store, this, api)
        val held = CompletableDeferred<Unit>()
        api.holdAccount = held
        api.refuseToken = "access_1"
        // The first call goes out with access_1 and is held on its way to the server.
        val first = async { repo.account() }
        advanceUntilIdle()
        // Meanwhile another caller is told its access expired, and refreshes.
        assertTrue(repo.sessions() is AccountOutcome.Ok)
        held.complete(Unit)
        assertTrue(first.await() is AccountOutcome.Ok)
        assertEquals(1, api.calls.count { it.startsWith("refresh:") })
        assertEquals("account:access_new", api.calls.last())
        assertTrue(repo.sessionState.value is SessionState.Authenticated)
    }

    @Test
    fun `a refresh the server calls superseded keeps the session`() = runTest {
        val api = FakeIdentityApi()
        api.refuseRefresh = ApiResult.Refused(409, WireErrorCodes.CONFLICT, null, "superseded", null)
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.minusSeconds(5)))
        val repo = repository(store, this, api)
        assertEquals(AccountOutcome.Offline, repo.account())
        assertTrue(repo.sessionState.value is SessionState.Authenticated)
        assertTrue(!store.cleared)
    }

    // ---- cases the final audit asked for (docs/security/refresh-token-fix-final-audit.md) -----------------------------

    @Test
    fun `a pair that cannot be stored is not used, and the old token is kept for the retry`() = runTest {
        val api = FakeIdentityApi()
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.minusSeconds(5)))
        store.writeFailsWith = IllegalStateException("keystore wedged")
        val repo = repository(store, this, api)
        assertEquals(AccountOutcome.Offline, repo.account())
        assertEquals("no call with a token a restart would not find", listOf("refresh:refresh_1:dev_1"), api.calls)
        assertTrue(!store.cleared)
        assertTrue(repo.sessionState.value is SessionState.Authenticated)

        store.writeFailsWith = null
        assertTrue(repo.account() is AccountOutcome.Ok)
        assertEquals("the retry presents the only token ever stored", "refresh:refresh_1:dev_1", api.calls[1])
        assertEquals("refresh_new", store.read()!!.refreshToken.expose())
    }

    @Test
    fun `a 409 that never clears costs one refresh per call and no loop`() = runTest {
        val api = FakeIdentityApi()
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.minusSeconds(5)))
        val repo = repository(store, this, api)
        repeat(3) {
            api.refuseRefresh = ApiResult.Refused(409, WireErrorCodes.CONFLICT, null, "superseded", null)
            assertEquals(AccountOutcome.Offline, repo.account())
        }
        assertEquals(3, api.calls.size)
        assertTrue(api.calls.all { it == "refresh:refresh_1:dev_1" })
        assertTrue(repo.sessionState.value is SessionState.Authenticated)
    }

    @Test
    fun `after process death the next process presents whatever was stored last`() = runTest {
        val api = FakeIdentityApi()
        val answer = CompletableDeferred<Unit>()
        api.refreshAnswer = answer
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.minusSeconds(5)))
        val first = repository(store, this, api)
        assertNull(withTimeoutOrNull(1_000) { first.account() })
        // The process dies here, before the answer: nothing was stored.
        val second = repository(store, this, FakeIdentityApi().also { it.calls.clear() })
        assertEquals("refresh_1", store.read()!!.refreshToken.expose())
        assertTrue(second.awaitSessionState() is SessionState.Authenticated)
        answer.complete(Unit) // let the first repository's coroutine finish so the test scope can close
        advanceUntilIdle()
    }

    @Test
    fun `a waiting caller still gets the new token when the caller that started the refresh is cancelled`() = runTest {
        val api = FakeIdentityApi()
        val answer = CompletableDeferred<Unit>()
        api.refreshAnswer = answer
        val repo = repository(FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.minusSeconds(5))), this, api)
        val starter = async { repo.account() }
        val waiter = async { repo.sessions() }
        advanceUntilIdle()
        starter.cancel()
        answer.complete(Unit)
        assertTrue(waiter.await() is AccountOutcome.Ok)
        assertEquals(1, api.calls.count { it.startsWith("refresh:") })
        assertEquals("sessions:access_new", api.calls.last())
    }

    @Test
    fun `a refresh that lands after sign-out does not bring the session back`() = runTest {
        val api = FakeIdentityApi()
        val answer = CompletableDeferred<Unit>()
        api.refreshAnswer = answer
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.minusSeconds(5)))
        val repo = repository(store, this, api)
        val call = async { repo.account() }
        advanceUntilIdle()
        repo.signOut()
        answer.complete(Unit)
        assertEquals(AccountOutcome.SignedOut, call.await())
        assertNull(store.read())
        assertEquals(SessionState.Unauthenticated, repo.sessionState.value)
    }

    @Test
    fun `offline is offline - the session stays and the call says Offline`() = runTest {
        val api = FakeIdentityApi()
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.plusSeconds(10)))
        val repo = repository(store, this, api)
        api.unreachable = true
        assertEquals(AccountOutcome.Offline, repo.account())
        assertTrue(repo.sessionState.value is SessionState.Authenticated)
        assertEquals("access_1", store.read()!!.accessToken.expose())
    }

    @Test
    fun `a revoked session is wiped and the state says Revoked`() = runTest {
        val api = FakeIdentityApi()
        api.refuse = ApiResult.Refused(401, WireErrorCodes.UNAUTHORIZED, WireReasons.SESSION_REVOKED, "gone", null)
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.plusSeconds(10)))
        val repo = repository(store, this, api)
        assertEquals(AccountOutcome.SignedOut, repo.account())
        assertEquals(SessionState.Revoked, repo.sessionState.value)
        assertTrue(store.cleared)
    }

    @Test
    fun `server verdicts map to the session states the auth screen explains`() = runTest {
        for ((reason, expected) in listOf(
            WireReasons.ACCOUNT_LOCKED to SessionState.Locked,
            WireReasons.ACCOUNT_PENDING_DELETION to SessionState.RecoveryRequired,
            null to SessionState.Unauthenticated
        )) {
            val api = FakeIdentityApi()
            api.refuse = ApiResult.Refused(401, WireErrorCodes.UNAUTHORIZED, reason, "x", null)
            val repo = repository(FakeSecureCredentialStore(session(now.plusSeconds(3600))), this, api)
            assertEquals(AccountOutcome.SignedOut, repo.sessions())
            assertEquals(reason.toString(), expected, repo.sessionState.value)
        }
        val api = FakeIdentityApi()
        api.refuse = ApiResult.Refused(401, WireErrorCodes.UNAUTHORIZED, WireReasons.SESSION_EXPIRED, "x", null)
        val stored = session(now.plusSeconds(3600), accessExpiresAt = now.plusSeconds(10))
        val repo = repository(FakeSecureCredentialStore(stored), this, api)
        assertEquals(AccountOutcome.SignedOut, repo.account())
        assertEquals(SessionState.Expired(stored.session), repo.sessionState.value)
    }

    @Test
    fun `requesting deletion signs this device out with the reason the screen explains`() = runTest {
        val api = FakeIdentityApi()
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600)))
        val repo = repository(store, this, api)
        assertEquals(AccountOutcome.Ok(now.plusSeconds(7L * 86_400)), repo.requestDeletion())
        assertEquals(SessionState.RecoveryRequired, repo.sessionState.value)
        assertTrue(store.cleared)
    }

    @Test
    fun `a grant is stored at whole seconds so memory and disk agree`() = runTest {
        val api = FakeIdentityApi()
        api.fractional = true
        val store = FakeSecureCredentialStore()
        val repo = repository(store, this, api)
        repo.startEmailSignIn("a@b.co")
        repo.verifyEmailCode("123456")
        val inMemory = (repo.sessionState.value as SessionState.Authenticated).session
        val onDisk = StoredSessionCodec.decode(StoredSessionCodec.encode(store.read()!!)).session
        assertEquals(onDisk, inMemory)
        assertEquals(0, inMemory.issuedAt.nano)
    }

    @Test
    fun `a stored session never prints its tokens`() {
        val printed = session(now.plusSeconds(3600)).toString()
        assertTrue(!printed.contains("refresh_1") && !printed.contains("access_1"))
    }

    @Test
    fun `the wire types never print their tokens either`() {
        val grant = SessionGrant("sess_1", "acct_1", "dev_1", "Passkey", "access_secret_value", now, "refresh_secret_value", now, now)
        val request = com.cirava.contract.v1.RefreshRequest("refresh_secret_value", "dev_1")
        for (printed in listOf(grant.toString(), com.cirava.contract.v1.RefreshResponse(grant).toString(), request.toString(), RefreshProof("pk", "sig_value").toString())) {
            assertTrue(printed, !printed.contains("secret_value") && !printed.contains("sig_value"))
        }
    }

    // ---- the fixes for the final audit's findings (docs/security/refresh-token-fix-final-audit.md) --------------------

    @Test
    fun `M4 - a forced refresh that decides nothing is Offline, not a second 401 read as a sign-out`() = runTest {
        // The server no longer accepts access_1 (a refresh whose answer was lost rotated it); the forced refresh then
        // gets no decision: a 409, a 429 or a 5xx. Before the fix the call was retried with access_1, refused again,
        // and that second 401 wiped the session on the phone while the server still held it.
        for (refusal in listOf(
            ApiResult.Refused(409, WireErrorCodes.CONFLICT, null, "superseded", null),
            ApiResult.Refused(429, WireErrorCodes.RATE_LIMITED, null, "slow down", 30),
            ApiResult.Refused(503, WireErrorCodes.UNAVAILABLE, null, "later", null)
        )) {
            val api = FakeIdentityApi()
            api.refuseToken = "access_1"
            api.refuseRefresh = refusal
            val store = FakeSecureCredentialStore(session(now.plusSeconds(3600)))
            val repo = repository(store, this, api)
            assertEquals(refusal.status.toString(), AccountOutcome.Offline, repo.account())
            assertEquals(listOf("account:access_1", "refresh:refresh_1:dev_1"), api.calls)
            assertTrue(repo.sessionState.value is SessionState.Authenticated)
            assertTrue("the session is kept for the next try", !store.cleared)
        }
        val api = FakeIdentityApi()
        api.refuseToken = "access_1"
        api.refreshUnreachable = true
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600)))
        val repo = repository(store, this, api)
        assertEquals(AccountOutcome.Offline, repo.account())
        assertTrue(!store.cleared)
        // When the network comes back, the same refresh token is presented and the phone carries on.
        api.refreshUnreachable = false
        assertTrue(repo.account() is AccountOutcome.Ok)
        assertEquals("refresh:refresh_1:dev_1", api.calls.first { it.startsWith("refresh:") })
    }

    @Test
    fun `L3 - sign-out waits for a refresh in flight and tells the server with the new token`() = runTest {
        val api = FakeIdentityApi()
        val answer = CompletableDeferred<Unit>()
        api.refreshAnswer = answer
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.minusSeconds(5)))
        val repo = repository(store, this, api)
        val call = async { repo.account() }
        advanceUntilIdle()
        val signOut = async { repo.signOut() }
        runCurrent() // not advanceUntilIdle: that would run the clock past the bounded wait
        assertTrue("nothing is sent while the refresh is out", api.calls.none { it.startsWith("logout:") })
        answer.complete(Unit)
        signOut.await()
        call.await()
        assertTrue(api.calls.toString(), "logout:access_new" in api.calls)
        assertTrue(api.calls.none { it == "logout:access_1" })
        assertNull(store.read())
        assertEquals(SessionState.Unauthenticated, repo.sessionState.value)
    }

    @Test
    fun `L3 - a logout refused because its token was just replaced is sent again with the replacement`() = runTest {
        val api = FakeIdentityApi()
        api.refuseToken = "access_1"
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600)))
        val repo = repository(store, this, api)
        repo.signOut()
        assertEquals(listOf("logout:access_1", "refresh:refresh_1:dev_1", "logout:access_new"), api.calls)
        assertNull(store.read())
        assertEquals(SessionState.Unauthenticated, repo.sessionState.value)
    }

    @Test
    fun `L3 - sign-out happens on the phone even when the server never answers`() = runTest {
        val api = FakeIdentityApi()
        val answer = CompletableDeferred<Unit>()
        api.refreshAnswer = answer
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.minusSeconds(5)))
        val repo = repository(store, this, api)
        val call = async { repo.account() }
        advanceUntilIdle()
        repo.signOut() // the refresh never answers: the wait is bounded
        assertNull(store.read())
        assertEquals(SessionState.Unauthenticated, repo.sessionState.value)
        answer.complete(Unit)
        assertEquals(AccountOutcome.SignedOut, call.await())
        assertNull("the late pair is not brought back", store.read())
    }

    @Test
    fun `L4 - something unexpected inside a refresh reaches no caller and decides nothing`() = runTest {
        val api = FakeIdentityApi()
        api.malformedRefresh = true
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.minusSeconds(5)))
        val repo = repository(store, this, api)
        val answers = (1..3).map { async { repo.account() } }.awaitAll()
        assertTrue(answers.toString(), answers.all { it == AccountOutcome.Offline })
        assertEquals(1, api.calls.count { it.startsWith("refresh:") })
        assertTrue(repo.sessionState.value is SessionState.Authenticated)
        assertTrue(!store.cleared)
        // The coordinator is free again: the next call refreshes afresh.
        api.malformedRefresh = false
        assertTrue(repo.account() is AccountOutcome.Ok)
    }

    @Test
    fun `M1 - an email sign-in binds the session to a key made for its device id`() = runTest {
        val api = FakeIdentityApi()
        val keys = SoftwareDeviceKeys()
        val repo = repository(FakeSecureCredentialStore(), this, api, keys)
        repo.startEmailSignIn("a@b.co")
        val deviceId = api.calls.single().substringAfterLast(':')
        repo.verifyEmailCode("123456")
        assertEquals(keys.publicKey(deviceId), api.signInKeys.single())
        assertEquals(setOf(deviceId), keys.deviceIds())
    }

    @Test
    fun `M1 - a passkey sign-in binds the session too, and keys from earlier sessions are deleted`() = runTest {
        val api = FakeIdentityApi()
        val keys = SoftwareDeviceKeys()
        keys.publicKey("an-earlier-device") // left over from a session signed out without the app running
        val repo = repository(FakeSecureCredentialStore(), this, api, keys)
        repo.startPasskeySignIn()
        val deviceId = api.calls.single().substringAfterLast(':')
        repo.completePasskeySignIn("chal-a", "{}")
        assertEquals(keys.publicKey(deviceId), api.signInKeys.single())
        assertEquals(setOf(deviceId), keys.deviceIds())
    }

    @Test
    fun `M1 - every refresh is signed over its own token and device by the key`() = runTest {
        val api = FakeIdentityApi()
        val keys = SoftwareDeviceKeys()
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.minusSeconds(5)))
        val repo = repository(store, this, api, keys)
        assertTrue(repo.account() is AccountOutcome.Ok)
        val proof = api.proofs.single()!!
        assertEquals("a session from before device keys offers one, and the server binds it", keys.publicKey("dev_1"), proof.publicKey)
        val verifier = java.security.Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(java.security.KeyFactory.getInstance("EC").generatePublic(java.security.spec.X509EncodedKeySpec(java.util.Base64.getDecoder().decode(proof.publicKey))))
        verifier.update(com.cirava.contract.v1.RefreshProofs.message("dev_1", "refresh_1"))
        assertTrue(verifier.verify(java.util.Base64.getDecoder().decode(proof.signature)))
    }

    @Test
    fun `M1 - a key that cannot sign right now holds the refresh back instead of sending it unsigned`() = runTest {
        val api = FakeIdentityApi()
        val keys = SoftwareDeviceKeys()
        keys.publicKey("dev_1")
        keys.signingFails = true
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.minusSeconds(5)))
        val repo = repository(store, this, api, keys)
        assertEquals(AccountOutcome.Offline, repo.account())
        assertTrue("an unsigned refresh of a bound session would read as a copy", api.calls.none { it.startsWith("refresh:") })
        assertTrue(repo.sessionState.value is SessionState.Authenticated)
        keys.signingFails = false
        assertTrue(repo.account() is AccountOutcome.Ok)
        assertTrue(api.proofs.single() != null)
    }

    @Test
    fun `M1 - a device that cannot make keys refreshes unsigned, as before`() = runTest {
        val api = FakeIdentityApi()
        val store = FakeSecureCredentialStore(session(now.plusSeconds(3600), accessExpiresAt = now.minusSeconds(5)))
        val repo = repository(store, this, api, NoDeviceKeys)
        assertTrue(repo.account() is AccountOutcome.Ok)
        assertEquals(listOf<RefreshProof?>(null), api.proofs)
    }

    @Test
    fun `M1 - signing out, and a verdict from the server, delete the device key`() = runTest {
        val keys = SoftwareDeviceKeys()
        keys.publicKey("dev_1")
        repository(FakeSecureCredentialStore(session(now.plusSeconds(3600))), this, FakeIdentityApi(), keys).signOut()
        assertEquals(emptySet<String>(), keys.deviceIds())

        keys.publicKey("dev_1")
        val api = FakeIdentityApi()
        api.refuse = ApiResult.Refused(401, WireErrorCodes.UNAUTHORIZED, WireReasons.SESSION_REVOKED, "gone", null)
        val repo = repository(FakeSecureCredentialStore(session(now.plusSeconds(3600))), this, api, keys)
        assertEquals(AccountOutcome.SignedOut, repo.account())
        assertEquals(emptySet<String>(), keys.deviceIds())
    }
}

/** Device keys in memory, made the way the Keystore makes them (EC P-256), with a switch for a key that cannot sign. */
private class SoftwareDeviceKeys : DeviceKeyStore {
    private val keys = mutableMapOf<String, java.security.KeyPair>()
    var signingFails = false

    fun deviceIds(): Set<String> = keys.keys.toSet()

    private fun key(deviceId: String) = keys.getOrPut(deviceId) {
        java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    }

    override suspend fun publicKey(deviceId: String): String? = java.util.Base64.getEncoder().encodeToString(key(deviceId).public.encoded)

    override suspend fun prove(deviceId: String, refreshToken: String): RefreshProof? {
        val pair = key(deviceId)
        if (signingFails) throw IllegalStateException("keystore busy")
        val signature = java.security.Signature.getInstance("SHA256withECDSA").run {
            initSign(pair.private); update(com.cirava.contract.v1.RefreshProofs.message(deviceId, refreshToken)); sign()
        }
        return RefreshProof(java.util.Base64.getEncoder().encodeToString(pair.public.encoded), java.util.Base64.getEncoder().encodeToString(signature))
    }

    override suspend fun retainOnly(deviceId: String?) { keys.keys.retainAll { it == deviceId } }
}

/** In-memory store with switchable failure, so every repository branch is reachable. */
private class FakeSecureCredentialStore(
    initial: StoredSession? = null,
    private val failWith: Exception? = null,
    private val clearFailsWith: Exception? = null
) : SecureCredentialStore {
    private var value: StoredSession? = initial
    var cleared = false
        private set
    var reads = 0
        private set

    override suspend fun read(): StoredSession? {
        reads += 1
        failWith?.let { throw it }
        return value
    }

    /** When set, writes throw this and change nothing. */
    var writeFailsWith: Exception? = null

    override suspend fun write(stored: StoredSession) {
        writeFailsWith?.let { throw it }
        value = stored
    }

    override suspend fun clear() {
        clearFailsWith?.let { throw it }
        value = null
        cleared = true
    }
}

/** A scripted server: records every call, answers with fixed grants, and can refuse or vanish on demand. */
private class FakeIdentityApi : IdentityApi {
    val calls = mutableListOf<String>()
    var refuse: ApiResult.Refused? = null
    var refuseOnce: ApiResult.Refused? = null
    var unreachable = false
    /** The server's clock has nanos; the client must not care. */
    var fractional = false
    private val now: Instant get() = if (fractional) Instant.parse("2026-09-15T12:00:00.123456789Z") else Instant.parse("2026-09-15T12:00:00Z")

    /** When set, a refresh is recorded (the server rotated) and its answer waits for this. */
    var refreshAnswer: CompletableDeferred<Unit>? = null
    /** Refuses the next refresh with this. */
    var refuseRefresh: ApiResult.Refused? = null
    /** When set, the next account call is recorded and held on its way to the server until this completes. */
    var holdAccount: CompletableDeferred<Unit>? = null
    /** Calls made with this access token are refused as expired: the server has moved on. */
    var refuseToken: String? = null

    private fun <T> answer(call: String, value: () -> T): ApiResult<T> {
        calls += call
        if (unreachable) return ApiResult.Unreachable(java.io.IOException("no route"))
        refuseOnce?.let { refuseOnce = null; return it }
        refuse?.let { return it }
        refuseToken?.let { if (call.endsWith(":$it")) return ApiResult.Refused(401, WireErrorCodes.UNAUTHORIZED, WireReasons.SESSION_EXPIRED, "expired", null) }
        return ApiResult.Ok(value())
    }

    private fun grant(deviceId: String, method: String) = SessionGrant("sess_new", "acct_9", deviceId, method, "access_new", now.plusSeconds(900), "refresh_new", now.plusSeconds(30L * 86_400), now)

    override suspend fun startEmail(email: String, device: DeviceDescriptor) = answer("start:$email:${device.deviceId}") { EmailCodeStartResponse("chal-1", now.plusSeconds(600), 6) }
    /** The device key each sign-in sent, in order (null for none). */
    val signInKeys = mutableListOf<String?>()
    /** The proof each refresh carried, in order. */
    val proofs = mutableListOf<RefreshProof?>()
    /** Refreshes get no answer while set; other calls are unaffected. */
    var refreshUnreachable = false
    /** Refreshes answer with a grant the app cannot accept (it expires as it is issued). */
    var malformedRefresh = false

    override suspend fun verifyEmail(challengeId: String, code: String, device: DeviceDescriptor, deviceKey: String?): ApiResult<SignInResponse> {
        signInKeys += deviceKey
        return answer("verify:$challengeId:$code:${device.deviceId}") { SignInResponse(grant(device.deviceId, "EmailCode"), true) }
    }
    override suspend fun refresh(refreshToken: Secret, deviceId: String, proof: RefreshProof?): ApiResult<RefreshResponse> {
        refuseRefresh?.let { refuseRefresh = null; calls += "refresh:${refreshToken.expose()}:$deviceId"; return it }
        if (refreshUnreachable) { calls += "refresh:${refreshToken.expose()}:$deviceId"; return ApiResult.Unreachable(java.io.IOException("no route")) }
        proofs += proof
        val result = answer("refresh:${refreshToken.expose()}:$deviceId") {
            if (malformedRefresh) RefreshResponse(grant(deviceId, "Passkey").copy(refreshExpiresAt = now)) else RefreshResponse(grant(deviceId, "Passkey"))
        }
        refreshAnswer?.await()
        return result
    }
    override suspend fun logout(accessToken: Secret) = answer("logout:${accessToken.expose()}") { }
    override suspend fun account(accessToken: Secret): ApiResult<AccountResponse> {
        val held = holdAccount ?: return answer("account:${accessToken.expose()}") { AccountResponse("acct_1", "a@b.co", "Active", now, null, emptyList()) }
        holdAccount = null
        calls += "account:${accessToken.expose()}"
        held.await()
        // The held call reaches the server only now, after the rotation: the server no longer knows the token.
        return if (accessToken.expose() == refuseToken) ApiResult.Refused(401, WireErrorCodes.UNAUTHORIZED, null, "unknown token", null)
        else ApiResult.Ok(AccountResponse("acct_1", "a@b.co", "Active", now, null, emptyList()))
    }
    override suspend fun sessions(accessToken: Secret) = answer("sessions:${accessToken.expose()}") { SessionsResponse(listOf(SessionSummary("sess_1", "dev_1", "Test phone", "android", "Passkey", now, now, true))) }
    override suspend fun revokeSession(accessToken: Secret, sessionId: String) = answer("revoke:$sessionId:${accessToken.expose()}") { }
    override suspend fun revokeAllSessions(accessToken: Secret, keepCurrent: Boolean) = answer("revokeAll:${accessToken.expose()}") { RevokeAllResponse(1) }
    override suspend fun deleteAccount(accessToken: Secret) = answer("delete:${accessToken.expose()}") { DeleteAccountResponse(now.plusSeconds(7L * 86_400)) }
    override suspend fun audit(accessToken: Secret) = answer("audit:${accessToken.expose()}") { AuditResponse(emptyList()) }
    override suspend fun passkeyRegistrationOptions(accessToken: Secret) = answer("regOptions:${accessToken.expose()}") { PasskeyRegistrationOptionsResponse("chal-r", "{}") }
    override suspend fun registerPasskey(accessToken: Secret, challengeId: String, credentialJson: String, name: String) = answer("register:${accessToken.expose()}") { PasskeyRegistrationResponse(PasskeySummary("cred", name, now, null, false)) }
    override suspend fun passkeyAuthenticationOptions(device: DeviceDescriptor) = answer("authOptions:${device.deviceId}") { PasskeyAuthenticationOptionsResponse("chal-a", "{}") }
    override suspend fun authenticatePasskey(challengeId: String, credentialJson: String, device: DeviceDescriptor, deviceKey: String?): ApiResult<SignInResponse> {
        signInKeys += deviceKey
        return answer("authenticate:$challengeId:${device.deviceId}") { SignInResponse(grant(device.deviceId, "Passkey"), false) }
    }
    override suspend fun renamePasskey(accessToken: Secret, credentialId: String, name: String) = answer("rename:$credentialId") { }
    override suspend fun removePasskey(accessToken: Secret, credentialId: String) = answer("remove:$credentialId") { }

    override suspend fun removeAllPasskeys(accessToken: Secret) = answer("removeAll") {
        com.cirava.contract.v1.PasskeyRevokeAllResponse(listOf("k1", "k2"))
    }

    /** The misconfigured shape this project actually ran with, so a test can assert what the app says about it. */
    var configuration = com.cirava.contract.v1.PasskeyConfigurationResponse(
        rpId = "localhost", rpName = "Cirava", rpIsUsable = false,
        webOrigins = emptyList(), androidOriginCount = 0, androidPackage = "com.cirava.app",
        certificateFingerprints = emptyList(), assetLinksPublished = false,
        problems = listOf(
            com.cirava.contract.v1.PasskeyConfigurationProblems.RP_ID_NOT_A_PUBLIC_HOST,
            com.cirava.contract.v1.PasskeyConfigurationProblems.NO_ANDROID_ORIGIN,
            com.cirava.contract.v1.PasskeyConfigurationProblems.NO_CERTIFICATE_FINGERPRINT
        )
    )

    override suspend fun passkeyConfiguration() = answer("configuration") { configuration }
}
