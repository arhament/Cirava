package com.cirava.contract.v1

import kotlinx.serialization.Serializable
import java.time.Instant

/*
 * Circles, memberships and invitations (docs/adr/0034). The server is the authority
 * on every one of these; the app keeps a cache of what it was last told and shows
 * whether that is current. Ids are server-issued, instants are the server's clock.
 */

@Serializable
data class CircleDto(
    val circleId: String,
    val displayName: String,
    /** "Permanent" or "Temporary". */
    val kind: String,
    @Serializable(InstantIso::class) val expiresAt: Instant?,
    val createdBy: String,
    @Serializable(InstantIso::class) val createdAt: Instant,
    /** "Active", "Expired", "Dissolved" — as the server computes it at read time. */
    val lifecycle: String
)

@Serializable
data class MembershipDto(
    val circleId: String,
    val accountId: String,
    val role: String,
    val state: String,
    @Serializable(InstantIso::class) val since: Instant,
    @Serializable(InstantIso::class) val updatedAt: Instant
)

/** An invitation as listed afterwards: never its token, which is returned exactly once at creation. */
@Serializable
data class InvitationDto(
    val invitationId: String,
    val circleId: String,
    val inviter: String,
    val recipient: String?,
    @Serializable(InstantIso::class) val createdAt: Instant,
    @Serializable(InstantIso::class) val expiresAt: Instant,
    val state: String,
    val maxUses: Int,
    val uses: Int
)

/** One line of a circle's history; identifiers and roles only. */
@Serializable
data class CircleEventDto(
    val eventId: String,
    val circleId: String,
    val kind: String,
    val actor: String?,
    @Serializable(InstantIso::class) val at: Instant,
    val member: String?,
    val invitationId: String?,
    val roleFrom: String?,
    val roleTo: String?,
    val membershipState: String?
)

/** Everything the caller may see about one circle, decided by the server with the shared evaluator. */
@Serializable
data class CircleView(
    val circle: CircleDto,
    val memberships: List<MembershipDto>,
    val invitations: List<InvitationDto>,
    val events: List<CircleEventDto>
)

@Serializable
data class CirclesSnapshot(val circles: List<CircleView>, @Serializable(InstantIso::class) val serverTime: Instant)

@Serializable
data class CreateCircleRequest(val displayName: String, val kind: String, @Serializable(InstantIso::class) val expiresAt: Instant? = null)

@Serializable
data class RenameCircleRequest(val displayName: String)

@Serializable
data class CreateInvitationRequest(val recipientAccountId: String? = null, val validForSeconds: Long? = null)

/** The one response that carries the token. The client turns it into a link and hands it to the person to share. */
@Serializable
data class CreateInvitationResponse(val invitation: InvitationDto, val token: String, val view: CircleView)

@Serializable
data class InvitationTokenRequest(val token: String)

@Serializable
data class ChangeRoleRequest(val role: String)

/** After any mutation the server returns the circle as the caller now sees it, so the cache never guesses. */
@Serializable
data class CircleMutationResponse(val view: CircleView)

/** Invitation rejection and denial reasons travel in the envelope's `reason`, prefixed so the client can map them exactly. */
object CircleLimits {
    /** How long a dissolved circle and everything in it stays on the server, unseen by anybody, before it is deleted. */
    const val DISSOLVED_RETENTION_DAYS = 30L
}

object CircleReasons {
    const val DENIED_PREFIX = "Denied:"
    const val INVITATION_PREFIX = "Invitation:"
    const val MEMBERSHIP_TRANSITION_PREFIX = "MembershipTransition:"
    const val INVITATION_TRANSITION_PREFIX = "InvitationTransition:"
    const val CIRCLE_NOT_FOUND = "CircleNotFound"
    const val MEMBERSHIP_NOT_FOUND = "MembershipNotFound"
    const val INVALID_INPUT = "InvalidInput"
}
