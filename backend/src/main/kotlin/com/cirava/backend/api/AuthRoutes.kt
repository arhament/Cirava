package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.accounts.DeviceRepository
import com.cirava.backend.auth.EmailCodeService
import com.cirava.backend.auth.PasskeyService
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.infrastructure.BackendConfig
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.sessions.DeviceKeys
import com.cirava.backend.sessions.IssuedSession
import com.cirava.backend.sessions.RefreshOutcome
import com.cirava.backend.sessions.SessionService
import com.cirava.contract.v1.AccountResponse
import com.cirava.contract.v1.AuditEntry
import com.cirava.contract.v1.AuditResponse
import com.cirava.contract.v1.DeleteAccountResponse
import com.cirava.contract.v1.DeviceDescriptor
import com.cirava.contract.v1.EmailCodeStartRequest
import com.cirava.contract.v1.EmailCodeStartResponse
import com.cirava.contract.v1.EmailCodeVerifyRequest
import com.cirava.contract.v1.PasskeyAuthenticationOptionsRequest
import com.cirava.contract.v1.PasskeyConfigurationProblems
import com.cirava.contract.v1.PasskeyConfigurationResponse
import com.cirava.contract.v1.PasskeyAuthenticationOptionsResponse
import com.cirava.contract.v1.PasskeyAuthenticationRequest
import com.cirava.contract.v1.PasskeyRegistrationOptionsResponse
import com.cirava.contract.v1.PasskeyRegistrationRequest
import com.cirava.contract.v1.PasskeyRegistrationResponse
import com.cirava.contract.v1.PasskeyRenameRequest
import com.cirava.contract.v1.PasskeyRevokeAllResponse
import com.cirava.contract.v1.PasskeySummary
import com.cirava.contract.v1.RefreshRequest
import com.cirava.contract.v1.RefreshResponse
import com.cirava.contract.v1.RevokeAllRequest
import com.cirava.contract.v1.RevokeAllResponse
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.SessionSummary
import com.cirava.contract.v1.SessionsResponse
import com.cirava.contract.v1.SignInResponse
import com.cirava.contract.v1.WireHeaders
import com.cirava.contract.v1.WireReasons
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import java.time.Duration
import java.util.UUID

/**
 * Identity routes (docs/adr/0033). Anonymous entry points are rate-limited by client
 * address and, for codes, by the address's hash; everything under `authenticated`
 * reads the actor from the session and nothing else.
 */
object AuthPolicies {
    fun emailStartByClient(limit: Int) = RateLimitPolicy("auth-email-start-client", limit.toLong(), Duration.ofMinutes(10))
    val emailStartByAddress = RateLimitPolicy("auth-email-start-address", 3, Duration.ofMinutes(10))
    val emailVerify = RateLimitPolicy("auth-email-verify", 20, Duration.ofMinutes(10))
    val refresh = RateLimitPolicy("auth-refresh", 60, Duration.ofMinutes(10))
    val passkeyOptions = RateLimitPolicy("auth-passkey-options", 30, Duration.ofMinutes(10))
    val passkeyAuthenticate = RateLimitPolicy("auth-passkey-authenticate", 20, Duration.ofMinutes(10))
}

