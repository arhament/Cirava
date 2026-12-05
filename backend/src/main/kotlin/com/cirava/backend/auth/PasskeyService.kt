package com.cirava.backend.auth

import com.cirava.backend.accounts.AccountRepository
import com.cirava.backend.accounts.AccountState
import com.cirava.backend.accounts.AuditKind
import com.cirava.backend.accounts.AuditLog
import com.cirava.backend.accounts.DeviceRepository
import com.cirava.backend.infrastructure.BackendConfig
import com.cirava.backend.infrastructure.Tokens
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import com.cirava.backend.persistence.instantOrNull
import com.cirava.backend.sessions.IssuedSession
import com.cirava.backend.sessions.SessionService
import com.cirava.contract.v1.DeviceDescriptor
import com.cirava.contract.v1.WireReasons
import com.webauthn4j.WebAuthnManager
import com.webauthn4j.converter.AttestedCredentialDataConverter
import com.webauthn4j.converter.util.ObjectConverter
import com.webauthn4j.credential.CredentialRecordImpl
import com.webauthn4j.data.AttestationConveyancePreference
import com.webauthn4j.data.AuthenticationParameters
import com.webauthn4j.data.AuthenticatorAttachment
import com.webauthn4j.data.AuthenticatorSelectionCriteria
import com.webauthn4j.data.PublicKeyCredentialCreationOptions
import com.webauthn4j.data.PublicKeyCredentialDescriptor
import com.webauthn4j.data.PublicKeyCredentialParameters
import com.webauthn4j.data.PublicKeyCredentialRequestOptions
import com.webauthn4j.data.PublicKeyCredentialRpEntity
import com.webauthn4j.data.PublicKeyCredentialType
import com.webauthn4j.data.PublicKeyCredentialUserEntity
import com.webauthn4j.data.RegistrationParameters
import com.webauthn4j.data.ResidentKeyRequirement
import com.webauthn4j.data.UserVerificationRequirement
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier
import com.webauthn4j.data.client.Origin
import com.webauthn4j.data.client.challenge.DefaultChallenge
import com.webauthn4j.server.ServerProperty
import com.webauthn4j.verifier.exception.VerificationException
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * The WebAuthn relying party (docs/adr/0033, ADR 0004): passkeys are enrolled from a
 * signed-in session and then sign in on their own as discoverable credentials with
 * user verification. The server builds the option documents, keeps the challenge for
 * one use, verifies the client's response with webauthn4j, and stores only the
 * public half. The RP id and the accepted origins are configuration; the Android
 * app's origin is its signing-key hash, published through Digital Asset Links.
 */
