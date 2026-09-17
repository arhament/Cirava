package com.cirava.app.data.identity

import com.cirava.app.core.security.Secret
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

@OptIn(ExperimentalCoroutinesApi::class)
class LocalIdentityRepositoryTest {

    private val now = Instant.parse("2026-09-15T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    private fun session(expiresAt: Instant) = StoredSession(
        session = Session(
            accountId = AccountId("acct_1"),
            deviceId = DeviceId("dev_1"),
            method = AuthenticationMethod.Passkey,
            issuedAt = now.minusSeconds(3600),
            expiresAt = expiresAt
        ),
        credential = Secret("tok_test")
    )

    private fun repository(store: FakeSecureCredentialStore, scope: TestScope) =
        LocalIdentityRepository(store = store, clock = clock, scope = scope)

    @Test
    fun `empty store yields Unauthenticated`() = runTest {
        val repo = repository(FakeSecureCredentialStore(), this)
        assertEquals(SessionState.Unauthenticated, repo.awaitSessionState())
    }

    @Test
    fun `live stored session yields Authenticated`() = runTest {
        val stored = session(expiresAt = now.plusSeconds(3600))
        val repo = repository(FakeSecureCredentialStore(stored), this)
        assertEquals(SessionState.Authenticated(stored.session), repo.awaitSessionState())
    }

    @Test
    fun `expired stored session yields Expired and keeps the record`() = runTest {
        val stored = session(expiresAt = now.minusSeconds(1))
        val store = FakeSecureCredentialStore(stored)
        val repo = repository(store, this)
        assertEquals(SessionState.Expired(stored.session), repo.awaitSessionState())
        // Expiry is not corruption: the record stays so the UI can explain what expired.
        assertEquals(stored, store.read())
    }

    @Test
    fun `corrupt store fails closed - Unauthenticated and wiped`() = runTest {
        val store = FakeSecureCredentialStore(failWith = CredentialStoreException.Corrupt())
        val repo = repository(store, this)
        assertEquals(SessionState.Unauthenticated, repo.awaitSessionState())
        assertTrue("store must be cleared after a corrupt read", store.cleared)
    }

    @Test
    fun `unavailable key fails closed - Unauthenticated and wiped`() = runTest {
        val store = FakeSecureCredentialStore(failWith = CredentialStoreException.KeyUnavailable())
        val repo = repository(store, this)
        assertEquals(SessionState.Unauthenticated, repo.awaitSessionState())
        assertTrue(store.cleared)
    }

    @Test
    fun `signOut wipes the store and becomes Unauthenticated`() = runTest {
        val store = FakeSecureCredentialStore(session(expiresAt = now.plusSeconds(3600)))
        val repo = repository(store, this)
        assertTrue(repo.awaitSessionState() is SessionState.Authenticated)

        repo.signOut()

        assertEquals(SessionState.Unauthenticated, repo.sessionState.value)
        assertTrue(store.cleared)
        assertNull(store.read())
    }

    @Test
    fun `an untyped platform failure while reading fails closed - Unauthenticated, wiped, never a crash`() = runTest {
        // Vendor keystores throw more than the SDK names (IllegalBlockSizeException over a bad key blob, ProviderException).
        val store = FakeSecureCredentialStore(session(expiresAt = now.plusSeconds(3600)), failWith = IllegalStateException("Invalid key blob"))
        val repo = repository(store, this)
        assertEquals(SessionState.Unauthenticated, repo.awaitSessionState())
        assertTrue(store.cleared)
    }

    @Test
    fun `signOut succeeds even when the store cannot be cleared`() = runTest {
        val store = FakeSecureCredentialStore(session(expiresAt = now.plusSeconds(3600)), clearFailsWith = IllegalStateException("keystore wedged"))
        val repo = repository(store, this)
        assertTrue(repo.awaitSessionState() is SessionState.Authenticated)
        repo.signOut()
        assertEquals(SessionState.Unauthenticated, repo.sessionState.value)
        assertEquals(SessionState.Unauthenticated, repo.awaitSessionState())
    }

    @Test
    fun `signOut works even when nothing was loaded yet`() = runTest {
        // Offline sign-out from a cold start must not depend on a successful read.
        val store = FakeSecureCredentialStore(failWith = CredentialStoreException.Corrupt())
        val repo = repository(store, this)
        repo.signOut()
        assertEquals(SessionState.Unauthenticated, repo.sessionState.value)
    }

    @Test
    fun `beginSignIn reports NoBackend rather than pretending`() = runTest {
        val repo = repository(FakeSecureCredentialStore(), this)
        AuthenticationMethod.entries.forEach { method ->
            assertEquals(
                AuthAttemptState.Unavailable(UnavailableReason.NoBackend),
                repo.beginSignIn(method)
            )
        }
    }

    @Test
    fun `awaitSessionState evaluates the store exactly once`() = runTest {
        val store = FakeSecureCredentialStore(session(expiresAt = now.plusSeconds(3600)))
        val repo = repository(store, this)
        repo.awaitSessionState()
        repo.awaitSessionState()
        repo.sessionState
        assertEquals(1, store.reads)
    }

    @Test
    fun `sessionState accessed cold triggers a background load`() = runTest(StandardTestDispatcher()) {
        val stored = session(expiresAt = now.plusSeconds(3600))
        val repo = repository(FakeSecureCredentialStore(stored), this)
        val flow = repo.sessionState
        // Provisional default until the launched load lands.
        assertEquals(SessionState.Unauthenticated, flow.value)
        testScheduler.advanceUntilIdle()
        assertEquals(SessionState.Authenticated(stored.session), flow.value)
    }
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

    override suspend fun write(stored: StoredSession) {
        value = stored
    }

    override suspend fun clear() {
        clearFailsWith?.let { throw it }
        value = null
        cleared = true
    }
}
