package com.cirava.app.domain.identity

import kotlinx.coroutines.flow.StateFlow
import java.time.Instant

/**
 * The app's entire view of "who am I, and am I signed in". UI and use cases depend on
 * this and nothing below it.
 *
 * Implementation boundary: the implementation owns the secure store, session
 * evaluation and the one refresh path. Everything that needs a server goes through
 * the identity contract (docs/adr/0033); without a configured backend every attempt
 * answers [AuthAttemptState.Unavailable] — it never pretends. The server
 * independently enforces authorization on every request regardless of what this
 * repository reports.
 */
interface IdentityRepository {

    /** Current standing. Evaluated from the secure store on first access. */
    val sessionState: StateFlow<SessionState>

    /**
     * Suspends until the persisted session has been evaluated, then returns the
     * standing. The launch gate uses this so it never renders a provisional answer
     * and then corrects itself — a welcome screen that flashes before the app is a
     * small thing that reads as "it wasn't sure who I was".
     */
    suspend fun awaitSessionState(): SessionState

    /**
     * Asks the server to send a code to [email]. Success is [AuthAttemptState.AwaitingCode];
     * the same answer whether or not the address is known to Cirava.
     */
    suspend fun startEmailSignIn(email: String): AuthAttemptState

    /** Proves the code for the attempt started by [startEmailSignIn]; success moves [sessionState] to Authenticated. */
    suspend fun verifyEmailCode(code: String): AuthAttemptState

    /** Abandons an in-flight attempt without telling the server anything. */
    suspend fun cancelSignIn()

    /** Asks the server for a passkey sign-in ceremony; the caller runs it on the device and completes with [completePasskeySignIn]. */
    suspend fun startPasskeySignIn(): PasskeyCeremonyStart

    suspend fun completePasskeySignIn(challengeId: String, credentialJson: String): AuthAttemptState

    /**
     * Ends the local session: credential material is wiped and [sessionState] becomes
     * [SessionState.Unauthenticated]. The server is told best-effort first; local
     * sign-out must succeed even offline.
     */
    suspend fun signOut()
}

/** A WebAuthn ceremony the device must run: the server's challenge id and the options document Credential Manager consumes. */
data class PasskeyCeremony(val challengeId: String, val optionsJson: String)

sealed interface PasskeyCeremonyStart {
    data class Ready(val ceremony: PasskeyCeremony) : PasskeyCeremonyStart
    data class NotStarted(val state: AuthAttemptState) : PasskeyCeremonyStart
}

/**
 * What a signed-in person can see and change about their own account: their devices,
 * their passkeys, their security history, and the way out. Every call is scoped by
 * the server to the session's account; nothing here takes an account id.
 */
interface AccountRepository {
    suspend fun account(): AccountOutcome<AccountSummary>
    suspend fun sessions(): AccountOutcome<List<DeviceSession>>
    suspend fun revokeSession(sessionId: String): AccountOutcome<Unit>
    suspend fun revokeOtherSessions(): AccountOutcome<Int>
    suspend fun securityHistory(): AccountOutcome<List<SecurityEvent>>
    suspend fun requestDeletion(): AccountOutcome<Instant>
    suspend fun startPasskeyRegistration(): AccountOutcome<PasskeyCeremony>
    suspend fun completePasskeyRegistration(challengeId: String, credentialJson: String, name: String): AccountOutcome<RegisteredPasskey>
    suspend fun renamePasskey(credentialId: String, name: String): AccountOutcome<Unit>
    suspend fun removePasskey(credentialId: String): AccountOutcome<Unit>

    /**
     * Every passkey on the account, in one act. Answers with the ids that were removed, because the
     * caller has to tell the credential provider they no longer exist and cannot ask afterwards
     * (docs/adr/0046).
     */
    suspend fun removeAllPasskeys(): AccountOutcome<List<String>>

    /** What the relying party is configured as, so this build can say why a ceremony will fail. */
    suspend fun passkeyConfiguration(): AccountOutcome<com.cirava.contract.v1.PasskeyConfigurationResponse>
}

sealed interface AccountOutcome<out T> {
    data class Ok<T>(val value: T) : AccountOutcome<T>
    /** No route to the service; nothing changed. */
    data object Offline : AccountOutcome<Nothing>
    /** The session is no longer valid; [IdentityRepository.sessionState] already says why. */
    data object SignedOut : AccountOutcome<Nothing>
    data class Failed(val message: String) : AccountOutcome<Nothing>
}

data class AccountSummary(
    val accountId: AccountId,
    val email: String,
    val state: String,
    val createdAt: Instant,
    val deletionScheduledFor: Instant?,
    val passkeys: List<RegisteredPasskey>
)

data class RegisteredPasskey(val credentialId: String, val name: String, val createdAt: Instant, val lastUsedAt: Instant?, val backedUp: Boolean)

data class DeviceSession(
    val sessionId: String,
    val deviceId: DeviceId,
    val deviceName: String,
    val platform: String,
    val method: AuthenticationMethod?,
    val createdAt: Instant,
    val lastSeenAt: Instant,
    val current: Boolean
)

data class SecurityEvent(val kind: String, val at: Instant, val deviceName: String?, val method: AuthenticationMethod?)