fun Route.authRoutes(backend: Backend) {
    val sessions = backend.sessions
    val emailCodes = backend.emailCodes
    val passkeys = backend.passkeys
    val accounts = backend.accounts
    val limiter = backend.rateLimiter
    val anonymous = backend.anonymousSubject

    route("/auth") {
        rateLimited(limiter, AuthPolicies.emailStartByClient(backend.config.auth.emailStartsPerClient), anonymous) {
            post("/email/start") {
                val request = call.receive<EmailCodeStartRequest>()
                validateDevice(request.device)
                // Per-address limit keyed by the normalised address's hash, never the address.
                limiter.check(AuthPolicies.emailStartByAddress, request.email.trim().lowercase())
                when (val outcome = emailCodes.start(request.email, request.device)) {
                    is EmailCodeService.StartOutcome.Ok ->
                        call.respond(HttpStatusCode.Accepted, EmailCodeStartResponse(outcome.started.challengeId.toString(), outcome.started.expiresAt, outcome.started.codeLength))
                    EmailCodeService.StartOutcome.InvalidAddress -> throw ApiException(ErrorCode.ValidationFailed, "That doesn't look like an email address.")
                    EmailCodeService.StartOutcome.InvalidDevice -> throw ApiException(ErrorCode.ValidationFailed, "The device description is not valid.")
                    EmailCodeService.StartOutcome.DeliveryFailed -> throw ApiException(ErrorCode.Unavailable, "Cirava couldn't send the code right now. Try again in a moment.", retryAfterSeconds = 30)
                }
            }
        }
        rateLimited(limiter, AuthPolicies.emailVerify, anonymous) {
            post("/email/verify") {
                val request = call.receive<EmailCodeVerifyRequest>()
                validateDevice(request.device)
                val challengeId = parseUuid(request.challengeId) ?: throw ApiException(ErrorCode.Unauthorized, "That code isn't right.", reason = WireReasons.CODE_INVALID)
                when (val outcome = emailCodes.verify(challengeId, request.code.trim(), request.device, deviceKey(call))) {
                    is EmailCodeService.Verification.SignedIn ->
                        call.respond(HttpStatusCode.OK, SignInResponse(outcome.session.toGrant(), outcome.created))
                    is EmailCodeService.Verification.Rejected -> throw ApiException(ErrorCode.Unauthorized, codeMessage(outcome.reason), reason = outcome.reason)
                    is EmailCodeService.Verification.Refused -> throw ApiException(ErrorCode.Forbidden, refusalMessage(outcome.reason), reason = outcome.reason)
                }
            }
        }
        rateLimited(limiter, AuthPolicies.refresh, anonymous) {
            post("/refresh") {
                val request = call.receive<RefreshRequest>()
                if (!DeviceRepository.isValidId(request.deviceId)) throw ApiException(ErrorCode.ValidationFailed, "The device description is not valid.")
                when (val outcome = sessions.refresh(
                    request.refreshToken, request.deviceId, call.request.headers[WireHeaders.REFRESH_PROOF],
                    call.request.headers[WireHeaders.DEVICE_KEY]?.takeIf { DeviceKeys.parse(it) != null }
                )) {
                    is RefreshOutcome.Rotated -> call.respond(RefreshResponse(outcome.session.toGrant()))
                    is RefreshOutcome.Denied -> throw ApiException(ErrorCode.Unauthorized, refreshMessage(outcome.reason), reason = outcome.reason)
                    // Not a verdict on the session: a 401 here would sign out the install that holds the newer pair.
                    RefreshOutcome.Superseded -> throw ApiException(ErrorCode.Conflict, "This sign-in was renewed a moment ago. Use the newer one.")
                }
            }
        }
        rateLimited(limiter, AuthPolicies.passkeyOptions, anonymous) {
            /**
             * What the relying party is configured as (docs/adr/0046). Unauthenticated because the
             * sign-in screen is where it is needed, and every field is already public: the rp id is
             * in every options document, and the package and fingerprints are what asset links
             * exist to publish. Rate-limited with the options policy so it cannot be used as a
             * free probe.
             */
            get("/passkeys/configuration") {
                call.respond(passkeyConfiguration(backend.config.auth.webAuthn))
            }
            post("/passkeys/authenticate/options") {
                val request = call.receive<PasskeyAuthenticationOptionsRequest>()
                validateDevice(request.device)
                val options = passkeys.authenticationOptions(request.device.deviceId)
                call.respond(PasskeyAuthenticationOptionsResponse(options.challengeId.toString(), options.json))
            }
        }
        rateLimited(limiter, AuthPolicies.passkeyAuthenticate, anonymous) {
            post("/passkeys/authenticate") {
                val request = call.receive<PasskeyAuthenticationRequest>()
                validateDevice(request.device)
                val challengeId = parseUuid(request.challengeId) ?: throw ApiException(ErrorCode.Unauthorized, "That passkey couldn't be checked.", reason = WireReasons.PASSKEY_INVALID)
                when (val outcome = passkeys.authenticate(challengeId, request.credentialJson, request.device, deviceKey(call))) {
                    is PasskeyService.Authentication.SignedIn -> call.respond(SignInResponse(outcome.session.toGrant(), accountCreated = false))
                    is PasskeyService.Authentication.Rejected -> throw ApiException(ErrorCode.Unauthorized, passkeyMessage(outcome.reason), reason = outcome.reason)
                    is PasskeyService.Authentication.Refused -> throw ApiException(ErrorCode.Forbidden, refusalMessage(outcome.reason), reason = outcome.reason)
                }
            }
        }

        authenticated(sessions) {
            post("/logout") {
                val actor = call.actor
                sessions.revoke(actor.accountId, actor.sessionId, actor.deviceId, SessionService.REASON_SIGN_OUT)
                call.respond(HttpStatusCode.NoContent)
            }
            post("/passkeys/register/options") {
                val actor = call.actor
                val options = passkeys.registrationOptions(actor.accountId, actor.deviceId)
                call.respond(PasskeyRegistrationOptionsResponse(options.challengeId.toString(), options.json))
            }
            post("/passkeys/register") {
                val actor = call.actor
                val request = call.receive<PasskeyRegistrationRequest>()
                val challengeId = parseUuid(request.challengeId) ?: throw ApiException(ErrorCode.ValidationFailed, "That passkey couldn't be saved.", reason = WireReasons.PASSKEY_INVALID)
                when (val outcome = passkeys.register(actor.accountId, actor.deviceId, challengeId, request.credentialJson, request.name)) {
                    is PasskeyService.Registration.Registered -> call.respond(HttpStatusCode.Created, PasskeyRegistrationResponse(outcome.passkey.toSummary()))
                    is PasskeyService.Registration.Rejected -> throw ApiException(ErrorCode.ValidationFailed, "That passkey couldn't be saved.", reason = outcome.reason)
                }
            }
        }
    }

    authenticated(sessions) {
        route("/sessions") {
            get {
                val actor = call.actor
                val views = sessions.list(actor.accountId)
                call.respond(SessionsResponse(views.map { v ->
                    SessionSummary(v.record.id.toString(), v.record.deviceId, v.deviceName, v.platform, v.record.method, v.record.createdAt, v.record.lastSeenAt, current = v.record.id == actor.sessionId)
                }))
            }
            delete("/{sessionId}") {
                val actor = call.actor
                val id = parseUuid(call.parameters["sessionId"] ?: "") ?: throw ApiException(ErrorCode.NotFound, "There is no such session.")
                if (!sessions.revoke(actor.accountId, id, actor.deviceId, SessionService.REASON_REVOKED_BY_OWNER)) throw ApiException(ErrorCode.NotFound, "There is no such session.")
                call.respond(HttpStatusCode.NoContent)
            }
            post("/revoke-all") {
                val actor = call.actor
                val request = call.receive<RevokeAllRequest>()
                val n = sessions.revokeAll(actor.accountId, if (request.keepCurrent) actor.sessionId else null, actor.deviceId, SessionService.REASON_REVOKE_ALL)
                call.respond(RevokeAllResponse(n))
            }
        }

        route("/account") {
            get {
                val actor = call.actor
                val account = accounts.get(actor.accountId) ?: throw ApiException(ErrorCode.Unauthorized, "Sign in to continue.")
                val keys = passkeys.list(actor.accountId).map { it.toSummary() }
                call.respond(AccountResponse(account.id.toString(), account.email, account.state.name, account.createdAt, account.deletionScheduledFor, keys))
            }
            delete {
                val actor = call.actor
                val scheduledFor = accounts.requestDeletion(actor.accountId, actor.deviceId)
                call.respond(DeleteAccountResponse(scheduledFor))
            }
            get("/audit") {
                val actor = call.actor
                val names = accounts.deviceNames(actor.accountId)
                call.respond(AuditResponse(accounts.audit(actor.accountId).map { e ->
                    AuditEntry(e.kind.name, e.at, e.deviceId?.let { names[it] }, e.method)
                }))
            }
        }

        route("/passkeys") {
            /**
             * Every passkey on the account, gone in one act (docs/adr/0046). Answers with the
             * credential ids that were removed, because the app must tell the credential provider
             * they no longer exist and cannot ask for them afterwards.
             */
            post("/revoke-all") {
                val actor = call.actor
                call.respond(PasskeyRevokeAllResponse(passkeys.removeAll(actor.accountId, actor.deviceId)))
            }
            put("/{credentialId}") {
                val actor = call.actor
                val request = call.receive<PasskeyRenameRequest>()
                if (!passkeys.rename(actor.accountId, call.parameters["credentialId"] ?: "", request.name, actor.deviceId)) throw ApiException(ErrorCode.NotFound, "There is no such passkey.")
                call.respond(HttpStatusCode.NoContent)
            }
            delete("/{credentialId}") {
                val actor = call.actor
                if (!passkeys.remove(actor.accountId, call.parameters["credentialId"] ?: "", actor.deviceId)) throw ApiException(ErrorCode.NotFound, "There is no such passkey.")
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }

    // Local profile only: the developer's and the device tests' way to read a code without a mailbox.
    val sink = backend.email as? LocalSinkEmailProvider
    if (backend.config.profile == BackendConfig.Profile.Local && sink != null) {
        get("/_local/mail") {
            val to = call.request.queryParameters["to"]?.trim()?.lowercase() ?: throw ApiException(ErrorCode.ValidationFailed, "to is required")
            call.respond(sink.messagesFor(to).map { mapOf("subject" to it.subject, "text" to it.text, "sentAt" to it.sentAt.toString()) })
        }
    }
}

private fun validateDevice(device: DeviceDescriptor) {
    if (!DeviceRepository.isValidId(device.deviceId) || device.name.length > 64 || device.platform.isEmpty() || device.platform.length > 16 || device.appVersion.length > 32) {
        throw ApiException(ErrorCode.ValidationFailed, "The device description is not valid.")
    }
}

/**
 * The device key the app sent with a sign-in, or null when it sent none (an older app). One that is present but not an
 * EC P-256 public key is refused rather than ignored, so a broken client is noticed instead of silently getting an
 * unbound session.
 */
private fun deviceKey(call: ApplicationCall): String? {
    val key = call.request.headers[WireHeaders.DEVICE_KEY] ?: return null
    if (DeviceKeys.parse(key) == null) throw ApiException(ErrorCode.ValidationFailed, "The device key is not valid.")
    return key
}

private fun parseUuid(text: String): UUID? = runCatching { UUID.fromString(text) }.getOrNull()

private fun IssuedSession.toGrant() = SessionGrant(
    sessionId = record.id.toString(), accountId = record.accountId.toString(), deviceId = record.deviceId, method = record.method,
    accessToken = accessToken, accessExpiresAt = record.accessExpiresAt, refreshToken = refreshToken, refreshExpiresAt = record.refreshExpiresAt, issuedAt = record.lastSeenAt
)

private fun PasskeyService.Passkey.toSummary() = PasskeySummary(credentialIdText, name, createdAt, lastUsedAt, backedUp)

private fun codeMessage(reason: String) = when (reason) {
    WireReasons.CODE_EXPIRED -> "That code has expired. Ask for a new one."
    WireReasons.CHALLENGE_EXHAUSTED -> "Too many tries. Ask for a new code."
    else -> "That code isn't right."
}

private fun refusalMessage(reason: String) = when (reason) {
    WireReasons.ACCOUNT_LOCKED -> "This account is paused."
    else -> "This account can't be used right now."
}

private fun refreshMessage(reason: String?) = when (reason) {
    WireReasons.SESSION_REVOKED -> "This session was signed out."
    WireReasons.SESSION_EXPIRED -> "Your session has ended. Sign in again."
    WireReasons.ACCOUNT_LOCKED -> "This account is paused."
    WireReasons.ACCOUNT_PENDING_DELETION -> "This account is scheduled for deletion."
    else -> "Sign in again to continue."
}

private fun passkeyMessage(reason: String) = when (reason) {
    WireReasons.PASSKEY_UNKNOWN -> "That passkey isn't registered with Cirava."
    else -> "That passkey couldn't be checked."
}

/**
 * Reads the relying-party configuration into the shape a client can act on (docs/adr/0046).
 *
 * The problems are the ones a **server** can see. Whether *this* app is associated is a question
 * only the app can answer, by comparing its own signing certificate against
 * [PasskeyConfigurationResponse.certificateFingerprints] — so an empty `problems` list means the
 * server's half is complete and nothing more.
 */
internal fun passkeyConfiguration(web: com.cirava.backend.infrastructure.BackendConfig.WebAuthn): PasskeyConfigurationResponse {
    val web443 = web.origins.filter { it.startsWith("https://") }
    val androidOrigins = web.origins.count { it.startsWith("android:apk-key-hash:") }
    val problems = buildList {
        // A credential provider fetches https://<rpId>/.well-known/assetlinks.json. "localhost" and
        // anything with a scheme or a port cannot be fetched, so none of them can ever verify.
        if (web.rpId == "localhost" || web.rpId.isBlank() || web.rpId.contains("://") || web.rpId.contains(':')) {
            add(PasskeyConfigurationProblems.RP_ID_NOT_A_PUBLIC_HOST)
        }
        if (web.origins.any { it.startsWith("http://") }) add(PasskeyConfigurationProblems.ORIGIN_NOT_HTTPS)
        if (androidOrigins == 0) add(PasskeyConfigurationProblems.NO_ANDROID_ORIGIN)
        if (web.androidCertSha256.isEmpty()) add(PasskeyConfigurationProblems.NO_CERTIFICATE_FINGERPRINT)
    }
    return PasskeyConfigurationResponse(
        rpId = web.rpId,
        rpName = web.rpName,
        rpIsUsable = problems.none { it == PasskeyConfigurationProblems.RP_ID_NOT_A_PUBLIC_HOST },
        webOrigins = web443,
        androidOriginCount = androidOrigins,
        androidPackage = web.androidPackage,
        certificateFingerprints = web.androidCertSha256,
        // The asset-links route registers itself only when fingerprints exist (V1Routes.assetLinks),
        // so this is the same condition rather than a guess about it.
        assetLinksPublished = web.androidCertSha256.isNotEmpty(),
        problems = problems
    )
}
