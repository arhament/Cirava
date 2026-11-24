package com.cirava.backend.circles

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.InvitationState
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import com.cirava.backend.persistence.instantOrNull
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/**
 * Rows in, shared domain types out (docs/adr/0034). The server reads the very same
 * `Circle` and `Membership` the app evaluates against, so the evaluator on both sides
 * is fed identical facts. Invitations keep a server-only row type: the domain
 * `Invitation` carries its token, and the server never has it after creation.
 */
data class InvitationRow(
    val id: UUID,
    val circleId: UUID,
    val inviter: UUID,
    val recipient: UUID?,
    val createdAt: Instant,
    val expiresAt: Instant,
    val state: InvitationState,
    val maxUses: Int,
    val uses: Int
) {
    fun isExpiredAt(now: Instant) = !now.isBefore(expiresAt)
}

data class CircleEventRow(
    val id: UUID,
    val circleId: UUID,
    val kind: String,
    val actor: UUID?,
    val at: Instant,
    val member: UUID?,
    val invitationId: UUID?,
    val roleFrom: Role?,
    val roleTo: Role?,
    val membershipState: MembershipState?
)

object CircleStore {

    // ---- circles ----------------------------------------------------------------------------------------------

    fun getCircle(tx: Tx, id: UUID, forUpdate: Boolean = false): Circle? =
        tx.queryOne("SELECT * FROM circles WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "", id) { it.toCircle() }

    fun insertCircle(tx: Tx, circle: Circle) {
        val temporary = circle.kind as? CircleKind.Temporary
        tx.execute(
            "INSERT INTO circles (id, display_name, kind, expires_at, created_by, created_at, lifecycle, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            UUID.fromString(circle.id.value), circle.displayName, if (temporary == null) "permanent" else "temporary", temporary?.expiresAt,
            UUID.fromString(circle.createdBy.value), circle.createdAt, circle.lifecycle.column(), circle.createdAt
        )
    }

    fun updateCircle(tx: Tx, circle: Circle, now: Instant) {
        tx.execute("UPDATE circles SET display_name = ?, lifecycle = ?, updated_at = ? WHERE id = ?", circle.displayName, circle.lifecycle.column(), now, UUID.fromString(circle.id.value))
    }

    /** Temporary circles past their end that nothing has marked yet. */
    fun circlesDueToExpire(tx: Tx, now: Instant, limit: Int): List<Circle> =
        tx.query("SELECT * FROM circles WHERE kind = 'temporary' AND lifecycle = 'active' AND expires_at <= ? ORDER BY expires_at LIMIT ?", now, limit) { it.toCircle() }

    /**
     * Dissolved circles old enough to delete, locked. `updated_at` is when it was dissolved: nothing may
     * change a circle after that. A circle with anybody still in it is never returned, whatever it says
     * about itself — deleting one is not something to get wrong on a single column.
     */
    fun dissolvedBefore(tx: Tx, cutoff: Instant, limit: Int): List<UUID> =
        tx.query(
            """SELECT c.id FROM circles c
               WHERE c.lifecycle = 'dissolved' AND c.updated_at <= ?
                 AND NOT EXISTS (SELECT 1 FROM memberships m WHERE m.circle_id = c.id AND m.state IN ('Invited', 'Pending', 'Active', 'Suspended'))
               ORDER BY c.updated_at LIMIT ? FOR UPDATE OF c SKIP LOCKED""",
            cutoff, limit
        ) { it.getObject("id", UUID::class.java) }

    /** The circle and, by its foreign keys, everything that belonged to it. */
    fun deleteDissolved(tx: Tx, id: UUID): Int = tx.execute("DELETE FROM circles WHERE id = ? AND lifecycle = 'dissolved'", id)

    // ---- memberships ------------------------------------------------------------------------------------------

    fun getMembership(tx: Tx, circleId: UUID, accountId: UUID): Membership? =
        tx.queryOne("SELECT * FROM memberships WHERE circle_id = ? AND account_id = ?", circleId, accountId) { it.toMembership() }

    fun memberships(tx: Tx, circleId: UUID): List<Membership> =
        tx.query("SELECT * FROM memberships WHERE circle_id = ? ORDER BY since, account_id", circleId) { it.toMembership() }

    /** Circles the account has a non-terminal membership in, oldest first. */
    fun circlesFor(tx: Tx, accountId: UUID): List<Circle> =
        tx.query(
            """SELECT c.* FROM circles c JOIN memberships m ON m.circle_id = c.id
               WHERE m.account_id = ? AND m.state IN ('Invited', 'Pending', 'Active', 'Suspended') ORDER BY c.created_at, c.id""",
            accountId
        ) { it.toCircle() }

    fun upsertMembership(tx: Tx, m: Membership) {
        tx.execute(
            """INSERT INTO memberships (circle_id, account_id, role, state, since, updated_at) VALUES (?, ?, ?, ?, ?, ?)
               ON CONFLICT (circle_id, account_id) DO UPDATE SET role = EXCLUDED.role, state = EXCLUDED.state, since = EXCLUDED.since, updated_at = EXCLUDED.updated_at""",
            UUID.fromString(m.circleId.value), UUID.fromString(m.accountId.value), m.role, m.state, m.since, m.updatedAt
        )
    }

    /** Only for an `Invited` record whose invitation was declined or revoked: nothing was ever joined. */
    fun deleteInvitedMembership(tx: Tx, circleId: UUID, accountId: UUID): Int =
        tx.execute("DELETE FROM memberships WHERE circle_id = ? AND account_id = ? AND state = 'Invited'", circleId, accountId)

    // ---- invitations ------------------------------------------------------------------------------------------

    fun getInvitation(tx: Tx, id: UUID, forUpdate: Boolean = false): InvitationRow? =
        tx.queryOne("SELECT * FROM invitations WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "", id) { it.toInvitation() }

    fun findInvitationByTokenHash(tx: Tx, tokenHash: String, forUpdate: Boolean = false): InvitationRow? =
        tx.queryOne("SELECT * FROM invitations WHERE token_hash = ?" + if (forUpdate) " FOR UPDATE" else "", tokenHash) { it.toInvitation() }

    fun invitations(tx: Tx, circleId: UUID): List<InvitationRow> =
        tx.query("SELECT * FROM invitations WHERE circle_id = ? ORDER BY created_at, id", circleId) { it.toInvitation() }

    fun insertInvitation(tx: Tx, row: InvitationRow, tokenHash: String) {
        tx.execute(
            "INSERT INTO invitations (id, circle_id, inviter, recipient, token_hash, created_at, expires_at, state, max_uses, uses) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            row.id, row.circleId, row.inviter, row.recipient, tokenHash, row.createdAt, row.expiresAt, row.state, row.maxUses, row.uses
        )
    }

    fun updateInvitation(tx: Tx, id: UUID, state: InvitationState, uses: Int) {
        tx.execute("UPDATE invitations SET state = ?, uses = ? WHERE id = ?", state, uses, id)
    }

    // ---- events -----------------------------------------------------------------------------------------------

    fun appendEvent(
        tx: Tx, circleId: UUID, kind: String, actor: UUID?, at: Instant,
        member: UUID? = null, invitationId: UUID? = null, roleFrom: Role? = null, roleTo: Role? = null, membershipState: MembershipState? = null
    ): UUID {
        val id = UUID.randomUUID()
        tx.execute(
            "INSERT INTO circle_events (id, circle_id, kind, actor, at, member, invitation_id, role_from, role_to, membership_state) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            id, circleId, kind, actor, at, member, invitationId, roleFrom, roleTo, membershipState
        )
        return id
    }

    fun events(tx: Tx, circleId: UUID, limit: Int = 200): List<CircleEventRow> =
        tx.query("SELECT * FROM circle_events WHERE circle_id = ? ORDER BY seq DESC LIMIT ?", circleId, limit) { it.toEvent() }.asReversed()

    // ---- mapping ----------------------------------------------------------------------------------------------

    private fun CircleLifecycle.column() = name.lowercase()

    fun ResultSet.toCircle(): Circle = Circle(
        id = CircleId(getObject("id", UUID::class.java).toString()),
        displayName = getString("display_name"),
        kind = if (getString("kind") == "temporary") CircleKind.Temporary(instant("expires_at")) else CircleKind.Permanent,
        createdBy = AccountId(getObject("created_by", UUID::class.java).toString()),
        createdAt = instant("created_at"),
        lifecycle = when (getString("lifecycle")) { "expired" -> CircleLifecycle.Expired; "dissolved" -> CircleLifecycle.Dissolved; else -> CircleLifecycle.Active }
    )

    fun ResultSet.toMembership(): Membership = Membership(
        circleId = CircleId(getObject("circle_id", UUID::class.java).toString()),
        accountId = AccountId(getObject("account_id", UUID::class.java).toString()),
        role = Role.valueOf(getString("role")),
        state = MembershipState.valueOf(getString("state")),
        since = instant("since"),
        updatedAt = instant("updated_at")
    )

    private fun ResultSet.toInvitation() = InvitationRow(
        id = getObject("id", UUID::class.java),
        circleId = getObject("circle_id", UUID::class.java),
        inviter = getObject("inviter", UUID::class.java),
        recipient = getObject("recipient", UUID::class.java),
        createdAt = instant("created_at"),
        expiresAt = instant("expires_at"),
        state = InvitationState.valueOf(getString("state")),
        maxUses = getInt("max_uses"),
        uses = getInt("uses")
    )

    private fun ResultSet.toEvent() = CircleEventRow(
        id = getObject("id", UUID::class.java),
        circleId = getObject("circle_id", UUID::class.java),
        kind = getString("kind"),
        actor = getObject("actor", UUID::class.java),
        at = instant("at"),
        member = getObject("member", UUID::class.java),
        invitationId = getObject("invitation_id", UUID::class.java),
        roleFrom = getString("role_from")?.let { Role.valueOf(it) },
        roleTo = getString("role_to")?.let { Role.valueOf(it) },
        membershipState = getString("membership_state")?.let { MembershipState.valueOf(it) }
    )
}
