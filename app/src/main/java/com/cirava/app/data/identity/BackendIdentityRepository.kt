package com.cirava.app.data.identity

import com.cirava.app.core.security.Secret
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.identity.AccountRepository
import com.cirava.app.domain.identity.AccountSummary
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthFailure
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.DeviceSession
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.PasskeyCeremony
import com.cirava.app.domain.identity.PasskeyCeremonyStart
import com.cirava.app.domain.identity.RegisteredPasskey
import com.cirava.app.domain.identity.SecurityEvent
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.identity.SessionPolicy
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import com.cirava.contract.v1.DeviceDescriptor
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.WireErrorCodes
import com.cirava.contract.v1.WireReasons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The identity repository over the Cirava backend (docs/adr/0033).
 *
 * Everything local is as before: the session is read from the secure store, evaluated
 * against the clock, and can be signed out offline; a store that cannot be trusted is
 * wiped (fail closed). What is new is the server: email-code and passkey sign-in,
 * and **one refresh path** — every authenticated call goes through [withAccess], which
 * refreshes the access token once for every concurrent caller, and finishes and
 * stores that refresh even if they stop waiting (an abandoned rotation would leave
 * the old token to be presented again and read as a copy — see
 * docs/security/2026-12-refresh-reuse-signout.md). A server verdict about the session (revoked, expired, locked, deletion) is
 * applied here and only here; a network failure is never mistaken for one.
 *
 * Without a configured backend ([api] absent) every attempt answers
 * [AuthAttemptState.Unavailable] — the honest pre-backend behaviour, unchanged.
 */
