package com.cirava.app.domain.circle

import com.cirava.app.core.security.Secret
import com.cirava.app.domain.identity.AccountId
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64

@JvmInline
value class InvitationId(val value: String) {
    init {
        require(value.isNotBlank()) { "InvitationId must not be blank" }
    }
}

/**
 * The bearer secret that redeems an invitation. Unguessable (256 bits from
 * SecureRandom), never a sequential id, never printable: it renders as
 * `InvitationToken(***)` and must be read through [expose] at the single place that
 * hands it to a delivery channel.
 */
class InvitationToken private constructor(private val secret: Secret) {

    fun expose(): String = secret.expose()

    override fun toString(): String = "InvitationToken(***)"
    override fun equals(other: Any?): Boolean = other is InvitationToken && other.secret == secret
    override fun hashCode(): Int = secret.hashCode()

    companion object {
        private const val BYTES = 32

        fun generate(random: SecureRandom = SecureRandom()): InvitationToken {
            val bytes = ByteArray(BYTES).also(random::nextBytes)
            return InvitationToken(Secret(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)))
        }

        /** For a token received from outside (a link, a message). */
        fun fromExposed(value: String): InvitationToken {
            require(value.isNotBlank()) { "InvitationToken must not be blank" }
            return InvitationToken(Secret(value))
        }
    }
}

enum class InvitationState {
    Created,

    /** Issued and awaiting a response. `Sent` (delivered) is added when delivery exists. */
    Pending,

    Accepted,
    Declined,
    Expired,
    Revoked;

    val isTerminal: Boolean
        get() = this == Accepted || this == Declined || this == Expired || this == Revoked
}

/**
 * An offer to join a circle. Targeted ([recipient] set) or open link ([recipient] null).
 * Bounded by time and by use count; revocable at any point before acceptance.
 */
data class Invitation(
    val id: InvitationId,
    val circleId: CircleId,
    val inviter: AccountId,
    val recipient: AccountId?,
    val token: InvitationToken,
    val createdAt: Instant,
    val expiresAt: Instant,
    val state: InvitationState,
    val maxUses: Int = 1,
    val uses: Int = 0
) {
    init {
        require(expiresAt.isAfter(createdAt)) { "Invitation must expire after creation" }
        require(maxUses >= 1) { "Invitation must allow at least one use" }
        require(uses in 0..maxUses) { "Invitation uses out of range" }
    }

    fun isExpiredAt(now: Instant): Boolean = !now.isBefore(expiresAt)
}

object InvitationTransitions {

    private val allowed: Map<InvitationState, Set<InvitationState>> = mapOf(
        InvitationState.Created to setOf(InvitationState.Pending, InvitationState.Revoked),
        InvitationState.Pending to setOf(
            InvitationState.Accepted,
            InvitationState.Declined,
            InvitationState.Expired,
            InvitationState.Revoked
        ),
        InvitationState.Accepted to emptySet(),
        InvitationState.Declined to emptySet(),
        InvitationState.Expired to emptySet(),
        InvitationState.Revoked to emptySet()
    )

    fun canTransition(from: InvitationState, to: InvitationState): Boolean =
        to in allowed.getValue(from)
}

/** Why an invitation cannot be accepted right now. Each maps to different user guidance. */
enum class InvitationRejection {
    NotFound,
    NotPending,
    Expired,
    Exhausted,
    WrongRecipient,
    CircleNotActive,
    InviterCannotAccept,
    AlreadyMember
}
