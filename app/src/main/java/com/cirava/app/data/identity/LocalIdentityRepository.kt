package com.cirava.app.data.identity

import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionPolicy
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import kotlinx.coroutines.CancellationException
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

    /**
     * Local sign-out cannot fail: the state is dropped first, then the credential is
     * wiped. A store that throws while clearing (a wedged keystore daemon) does not keep
     * the person signed in; the file is deleted before the key is touched, so nothing
     * readable survives, and the state is re-evaluated from the store on the next launch.
     */
    override suspend fun signOut() = mutex.withLock {
        loaded = true
        state.value = SessionState.Unauthenticated
        try {
            store.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Signed out regardless; the credential file is deleted before any keystore call.
        }
    }

    private fun ensureLoaded() {
        if (!loaded) scope.launch { awaitSessionState() }
    }

    /**
     * Fail closed on *anything*: a typed store failure, or an untyped one the platform
     * produced that the store did not anticipate. A session that cannot be read is not a
     * session; it is never a crash at launch.
     */
    private suspend fun evaluateStore(): SessionState {
        val stored = try {
            store.read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Only a store that answered and could not be trusted is wiped; a cancelled read is rethrown above.
            runCatching { store.clear() }
            return SessionState.Unauthenticated
        }
        return SessionPolicy.evaluate(stored?.session, clock.instant())
    }
}