class PasskeyService(
    private val db: Db,
    private val auth: BackendConfig.Auth,
    private val sessions: SessionService,
    private val clock: Clock
) {
    private val log = LoggerFactory.getLogger(PasskeyService::class.java)
    private val converter = ObjectConverter()
    private val manager = WebAuthnManager.createNonStrictWebAuthnManager(converter)
    private val credentialConverter = AttestedCredentialDataConverter(converter)
    private val origins: Set<Origin> = auth.webAuthn.origins.map { Origin(it) }.toSet()

    data class Passkey(
        val credentialId: ByteArray,
        val accountId: UUID,
        val name: String,
        val signCount: Long,
        val backedUp: Boolean,
        val createdAt: Instant,
        val lastUsedAt: Instant?
    ) {
        val credentialIdText: String get() = encode(credentialId)
    }

    data class Options(val challengeId: UUID, val json: String)

    sealed interface Registration {
        data class Registered(val passkey: Passkey) : Registration
        data class Rejected(val reason: String) : Registration
    }

    sealed interface Authentication {
        data class SignedIn(val session: IssuedSession, val accountId: UUID) : Authentication
        data class Rejected(val reason: String) : Authentication
        data class Refused(val reason: String) : Authentication
    }

    /** Registration options for the signed-in account; every existing passkey is excluded so a device enrols once. */
    suspend fun registrationOptions(accountId: UUID, deviceId: String): Options = db.transaction { tx ->
        val account = AccountRepository.get(tx, accountId) ?: throw IllegalStateException("account vanished")
        val now = clock.instant()
        val challenge = Tokens.randomBytes(32)
        val id = UUID.randomUUID()
        tx.execute(
            "INSERT INTO webauthn_challenges (id, kind, account_id, challenge, device_id, created_at, expires_at) VALUES (?, 'registration', ?, ?, ?, ?, ?)",
            id, accountId, challenge, deviceId, now, now.plus(CHALLENGE_TTL)
        )
        val existing = listForAccount(tx, accountId).map { PublicKeyCredentialDescriptor(PublicKeyCredentialType.PUBLIC_KEY, it.credentialId, null) }
        val options = PublicKeyCredentialCreationOptions(
            PublicKeyCredentialRpEntity(auth.webAuthn.rpId, auth.webAuthn.rpName),
            PublicKeyCredentialUserEntity(userHandle(accountId), account.email, account.email),
            DefaultChallenge(challenge),
            ALGORITHMS,
            CHALLENGE_TTL.toMillis(),
            existing,
            // `requireResidentKey = true` is passed explicitly and is not redundant. The three-argument
            // constructor leaves the legacy Level-1 boolean false while `residentKey` says required, and
            // the spec says the boolean SHOULD be true in that case. A client that reads the old field
            // could create a **non-discoverable** credential — which `authenticationOptions` below, with
            // its empty `allowCredentials`, could then never find. That failure would look exactly like
            // "passkeys don't work" while every check passed (docs/adr/0046).
            AuthenticatorSelectionCriteria(null as AuthenticatorAttachment?, true, ResidentKeyRequirement.REQUIRED, UserVerificationRequirement.REQUIRED),
            null,
            AttestationConveyancePreference.NONE,
            null
        )
        Options(id, converter.jsonConverter.writeValueAsString(options))
    }

    suspend fun register(accountId: UUID, deviceId: String, challengeId: UUID, credentialJson: String, name: String): Registration = db.transaction { tx ->
        val now = clock.instant()
        val challenge = when (val read = consumeChallenge(tx, challengeId, "registration", accountId, now)) {
            is ChallengeRead.Ok -> read.challenge
            ChallengeRead.Expired -> return@transaction Registration.Rejected(WireReasons.PASSKEY_CHALLENGE_EXPIRED)
            ChallengeRead.Invalid -> return@transaction Registration.Rejected(WireReasons.PASSKEY_INVALID)
        }
        val data = try {
            manager.verifyRegistrationResponseJSON(
                credentialJson,
                RegistrationParameters(ServerProperty(origins, auth.webAuthn.rpId, DefaultChallenge(challenge)), ALGORITHMS, true, true)
            )
        } catch (e: VerificationException) {
            log.info("passkey.registration_rejected reason={}", e::class.simpleName)
            return@transaction Registration.Rejected(WireReasons.PASSKEY_INVALID)
        } catch (e: Exception) {
            // Broad on purpose, and it is the burn that makes it necessary (docs/adr/0046).
            //
            // The challenge was consumed three lines above, inside this transaction. An exception that
            // escapes this lambda rolls the transaction back — including the burn — leaving the
            // challenge live for another attempt, which is precisely what burn-before-validate exists
            // to prevent. Only `VerificationException` and `DataConversionException` were caught, and a
            // malformed document throws neither: a test that posted `{}` found the challenge still
            // unconsumed afterwards. So every failure to read or verify a credential becomes a refusal
            // with the challenge spent. The class name is logged; nothing from the document is.
            log.info("passkey.registration_unreadable reason={}", e::class.simpleName)
            return@transaction Registration.Rejected(WireReasons.PASSKEY_INVALID)
        }
        val attestation = data.attestationObject ?: return@transaction Registration.Rejected(WireReasons.PASSKEY_INVALID)
        val authenticatorData = attestation.authenticatorData
        val attested = authenticatorData.attestedCredentialData ?: return@transaction Registration.Rejected(WireReasons.PASSKEY_INVALID)
        val credentialId = attested.credentialId
        if (tx.queryOne("SELECT 1 FROM passkey_credentials WHERE credential_id = ?", credentialId) { 1 } != null) {
            return@transaction Registration.Rejected(WireReasons.PASSKEY_INVALID)
        }
        val cleanName = name.trim().take(64).ifEmpty { "Passkey" }
        val transports = data.transports?.map { it.value }?.toTypedArray() ?: emptyArray()
        tx.execute(
            """INSERT INTO passkey_credentials (credential_id, account_id, name, attested_credential, sign_count, aaguid, transports, backup_eligible, backed_up, attestation_format, created_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            credentialId, accountId, cleanName, credentialConverter.convert(attested), authenticatorData.signCount, attested.aaguid.value,
            tx.connection.createArrayOf("text", transports), authenticatorData.isFlagBE, authenticatorData.isFlagBS, attestation.format, now
        )
        AuditLog.record(tx, accountId, AuditKind.PasskeyAdded, now, deviceId, "Passkey")
        Registration.Registered(Passkey(credentialId, accountId, cleanName, authenticatorData.signCount, authenticatorData.isFlagBS, now, null))
    }

    /** Authentication options for anyone: a discoverable-credential request bound to a fresh challenge. */
    suspend fun authenticationOptions(deviceId: String): Options = db.transaction { tx ->
        val now = clock.instant()
        val challenge = Tokens.randomBytes(32)
        val id = UUID.randomUUID()
        tx.execute(
            "INSERT INTO webauthn_challenges (id, kind, account_id, challenge, device_id, created_at, expires_at) VALUES (?, 'authentication', NULL, ?, ?, ?, ?)",
            id, challenge, deviceId, now, now.plus(CHALLENGE_TTL)
        )
        val options = PublicKeyCredentialRequestOptions(DefaultChallenge(challenge), CHALLENGE_TTL.toMillis(), auth.webAuthn.rpId, emptyList(), UserVerificationRequirement.REQUIRED, null)
        Options(id, converter.jsonConverter.writeValueAsString(options))
    }

    suspend fun authenticate(challengeId: UUID, credentialJson: String, device: DeviceDescriptor, devicePublicKey: String? = null): Authentication = db.transaction { tx ->
        if (!DeviceRepository.isValidId(device.deviceId)) return@transaction Authentication.Rejected(WireReasons.PASSKEY_INVALID)
        val now = clock.instant()
        val challenge = when (val read = consumeChallenge(tx, challengeId, "authentication", null, now)) {
            is ChallengeRead.Ok -> read.challenge
            ChallengeRead.Expired -> return@transaction Authentication.Rejected(WireReasons.PASSKEY_CHALLENGE_EXPIRED)
            ChallengeRead.Invalid -> return@transaction Authentication.Rejected(WireReasons.PASSKEY_INVALID)
        }
        // Broad for the same reason as registration: an exception escaping this lambda would roll back
        // the challenge burn above and leave it live for another attempt (docs/adr/0046).
        val parsed = try { manager.parseAuthenticationResponseJSON(credentialJson) } catch (e: Exception) {
            log.info("passkey.authentication_unreadable reason={}", e::class.simpleName)
            return@transaction Authentication.Rejected(WireReasons.PASSKEY_INVALID)
        }
        val credentialId = parsed.credentialId ?: return@transaction Authentication.Rejected(WireReasons.PASSKEY_INVALID)
        val stored = tx.queryOne("SELECT * FROM passkey_credentials WHERE credential_id = ? FOR UPDATE", credentialId) { rs ->
            StoredCredential(rs.toPasskey(), rs.getBytes("attested_credential"), rs.getBoolean("backup_eligible"))
        } ?: return@transaction Authentication.Rejected(WireReasons.PASSKEY_UNKNOWN)
        val handle = parsed.userHandle
        if (handle != null && !handle.contentEquals(userHandle(stored.passkey.accountId))) return@transaction Authentication.Rejected(WireReasons.PASSKEY_INVALID)

        val record = CredentialRecordImpl(null, null, stored.backupEligible, stored.passkey.backedUp, stored.passkey.signCount, credentialConverter.convert(stored.attested), null, null, null, null)
        val data = try {
            manager.verify(parsed, AuthenticationParameters(ServerProperty(origins, auth.webAuthn.rpId, DefaultChallenge(challenge)), record, null, true, true))
        } catch (e: VerificationException) {
            log.info("passkey.authentication_rejected reason={}", e::class.simpleName)
            return@transaction Authentication.Rejected(WireReasons.PASSKEY_INVALID)
        } catch (e: Exception) {
            log.info("passkey.authentication_unverifiable reason={}", e::class.simpleName)
            return@transaction Authentication.Rejected(WireReasons.PASSKEY_INVALID)
        }
        val newCount = data.authenticatorData?.signCount ?: stored.passkey.signCount
        tx.execute("UPDATE passkey_credentials SET sign_count = ?, last_used_at = ?, backed_up = ? WHERE credential_id = ?",
            newCount, now, data.authenticatorData?.isFlagBS ?: stored.passkey.backedUp, credentialId)

        val account = AccountRepository.get(tx, stored.passkey.accountId) ?: return@transaction Authentication.Rejected(WireReasons.PASSKEY_UNKNOWN)
        when (account.state) {
            AccountState.Locked -> return@transaction Authentication.Refused(WireReasons.ACCOUNT_LOCKED)
            AccountState.PendingDeletion -> {
                AccountRepository.cancelDeletion(tx, account.id, now)
                AuditLog.record(tx, account.id, AuditKind.DeletionCancelled, now, device.deviceId, METHOD)
            }
            AccountState.Active -> Unit
        }
        DeviceRepository.upsert(tx, account.id, device.deviceId, device.name, device.platform, device.appVersion, now)
        Authentication.SignedIn(sessions.issue(tx, account.id, device.deviceId, METHOD, devicePublicKey), account.id)
    }

    suspend fun list(accountId: UUID): List<Passkey> = db.read { tx -> listForAccount(tx, accountId) }

    suspend fun rename(accountId: UUID, credentialId: String, name: String, deviceId: String): Boolean = db.transaction { tx ->
        val id = decode(credentialId) ?: return@transaction false
        val clean = name.trim().take(64)
        if (clean.isEmpty()) return@transaction false
        val n = tx.execute("UPDATE passkey_credentials SET name = ? WHERE credential_id = ? AND account_id = ?", clean, id, accountId)
        if (n == 1) AuditLog.record(tx, accountId, AuditKind.PasskeyRenamed, clock.instant(), deviceId, "Passkey")
        n == 1
    }

    suspend fun remove(accountId: UUID, credentialId: String, deviceId: String): Boolean = db.transaction { tx ->
        val id = decode(credentialId) ?: return@transaction false
        val n = tx.execute("DELETE FROM passkey_credentials WHERE credential_id = ? AND account_id = ?", id, accountId)
        if (n == 1) AuditLog.record(tx, accountId, AuditKind.PasskeyRemoved, clock.instant(), deviceId, "Passkey")
        n == 1
    }

    /**
     * "Sign out of passkeys everywhere": every credential on the account, in one act.
     *
     * Returns the credential ids that were removed, because the app has to tell the credential
     * provider they are gone (the Signal API) and cannot ask for them afterwards — they no longer
     * exist. Deliberately not a loop over [remove]: one transaction, one audit entry, and no state
     * where half the passkeys are revoked.
     */
    suspend fun removeAll(accountId: UUID, deviceId: String): List<String> = db.transaction { tx ->
        val ids = tx.query("SELECT credential_id FROM passkey_credentials WHERE account_id = ?", accountId) { encode(it.getBytes("credential_id")) }
        if (ids.isNotEmpty()) {
            tx.execute("DELETE FROM passkey_credentials WHERE account_id = ?", accountId)
            AuditLog.record(tx, accountId, AuditKind.PasskeyRemoved, clock.instant(), deviceId, "Passkey")
        }
        ids
    }

    suspend fun purgeExpiredChallenges(): Int = db.transaction { tx ->
        tx.execute("DELETE FROM webauthn_challenges WHERE expires_at < ?", clock.instant().minusSeconds(3600))
    }

    /**
     * What reading a challenge can produce. Three outcomes rather than a nullable byte array so the
     * caller can tell the person to start again when that is the whole fix, without telling anybody
     * which cryptographic check failed (docs/adr/0046).
     */
    private sealed interface ChallengeRead {
        class Ok(val challenge: ByteArray) : ChallengeRead

        /** No such challenge, or not the one this ceremony is entitled to. Reads as invalid. */
        data object Invalid : ChallengeRead

        /** It existed and is spent or timed out. */
        data object Expired : ChallengeRead
    }

    /**
     * Reads and burns a challenge.
     *
     * The burn is written **before** any check, and that ordering is the replay defence: two
     * concurrent requests both take the row `FOR UPDATE`, the second one sees `consumed_at` already
     * set and is refused, and no validation path can return a challenge that was not spent by this
     * transaction. Do not move the UPDATE below the checks to "avoid pointless writes".
     */
    private fun consumeChallenge(tx: Tx, id: UUID, kind: String, accountId: UUID?, now: Instant): ChallengeRead {
        val row = tx.queryOne("SELECT kind, account_id, challenge, expires_at, consumed_at FROM webauthn_challenges WHERE id = ? FOR UPDATE", id) { rs ->
            Triple(rs.getString("kind") to rs.getObject("account_id", UUID::class.java), rs.getBytes("challenge"), rs.instant("expires_at") to rs.instantOrNull("consumed_at"))
        } ?: return ChallengeRead.Invalid
        val (kindAndAccount, challenge, times) = row
        tx.execute("UPDATE webauthn_challenges SET consumed_at = ? WHERE id = ?", now, id)
        // Wrong kind or wrong account is not "expired": a registration challenge replayed at the
        // authentication endpoint is somebody probing, and gets told nothing useful.
        if (kindAndAccount.first != kind || kindAndAccount.second != accountId) return ChallengeRead.Invalid
        if (times.second != null || !times.first.isAfter(now)) return ChallengeRead.Expired
        return ChallengeRead.Ok(challenge)
    }

    private fun listForAccount(tx: Tx, accountId: UUID): List<Passkey> =
        tx.query("SELECT * FROM passkey_credentials WHERE account_id = ? ORDER BY created_at", accountId) { it.toPasskey() }

    private fun java.sql.ResultSet.toPasskey() = Passkey(
        credentialId = getBytes("credential_id"),
        accountId = getObject("account_id", UUID::class.java),
        name = getString("name"),
        signCount = getLong("sign_count"),
        backedUp = getBoolean("backed_up"),
        createdAt = instant("created_at"),
        lastUsedAt = instantOrNull("last_used_at")
    )

    private class StoredCredential(val passkey: Passkey, val attested: ByteArray, val backupEligible: Boolean)

    companion object {
        const val METHOD = "Passkey"
        val CHALLENGE_TTL: Duration = Duration.ofMinutes(5)
        val ALGORITHMS: List<PublicKeyCredentialParameters> = listOf(
            PublicKeyCredentialParameters(PublicKeyCredentialType.PUBLIC_KEY, COSEAlgorithmIdentifier.ES256),
            PublicKeyCredentialParameters(PublicKeyCredentialType.PUBLIC_KEY, COSEAlgorithmIdentifier.RS256)
        )

        /** The user handle is the account id's 16 bytes: opaque to the authenticator, never the email. */
        fun userHandle(accountId: UUID): ByteArray = ByteBuffer.allocate(16).putLong(accountId.mostSignificantBits).putLong(accountId.leastSignificantBits).array()
        fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        fun decode(text: String): ByteArray? = runCatching { Base64.getUrlDecoder().decode(text) }.getOrNull()?.takeIf { it.size in 16..1023 }
    }
}
