package com.cirava.app.testing

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.PasskeyCeremonyStart
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.time.Instant

/**
 * Test-only identity that reports a chosen standing. Exists so circle screens can be
 * exercised on hardware with a real subject while sign-in itself still requires a
 * backend. Not a fake login: nothing here can be reached from the app.
 */
class TestIdentity(initial: SessionState) : IdentityRepository {
    private val state = MutableStateFlow(initial)
    override val sessionState: StateFlow<SessionState> = state
    override suspend fun awaitSessionState(): SessionState = state.value
    override suspend fun startEmailSignIn(email: String): AuthAttemptState = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
    override suspend fun verifyEmailCode(code: String): AuthAttemptState = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
    override suspend fun cancelSignIn() = Unit
    override suspend fun startPasskeySignIn(): PasskeyCeremonyStart = PasskeyCeremonyStart.NotStarted(AuthAttemptState.Unavailable(UnavailableReason.NoBackend))
    override suspend fun completePasskeySignIn(challengeId: String, credentialJson: String): AuthAttemptState = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)

    override suspend fun signOut() {
        state.value = SessionState.Unauthenticated
    }

    companion object {
        fun authenticated(account: AccountId, now: Instant): TestIdentity = TestIdentity(
            SessionState.Authenticated(
                Session(
                    accountId = account,
                    deviceId = DeviceId("dev_test"),
                    method = AuthenticationMethod.Passkey,
                    issuedAt = now,
                    expiresAt = now.plusSeconds(3600)
                )
            )
        )
    }
}
