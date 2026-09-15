package com.cirava.app.data.identity

import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionPolicy
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The identity repository for a client that has no backend yet.
 *
 * Everything local is real: the session is read from the secure store, evaluated
 * against the clock, and can be signed out. Everything that needs a server reports
 * [AuthAttemptState.Unavailable] rather than simulating a result.
 *
 * Fail closed: if the store cannot be trusted — tampered bytes, an invalidated key —
 * the credential is wiped and the state is [SessionState.Unauthenticated]. A session
 * that cannot be verified is not a session.
 */
@Singleton
class LocalIdentityRepository @Inject constructor(
    private val store: SecureCredentialStore,
    private val clock: Clock,
    private val scope: CoroutineScope
) : IdentityRepository {

    private val mutex = Mutex()
    private val state = MutableStateFlow<SessionState>(SessionState.Unauthenticated)
    private var loaded = false

    override val sessionState: StateFlow<SessionState>
        get() {
            ensureLoaded()
            return state.asStateFlow()
        }

    override suspend fun awaitSessionState(): SessionState = mutex.withLock {
        if (!loaded) {
            state.value = evaluateStore()
            loaded = true
        }
        state.value
    }

    override suspend fun beginSignIn(method: AuthenticationMethod): AuthAttemptState =
        AuthAttemptState.Unavailable(UnavailableReason.NoBackend)

    override suspend fun signOut() = mutex.withLock {
        store.clear()
        loaded = true
        state.value = SessionState.Unauthenticated
    }

    private fun ensureLoaded() {
        if (!loaded) scope.launch { awaitSessionState() }
    }

    private suspend fun evaluateStore(): SessionState {
        val stored = try {
            store.read()
        } catch (e: CredentialStoreException) {
            store.clear()
            return SessionState.Unauthenticated
        }
        return SessionPolicy.evaluate(stored?.session, clock.instant())
    }
}
