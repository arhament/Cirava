package com.cirava.backend.circles

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.AuthorizationGolden
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.PermissionEvaluator
import com.cirava.app.domain.permission.Resource
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.backend.trips.TripRow
import com.cirava.backend.trips.TripStore
import com.cirava.backend.testing.TestInfra
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Instant
import java.util.UUID

/**
 * The second half of ADR 0031's promise: every circle-family golden case, written
 * into the real tables and read back through [CircleAuthority], decides exactly as
 * the app's evaluator recorded. A divergence here means the server's view of a
 * circle differs from the app's — the one thing the shared evaluator exists to
 * prevent.
 *
 * Cases whose *context* is deliberately malformed (a membership of another person or
 * another circle handed in as the subject's, a null circle) test the evaluator's
 * input hygiene, which a store lookup cannot reproduce; they are skipped by shape,
 * and the test asserts how many real cases remain and that every circle action is
 * among them. Grant and conversation cases belong to Phases 12 and 15.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CircleAuthorityParityTest {
    private val db: Db = TestInfra.openDb()

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(db) } }

    @AfterAll
    fun close() = db.close()

    private val circleActions = setOf(
        Action.ViewCircle, Action.ViewMembers, Action.UpdateCircle, Action.DissolveCircle, Action.LeaveCircle, Action.InviteMember,
        Action.RevokeInvitation, Action.ConfirmMember, Action.RemoveMember, Action.ChangeMemberRole, Action.TransferOwnership, Action.StartDirectConversation,
        // Phase 12: the location grant is a row, so consent cases run from rows too (docs/adr/0038).
        Action.ViewLocation,
        // Phase 14: so is the trip share, and the trip it names (docs/adr/0043).
        Action.ViewTrip
    )

    private fun applicable(c: AuthorizationGolden.Case): Boolean {
        val ctx = c.context
        val circle = ctx.circle ?: return false
        if (c.action !in circleActions) return false
        if (ctx.drivingGrant != null || ctx.conversation != null || ctx.conversationMembership != null) return false
        if (ctx.locationGrant != null && c.action != Action.ViewLocation) return false
        // A trip share is only ever loaded for a trip resource. A case that hands one to another
        // action would reproduce as a null here and pass without testing anything, so it is skipped
        // by shape rather than passed for free.
        if (ctx.tripGrant != null && c.resource !is Resource.TripResource) return false
        // Planner rows arrive in Phase 15 checkpoint B. Until this test writes them, a case whose
        // context carries planner facts would reproduce as nulls here and pass without testing
        // anything — so it is skipped by shape, and the skip test below names why.
        if (ctx.gathering != null || ctx.attendee != null || ctx.gatheringGrant != null) return false
        if (c.resource is Resource.ConversationResource || c.resource is Resource.SafetyResource) return false
        if (c.resource.circleId != circle.id) return false
        ctx.subjectMembership?.let { if (it.accountId != c.subject || it.circleId != circle.id) return false }
        val target = (c.resource as? Resource.MemberResource)?.accountId
            ?: (c.resource as? Resource.TripResource)?.traveller
        ctx.targetMembership?.let { if (it.circleId != circle.id || (target != null && it.accountId != target)) return false }
        if (target == null && ctx.targetMembership != null) return false
        return true
    }

    /** Golden ids are readable names; the tables need UUIDs and accounts. One fresh mapping per case. */
    private class Ids {
        private val accounts = mutableMapOf<AccountId, UUID>()
        private val circles = mutableMapOf<CircleId, UUID>()
        private val trips = mutableMapOf<com.cirava.app.domain.navigation.TripId, UUID>()
        fun account(id: AccountId) = accounts.getOrPut(id) { UUID.randomUUID() }
        fun circle(id: CircleId) = circles.getOrPut(id) { UUID.randomUUID() }
        fun trip(id: com.cirava.app.domain.navigation.TripId) = trips.getOrPut(id) { UUID.randomUUID() }
    }

    /** A live trip of [traveller]: enough of a row for the share to reference and the rule to name. */
    private fun Tx.trip(id: UUID, traveller: UUID) {
        TripStore.upsertTrip(this, TripRow(
            id = com.cirava.app.domain.navigation.TripId(id.toString()),
            accountId = AccountId(traveller.toString()),
            state = com.cirava.app.domain.navigation.TripState.Active,
            mode = com.cirava.app.domain.navigation.TravelMode.Drive,
            destinationLabel = "somewhere",
            startedAt = Instant.parse("2026-01-01T00:00:00Z"),
            updatedAt = Instant.parse("2026-01-01T00:00:00Z")
        ))
    }

    private fun Tx.account(id: UUID) {
        execute("INSERT INTO accounts (id, email, email_verified_at, state, created_at, updated_at) VALUES (?, ?, now(), 'active', now(), now())", id, "$id@example.com")
    }

    @Test
    fun `every circle golden case decides identically when the context is built from rows`() = runBlocking {
        val cases = AuthorizationGolden.cases.filter(::applicable)
        assertTrue(cases.size >= 30, "expected the circle rules of the table to apply, got ${cases.size}")
        assertEquals(circleActions, cases.map { it.action }.toSet(), "every circle action reaches the server-side check")

        val failures = mutableListOf<String>()
        for (c in cases) {
            val ids = Ids()
            val circle = c.context.circle!!
            val circleUuid = ids.circle(circle.id)
            val decision = db.transaction { tx ->
                // Accounts for everyone the case mentions, then the circle as recorded, then its memberships.
                val everyone = listOfNotNull(c.subject, circle.createdBy, c.context.subjectMembership?.accountId, c.context.targetMembership?.accountId,
                    (c.resource as? Resource.MemberResource)?.accountId, (c.resource as? Resource.TripResource)?.traveller,
                    (c.resource as? Resource.InvitationResource)?.inviter).distinct()
                everyone.forEach { tx.account(ids.account(it)) }
                CircleStore.insertCircle(tx, circle.copy(id = CircleId(circleUuid.toString()), createdBy = AccountId(ids.account(circle.createdBy).toString())))
                listOfNotNull(c.context.subjectMembership, c.context.targetMembership).distinct().forEach { m ->
                    CircleStore.upsertMembership(tx, m.copy(circleId = CircleId(circleUuid.toString()), accountId = AccountId(ids.account(m.accountId).toString())))
                }
                // The consent row, in whatever circle the case put it (a foreign circle gets its own row so the FK holds).
                c.context.locationGrant?.let { g ->
                    listOf(g.granter, g.recipient).forEach { if (it !in everyone) tx.account(ids.account(it)) }
                    val grantCircle = if (g.circleId == circle.id) circleUuid else ids.circle(g.circleId).also { other ->
                        CircleStore.insertCircle(tx, circle.copy(id = CircleId(other.toString()), createdBy = AccountId(ids.account(circle.createdBy).toString())))
                    }
                    com.cirava.backend.location.LocationStore.insertGrant(tx, g.copy(
                        id = com.cirava.app.domain.location.share.GrantId(UUID.randomUUID().toString()), circleId = CircleId(grantCircle.toString()),
                        granter = AccountId(ids.account(g.granter).toString()), recipient = AccountId(ids.account(g.recipient).toString())
                    ))
                }
                // The trip itself, then its share in whatever circle the case put it. A share for one of
                // the traveller's *other* trips gets that other trip's row, so the id the evaluator
                // compares is a real distinct row and not a coincidence of the fixture.
                (c.resource as? Resource.TripResource)?.let { r -> tx.trip(ids.trip(r.tripId), ids.account(r.traveller)) }
                c.context.tripGrant?.let { g ->
                    if (g.granter !in everyone) tx.account(ids.account(g.granter))
                    val shareCircle = if (g.circleId == circle.id) circleUuid else ids.circle(g.circleId).also { other ->
                        CircleStore.insertCircle(tx, circle.copy(id = CircleId(other.toString()), createdBy = AccountId(ids.account(circle.createdBy).toString())))
                    }
                    tx.trip(ids.trip(g.tripId), ids.account(g.granter))
                    TripStore.insertShare(tx, g.copy(
                        id = com.cirava.app.domain.navigation.TripGrantId(UUID.randomUUID().toString()),
                        circleId = CircleId(shareCircle.toString()),
                        tripId = com.cirava.app.domain.navigation.TripId(ids.trip(g.tripId).toString()),
                        granter = AccountId(ids.account(g.granter).toString())
                    ))
                }
                val resource: Resource = when (val r = c.resource) {
                    is Resource.CircleResource -> Resource.CircleResource(CircleId(circleUuid.toString()))
                    is Resource.MemberResource -> Resource.MemberResource(CircleId(circleUuid.toString()), AccountId(ids.account(r.accountId).toString()))
                    is Resource.TripResource -> Resource.TripResource(
                        CircleId(circleUuid.toString()), AccountId(ids.account(r.traveller).toString()),
                        com.cirava.app.domain.navigation.TripId(ids.trip(r.tripId).toString())
                    )
                    is Resource.InvitationResource -> Resource.InvitationResource(CircleId(circleUuid.toString()), InvitationId(UUID.randomUUID().toString()), AccountId(ids.account(r.inviter).toString()))
                    else -> error("filtered")
                }
                val subject = ids.account(c.subject)
                val target = ((resource as? Resource.MemberResource)?.accountId ?: (resource as? Resource.TripResource)?.traveller)
                    ?.let { UUID.fromString(it.value) }
                val trip = (resource as? Resource.TripResource)?.let { UUID.fromString(it.tripId.value) }
                val context = CircleAuthority.context(tx, circleUuid, subject, target, c.context.now, trip)!!
                val served = PermissionEvaluator.evaluate(AccountId(subject.toString()), c.action, resource, context)
                val viaAuthority = CircleAuthority.authorize(tx, subject, c.action, resource, c.context.now)
                served to viaAuthority
            }
            val (served, viaAuthority) = decision
            if (served != c.expected) failures += "${c.name}: expected ${c.expected}, server decided $served"
            val authorityAllowed = viaAuthority is com.cirava.app.domain.circle.CircleOutcome.Ok
            if (authorityAllowed != (c.expected is Decision.Allowed)) failures += "${c.name}: authorize() disagrees with the decision"
        }
        assertTrue(failures.isEmpty(), "server/app divergence:\n" + failures.joinToString("\n"))
    }

    @Test
    fun `the skipped cases are exactly the malformed-context and grant cases`() {
        val skipped = AuthorizationGolden.cases.filterNot(::applicable)
        for (c in skipped) {
            val ctx = c.context
            val shapeOnly = ctx.circle == null || c.resource.circleId != ctx.circle?.id ||
                ctx.subjectMembership?.let { it.accountId != c.subject || it.circleId != ctx.circle?.id } == true ||
                ctx.targetMembership?.let { it.circleId != ctx.circle?.id } == true ||
                ((c.resource as? Resource.MemberResource) == null && ctx.targetMembership != null)
            val otherPhase = (ctx.locationGrant != null && c.action != Action.ViewLocation) ||
                (ctx.tripGrant != null && c.resource !is Resource.TripResource) ||
                ctx.gathering != null || ctx.attendee != null || ctx.gatheringGrant != null ||
                ctx.drivingGrant != null || ctx.conversation != null || ctx.conversationMembership != null ||
                c.resource is Resource.ConversationResource || c.resource is Resource.SafetyResource || c.action !in circleActions
            assertTrue(shapeOnly || otherPhase, "unexpectedly skipped: ${c.name}")
        }
    }
}