@Singleton
class BackendIdentityRepository @Inject constructor(
    private val store: SecureCredentialStore,
    private val clock: Clock,
    private val scope: CoroutineScope,
    api: Optional<IdentityApi>,
    private val devices: DeviceDescriptorProvider,
    /** Binds each session to this install (audit M1). Defaults to none for the device tests that build the repository by hand. */
    private val deviceKeys: DeviceKeyStore = NoDeviceKeys
) : IdentityRepository, AccountRepository, SessionAccess {

    private val api: IdentityApi? = api.orElse(null)
    private val mutex = Mutex()
    private val refreshMutex = Mutex()
    private val state = MutableStateFlow<SessionState>(SessionState.Unauthenticated)
    private var loaded = false
    private var current: StoredSession? = null

    /** The email attempt in flight: the address, the server's challenge and the device id this attempt will bind. */
    private class EmailAttempt(val email: String, val challengeId: String, val device: DeviceDescriptor, val expiresAt: Instant)
    private var emailAttempt: EmailAttempt? = null
    private var passkeyDevice: DeviceDescriptor? = null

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

    // ---- sign-in -----------------------------------------------------------------------------------------------

    override suspend fun startEmailSignIn(email: String): AuthAttemptState {
        val api = api ?: return AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        val trimmed = email.trim()
        if (trimmed.isEmpty() || !trimmed.contains('@')) return AuthAttemptState.Failed(AuthFailure.InvalidEmail)
        val device = devices.describe(newDeviceId())
        return when (val r = api.startEmail(trimmed, device)) {
            is ApiResult.Ok -> {
                mutex.withLock { emailAttempt = EmailAttempt(trimmed, r.value.challengeId, device, r.value.expiresAt) }
                AuthAttemptState.AwaitingCode(trimmed, r.value.expiresAt)
            }
            is ApiResult.Refused -> when (r.code) {
                WireErrorCodes.VALIDATION_FAILED -> AuthAttemptState.Failed(AuthFailure.InvalidEmail)
                WireErrorCodes.RATE_LIMITED -> AuthAttemptState.Failed(AuthFailure.RateLimited)
                WireErrorCodes.UNAVAILABLE -> AuthAttemptState.Unavailable(UnavailableReason.ServiceUnavailable)
                else -> AuthAttemptState.Failed(AuthFailure.Unexpected)
            }
            is ApiResult.Unreachable -> AuthAttemptState.Failed(AuthFailure.NetworkUnavailable)
        }
    }

    override suspend fun verifyEmailCode(code: String): AuthAttemptState {
        val api = api ?: return AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        val attempt = mutex.withLock { emailAttempt } ?: return AuthAttemptState.Failed(AuthFailure.ExpiredCode)
        val digits = code.filter { it.isDigit() }
        if (digits.length != 6) return AuthAttemptState.Failed(AuthFailure.InvalidCode)
        return when (val r = api.verifyEmail(attempt.challengeId, digits, attempt.device, deviceKey(attempt.device.deviceId))) {
            is ApiResult.Ok -> {
                install(r.value.session)
                mutex.withLock { emailAttempt = null }
                AuthAttemptState.Idle
            }
            is ApiResult.Refused -> when (r.reason) {
                WireReasons.CODE_INVALID -> AuthAttemptState.Failed(AuthFailure.InvalidCode)
                WireReasons.CODE_EXPIRED, WireReasons.CHALLENGE_EXHAUSTED -> {
                    mutex.withLock { emailAttempt = null }
                    AuthAttemptState.Failed(AuthFailure.ExpiredCode)
                }
                WireReasons.ACCOUNT_LOCKED -> {
                    mutex.withLock { emailAttempt = null; state.value = SessionState.Locked }
                    AuthAttemptState.Failed(AuthFailure.AccountLocked)
                }
                else -> if (r.code == WireErrorCodes.RATE_LIMITED) AuthAttemptState.Failed(AuthFailure.RateLimited) else AuthAttemptState.Failed(AuthFailure.Unexpected)
            }
            is ApiResult.Unreachable -> AuthAttemptState.Failed(AuthFailure.NetworkUnavailable)
        }
    }

    override suspend fun cancelSignIn() = mutex.withLock { emailAttempt = null; passkeyDevice = null }

    override suspend fun startPasskeySignIn(): PasskeyCeremonyStart {
        val api = api ?: return PasskeyCeremonyStart.NotStarted(AuthAttemptState.Unavailable(UnavailableReason.NoBackend))
        val device = devices.describe(newDeviceId())
        return when (val r = api.passkeyAuthenticationOptions(device)) {
            is ApiResult.Ok -> {
                mutex.withLock { passkeyDevice = device }
                PasskeyCeremonyStart.Ready(PasskeyCeremony(r.value.challengeId, r.value.optionsJson))
            }
            is ApiResult.Refused -> PasskeyCeremonyStart.NotStarted(
                if (r.code == WireErrorCodes.RATE_LIMITED) AuthAttemptState.Failed(AuthFailure.RateLimited)
                else if (r.code == WireErrorCodes.UNAVAILABLE) AuthAttemptState.Unavailable(UnavailableReason.ServiceUnavailable)
                else AuthAttemptState.Failed(AuthFailure.Unexpected)
            )
            is ApiResult.Unreachable -> PasskeyCeremonyStart.NotStarted(AuthAttemptState.Failed(AuthFailure.NetworkUnavailable))
        }
    }

    override suspend fun completePasskeySignIn(challengeId: String, credentialJson: String): AuthAttemptState {
        val api = api ?: return AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        val device = mutex.withLock { passkeyDevice } ?: return AuthAttemptState.Failed(AuthFailure.Unexpected)
        return when (val r = api.authenticatePasskey(challengeId, credentialJson, device, deviceKey(device.deviceId))) {
            is ApiResult.Ok -> {
                install(r.value.session)
                mutex.withLock { passkeyDevice = null }
                AuthAttemptState.Idle
            }
            is ApiResult.Refused -> when (r.reason) {
                // The device offered a credential this server does not hold: never registered, or
                // removed since. Distinct from "this phone had none to offer", which the ceremony
                // itself reports, because the next step differs (docs/adr/0046).
                WireReasons.PASSKEY_UNKNOWN -> AuthAttemptState.Failed(AuthFailure.PasskeyRevoked)
                WireReasons.PASSKEY_CHALLENGE_EXPIRED -> AuthAttemptState.Failed(AuthFailure.PasskeyChallengeExpired)
                WireReasons.PASSKEY_INVALID -> AuthAttemptState.Failed(AuthFailure.PasskeyRejected)
                WireReasons.ACCOUNT_LOCKED -> { mutex.withLock { state.value = SessionState.Locked }; AuthAttemptState.Failed(AuthFailure.AccountLocked) }
                else -> AuthAttemptState.Failed(if (r.code == WireErrorCodes.RATE_LIMITED) AuthFailure.RateLimited else AuthFailure.Unexpected)
            }
            is ApiResult.Unreachable -> AuthAttemptState.Failed(AuthFailure.NetworkUnavailable)
        }
    }

    /** The public key to bind the new session to; none if this device cannot make one (the session is then unbound, as before). */
    private suspend fun deviceKey(deviceId: String): String? =
        try { deviceKeys.publicKey(deviceId) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    /** Persists a grant and flips the state. The store is written before the state so a crash cannot leave a signed-in UI with nothing behind it. */
    private suspend fun install(grant: SessionGrant) {
        val stored = grant.toStored()
        mutex.withLock {
            store.write(stored)
            current = stored
            loaded = true
            state.value = SessionState.Authenticated(stored.session)
        }
        // Keys made for earlier sessions, or for sign-in attempts that never finished, sign nothing any more.
        forgetKeys(keep = stored.session.deviceId.value)
    }

    private suspend fun forgetKeys(keep: String?) {
        try { deviceKeys.retainOnly(keep) } catch (e: CancellationException) { throw e } catch (_: Exception) { }
    }

    /**
     * Local sign-out cannot fail: the server is told best-effort, then the state is
     * dropped, then the credential is wiped. A store that throws while clearing does
     * not keep the person signed in.
     *
     * The server is told with the newest token (audit L3): a refresh in flight is waited for first, briefly, and a
     * logout refused because the token it carried was just replaced is retried once with the replacement. Otherwise
     * the server session — its push token and last shared location — would outlive the sign-out.
     */
    override suspend fun signOut() {
        val api = api
        if (api != null) {
            try {
                withTimeoutOrNull(SIGN_OUT_WAIT.toMillis()) { tellServer(api) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        mutex.withLock {
            loaded = true
            current = null
            emailAttempt = null
            state.value = SessionState.Unauthenticated
            try {
                store.clear()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Signed out regardless; the credential file is deleted before any keystore call.
            }
        }
        forgetKeys(keep = null)
    }

    private suspend fun tellServer(api: IdentityApi) {
        refreshMutex.withLock { inFlight }?.let { pending -> withTimeoutOrNull(REFRESH_WAIT.toMillis()) { runCatching { pending.await() } } }
        // Loaded first: a sign-out right after launch, before anything read the store, must still reach the server.
        val access = mutex.withLock { if (!loaded) { state.value = evaluateStore(); loaded = true }; current?.accessToken } ?: return
        val r = api.logout(access)
        if (r is ApiResult.Refused && r.status == 401 && (r.reason == null || r.reason == WireReasons.SESSION_EXPIRED)) {
            val retry = access(force = true, used = access)
            if (retry is Access.Token) api.logout(retry.token)
        }
    }

    // ---- the one refresh path ----------------------------------------------------------------------------------

    /**
     * Runs [call] with a live access token, refreshing first when the token is about to
     * expire. A 401 that says the token expired, or names no reason (a token the server no
     * longer knows: replaced by a refresh this caller did not see), goes back through the
     * coordinator once — which uses a newer token if there is one and refreshes only if
     * not — so the refresh's answer is the verdict. Every other 401 is a verdict about the
     * session and is applied to [sessionState].
     */
    override suspend fun <T> withAccess(call: suspend (Secret) -> ApiResult<T>): AccountOutcome<T> {
        if (api == null) return AccountOutcome.Failed("Cirava's account service isn't configured on this build.")
        var token = when (val a = access(force = false, used = null)) {
            is Access.Token -> a.token
            Access.Offline -> return AccountOutcome.Offline
            Access.SignedOut -> return AccountOutcome.SignedOut
        }
        var result = call(token)
        if (result is ApiResult.Refused && result.status == 401 && (result.reason == WireReasons.SESSION_EXPIRED || result.reason == null)) {
            token = when (val a = access(force = true, used = token)) {
                is Access.Token -> a.token
                Access.Offline -> return AccountOutcome.Offline
                Access.SignedOut -> return AccountOutcome.SignedOut
            }
            result = call(token)
        }
        return when (result) {
            is ApiResult.Ok -> AccountOutcome.Ok(result.value)
            is ApiResult.Unreachable -> AccountOutcome.Offline
            is ApiResult.Refused -> if (result.status == 401) { applyVerdict(result.reason); AccountOutcome.SignedOut } else AccountOutcome.Failed(result.message)
        }
    }

    private sealed interface Access {
        class Token(val token: Secret) : Access
        /** No usable token now, the session kept: a refresh got no answer and the one held has expired. */
        data object Offline : Access
        data object SignedOut : Access
    }

    /** The refresh in flight, shared by every caller that needs one while it runs. Guarded by [refreshMutex]. */
    private var inFlight: Deferred<Access>? = null

    /**
     * A token to use: the held one while it is fresh, or, when [force]d or stale, the result of the single
     * refresh in flight (docs/security/2026-12-refresh-reuse-signout.md). [used] is the token a call was just
     * refused with: if it has already been replaced, the replacement is returned and nothing is refreshed.
     *
     * The refresh runs in the application [scope], not in the caller: once the request is sent the server may
     * already have rotated, so a caller that stops waiting (a push's time budget, a stopped worker, a screen
     * left) must not abandon the answer — the old token would then be presented again later, and read by the
     * server as a copy.
     */
    private suspend fun access(force: Boolean, used: Secret?): Access {
        val pending = refreshMutex.withLock {
            val stored = mutex.withLock { if (!loaded) { state.value = evaluateStore(); loaded = true }; current } ?: return Access.SignedOut
            if (used != null && stored.accessToken !== used) return Access.Token(stored.accessToken)
            if (!force && stored.accessExpiresAt.isAfter(clock.instant().plus(REFRESH_AHEAD))) return Access.Token(stored.accessToken)
            inFlight ?: scope.async { exchange(stored) }.also { inFlight = it }
        }
        val result = pending.await()
        // A forced refresh that hands back the very token the server just refused decided nothing (audit M4): no
        // answer, a 409, 429 or 5xx. Sending it again would earn a second 401, read as a verdict, and sign the
        // phone out on the phone while the server still holds the session. Offline is what is true.
        return if (used != null && result is Access.Token && result.token === used) Access.Offline else result
    }

    /** One refresh of [stored], start to finish: the new pair is persisted before anyone is given it. */
    private suspend fun exchange(stored: StoredSession): Access = try {
        decide(stored)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Something unexpected (audit L4): no caller is given an exception, and nothing is decided about the session.
        Access.Offline
    } finally {
        withContext(NonCancellable) { refreshMutex.withLock { inFlight = null } }
    }

    private suspend fun decide(stored: StoredSession): Access {
        val api = api ?: return Access.Token(stored.accessToken)
        val deviceId = stored.session.deviceId.value
        // Signed by this install's key (audit M1). A key that exists but cannot sign now is a passing failure: the
        // refresh is not sent at all, because unsigned it would read as a copy and end a session bound to that key.
        val proof = try {
            deviceKeys.prove(deviceId, stored.refreshToken.expose())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return stillLive(stored)
        }
        val r = try {
            api.refresh(stored.refreshToken, deviceId, proof)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ApiResult.Unreachable(e)
        }
        return when (r) {
            is ApiResult.Ok -> adopt(stored, r.value.session.toStored())
            // No answer: the server may or may not have rotated. Keep the token sent; the server accepts it again
            // until the pair it may have issued is used. Never send an access token that is already dead.
            is ApiResult.Unreachable -> stillLive(stored)
            is ApiResult.Refused -> when {
                r.status == 401 || r.status == 403 -> {
                    if (mutex.withLock { current === stored }) applyVerdict(r.reason)
                    Access.SignedOut
                }
                // 409 (replaced a moment ago by a newer pair), 429, 5xx: nothing was decided about the session.
                else -> mutex.withLock { current }?.takeIf { it !== stored }?.let { Access.Token(it.accessToken) } ?: stillLive(stored)
            }
        }
    }

    /**
     * Stores [next] and makes it current — in that order, so a token is never used that a restart would not find.
     * A pair that cannot be stored is not used: the old token stays, and the server accepts it again because the
     * new pair was never used. A refresh that finishes after a sign-out, a verdict or a new sign-in is dropped.
     */
    private suspend fun adopt(stored: StoredSession, next: StoredSession): Access = mutex.withLock {
        if (current !== stored) return@withLock current?.let { Access.Token(it.accessToken) } ?: Access.SignedOut
        try {
            store.write(next)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withLock Access.Offline
        }
        current = next
        state.value = SessionState.Authenticated(next.session)
        Access.Token(next.accessToken)
    }

    private fun stillLive(stored: StoredSession): Access =
        if (stored.accessExpiresAt.isAfter(clock.instant())) Access.Token(stored.accessToken) else Access.Offline

    /** The server's word on this session, applied locally: the credential is wiped and the state says why. */
    private suspend fun applyVerdict(reason: String?) {
        val previous = mutex.withLock { current?.session }
        val verdict = when (reason) {
            WireReasons.SESSION_REVOKED -> SessionState.Revoked
            WireReasons.SESSION_EXPIRED -> previous?.let { SessionState.Expired(it) } ?: SessionState.Unauthenticated
            WireReasons.ACCOUNT_LOCKED -> SessionState.Locked
            WireReasons.ACCOUNT_PENDING_DELETION -> SessionState.RecoveryRequired
            else -> SessionState.Unauthenticated
        }
        mutex.withLock {
            current = null
            loaded = true
            state.value = verdict
            runCatching { store.clear() }
        }
        forgetKeys(keep = null)
    }

    // ---- account -----------------------------------------------------------------------------------------------

    override suspend fun account(): AccountOutcome<AccountSummary> = withAccess { api!!.account(it) }.map { a ->
        AccountSummary(AccountId(a.accountId), a.email, a.state, a.createdAt, a.deletionScheduledFor, a.passkeys.map { it.toDomain() })
    }

    override suspend fun sessions(): AccountOutcome<List<DeviceSession>> = withAccess { api!!.sessions(it) }.map { r ->
        r.sessions.map { s -> DeviceSession(s.sessionId, DeviceId(s.deviceId), s.deviceName, s.platform, method(s.method), s.createdAt, s.lastSeenAt, s.current) }
    }

    override suspend fun revokeSession(sessionId: String): AccountOutcome<Unit> = withAccess { api!!.revokeSession(it, sessionId) }

    override suspend fun revokeOtherSessions(): AccountOutcome<Int> = withAccess { api!!.revokeAllSessions(it, keepCurrent = true) }.map { it.revoked }

    override suspend fun securityHistory(): AccountOutcome<List<SecurityEvent>> = withAccess { api!!.audit(it) }.map { r ->
        r.entries.map { SecurityEvent(it.kind, it.at, it.deviceName, it.method?.let(::method)) }
    }

    /** Deletion signs this device out too: the server revoked every session, and the state says why. */
    override suspend fun requestDeletion(): AccountOutcome<Instant> {
        val outcome = withAccess { api!!.deleteAccount(it) }.map { it.deletionScheduledFor }
        if (outcome is AccountOutcome.Ok) applyVerdict(WireReasons.ACCOUNT_PENDING_DELETION)
        return outcome
    }

    override suspend fun startPasskeyRegistration(): AccountOutcome<PasskeyCeremony> =
        withAccess { api!!.passkeyRegistrationOptions(it) }.map { PasskeyCeremony(it.challengeId, it.optionsJson) }

    override suspend fun completePasskeyRegistration(challengeId: String, credentialJson: String, name: String): AccountOutcome<RegisteredPasskey> =
        withAccess { api!!.registerPasskey(it, challengeId, credentialJson, name) }.map { it.passkey.toDomain() }

    override suspend fun renamePasskey(credentialId: String, name: String): AccountOutcome<Unit> = withAccess { api!!.renamePasskey(it, credentialId, name) }

    override suspend fun removePasskey(credentialId: String): AccountOutcome<Unit> = withAccess { api!!.removePasskey(it, credentialId) }

    override suspend fun removeAllPasskeys(): AccountOutcome<List<String>> =
        withAccess { api!!.removeAllPasskeys(it) }.map { it.removedCredentialIds }

    /**
     * Unauthenticated on the wire, so it does not go through [withAccess]: this is what the sign-in
     * screen reads before there is a session, and a missing backend is a real answer rather than an
     * error (docs/adr/0046).
     */
    override suspend fun passkeyConfiguration(): AccountOutcome<com.cirava.contract.v1.PasskeyConfigurationResponse> {
        val api = api ?: return AccountOutcome.Failed("This build has no account service configured.")
        return when (val r = api.passkeyConfiguration()) {
            is ApiResult.Ok -> AccountOutcome.Ok(r.value)
            is ApiResult.Refused -> AccountOutcome.Failed("The server would not say how passkeys are configured.")
            is ApiResult.Unreachable -> AccountOutcome.Offline
        }
    }

    // ---- internals ---------------------------------------------------------------------------------------------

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
            runCatching { store.clear() }
            current = null
            return SessionState.Unauthenticated
        }
        current = stored
        val evaluated = SessionPolicy.evaluate(stored?.session, clock.instant())
        if (evaluated !is SessionState.Authenticated) current = null
        return evaluated
    }

    private fun newDeviceId(): String {
        val bytes = ByteArray(24)
        java.security.SecureRandom().nextBytes(bytes)
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** Instants are kept at whole seconds — the store's precision — so what is in memory equals what a restart reads back. */
    private fun SessionGrant.toStored() = StoredSession(
        session = Session(AccountId(accountId), DeviceId(deviceId), method(method) ?: AuthenticationMethod.EmailCode, issuedAt.seconds(), refreshExpiresAt.seconds()),
        sessionId = sessionId,
        refreshToken = Secret(refreshToken),
        accessToken = Secret(accessToken),
        accessExpiresAt = accessExpiresAt.seconds()
    )

    private fun Instant.seconds(): Instant = truncatedTo(java.time.temporal.ChronoUnit.SECONDS)

    private fun method(name: String): AuthenticationMethod? = AuthenticationMethod.entries.firstOrNull { it.name == name }

    private fun com.cirava.contract.v1.PasskeySummary.toDomain() = RegisteredPasskey(credentialId, name, createdAt, lastUsedAt, backedUp)

    private inline fun <T, R> AccountOutcome<T>.map(f: (T) -> R): AccountOutcome<R> = when (this) {
        is AccountOutcome.Ok -> AccountOutcome.Ok(f(value))
        AccountOutcome.Offline -> AccountOutcome.Offline
        AccountOutcome.SignedOut -> AccountOutcome.SignedOut
        is AccountOutcome.Failed -> this
    }

    companion object {
        /** Refresh this long before the access token expires, so a call in flight never carries a token about to die. */
        val REFRESH_AHEAD: Duration = Duration.ofSeconds(30)

        /** How long a sign-out waits to tell the server, including a refresh in flight. The local sign-out never waits on it beyond this. */
        val SIGN_OUT_WAIT: Duration = Duration.ofSeconds(10)

        /** Of that, how long it waits for a refresh in flight before telling the server with the token it has. */
        val REFRESH_WAIT: Duration = Duration.ofSeconds(5)
    }
}

/**
 * The one door to an authenticated call for every other backend-backed repository:
 * a live access token, refreshed under the coordinator, with server verdicts applied
 * to the session state. Nothing else in the app touches a token.
 */
interface SessionAccess {
    suspend fun <T> withAccess(call: suspend (Secret) -> ApiResult<T>): AccountOutcome<T>
}

/** How this installation describes itself to the server: a name the person will recognise, never a hardware identifier. */
interface DeviceDescriptorProvider {
    fun describe(deviceId: String): DeviceDescriptor
}
