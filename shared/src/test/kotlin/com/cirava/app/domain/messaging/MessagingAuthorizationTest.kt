package com.cirava.app.domain.messaging

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.AuthorizationContext
import com.cirava.app.domain.permission.Basis
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.DenialReason
import com.cirava.app.domain.permission.PermissionEvaluator
import com.cirava.app.domain.permission.Resource
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

/**
 * The conversation rules of the one evaluator (docs/adr/0028): decided on conversation
 * membership before the circle gate, held to the circle for circle conversations, never
 * to a role; and the guarantee that a nullable circle widened nothing for anyone else.
 */
class MessagingAuthorizationTest {

    private val now = Instant.parse("2026-09-17T12:00:00Z")
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val owner = AccountId("acct_owner")
    private val circleId = CircleId("c1")
    private val circle = Circle(circleId, "Family", CircleKind.Permanent, owner, now.minusSeconds(3600))
    private val direct = Conversation(ConversationId("d1"), ConversationKind.Direct, null, me, now)
    private val circleConv = Conversation(ConversationId("cc1"), ConversationKind.Circle, circleId, owner, now)

    private fun membership(account: AccountId, role: Role = Role.Member, state: MembershipState = MembershipState.Active) =
        Membership(circleId, account, role, state, now.minusSeconds(60), now.minusSeconds(60))

    private fun convMembership(c: Conversation, account: AccountId, state: ConversationMembershipState = ConversationMembershipState.Active) =
        ConversationMembership(c.id, account, state, now.minusSeconds(60), if (state.isTerminal) now.minusSeconds(1) else null)

    /**
     * The resource an action is decided on. Since Phase 16 an action *on a message* names the
     * message and its sender so the rule can check ownership itself (docs/adr/0045); whole-
     * conversation actions still name the conversation. Here the sender is the subject, so every
     * case below keeps asking what it asked before: what a participant may do to their **own**
     * message. The not-the-sender cases live in the golden table.
     */
    private fun resourceFor(action: Action, c: Conversation, subject: AccountId): Resource =
        if (action == Action.EditOwnMessage || action == Action.DeleteOwnMessage || action == Action.ReactToMessage) {
            Resource.MessageResource(c.id, c.circleId, MessageId("msg_1"), subject)
        } else {
            Resource.ConversationResource(c.id, c.circleId)
        }

    private fun decide(action: Action, c: Conversation, circle: Circle?, circleMembership: Membership?, conversationMembership: ConversationMembership?, subject: AccountId = me) =
        PermissionEvaluator.evaluate(
            subject, action, resourceFor(action, c, subject),
            AuthorizationContext(circle = circle, subjectMembership = circleMembership, now = now, conversation = c, conversationMembership = conversationMembership)
        )

    private val conversationActions = listOf(Action.ViewConversation, Action.SendMessage, Action.LeaveConversation, Action.EditOwnMessage, Action.DeleteOwnMessage, Action.ReactToMessage)

    // ---- direct --------------------------------------------------------------------------------

    @Test
    fun `a direct conversation is open to its two active participants and to nobody else, whatever their role anywhere`() {
        conversationActions.forEach { action ->
            assertEquals(action.name, Decision.Allowed(Basis.ConversationMember), decide(action, direct, null, null, convMembership(direct, me)))
            assertEquals(action.name, Decision.Allowed(Basis.ConversationMember), decide(action, direct, null, null, convMembership(direct, sara), subject = sara))
            // Not a participant: no membership at all — even the owner of every circle these two share.
            assertEquals(action.name, Decision.Denied(DenialReason.NotAConversationMember), decide(action, direct, circle, membership(owner, Role.Owner), null, subject = owner))
            // A membership record for somebody else does not open it.
            assertEquals(action.name, Decision.Denied(DenialReason.ResourceMismatch), decide(action, direct, null, null, convMembership(direct, sara)))
        }
    }

    @Test
    fun `a participant who left or was removed loses a direct conversation at once`() {
        listOf(ConversationMembershipState.Left, ConversationMembershipState.Removed).forEach { state ->
            conversationActions.forEach { action ->
                assertEquals("$action/$state", Decision.Denied(DenialReason.ConversationMembershipEnded), decide(action, direct, null, null, convMembership(direct, me, state)))
            }
        }
    }

    @Test
    fun `a closed direct conversation can still be left but nothing else`() {
        val closed = direct.copy(lifecycle = ConversationLifecycle.Closed(now))
        assertEquals(Decision.Allowed(Basis.ConversationMember), decide(Action.LeaveConversation, closed, null, null, convMembership(closed, me)))
        listOf(Action.ViewConversation, Action.SendMessage, Action.ReactToMessage).forEach { action ->
            assertEquals(action.name, Decision.Denied(DenialReason.ConversationClosed), decide(action, closed, null, null, convMembership(closed, me)))
        }
    }

    // ---- circle --------------------------------------------------------------------------------

    @Test
    fun `a circle conversation needs an active conversation membership AND an active circle membership of a living circle`() {
        val mine = convMembership(circleConv, me)
        assertEquals(Decision.Allowed(Basis.ConversationMember), decide(Action.ViewConversation, circleConv, circle, membership(me), mine))
        assertEquals(Decision.Allowed(Basis.ConversationMember), decide(Action.SendMessage, circleConv, circle, membership(me, Role.Admin), mine))
        // Circle membership ended: denied even though the conversation record is still Active (cache lag).
        assertEquals(Decision.Denied(DenialReason.MembershipNotActive), decide(Action.ViewConversation, circleConv, circle, membership(me, state = MembershipState.Removed), mine))
        assertEquals(Decision.Denied(DenialReason.MembershipNotActive), decide(Action.ViewConversation, circleConv, circle, membership(me, state = MembershipState.Left), mine))
        assertEquals(Decision.Denied(DenialReason.MembershipNotActive), decide(Action.ViewConversation, circleConv, circle, membership(me, state = MembershipState.Expired), mine))
        assertEquals(Decision.Denied(DenialReason.NotAMember), decide(Action.ViewConversation, circleConv, circle, null, mine))
        // Circle ended.
        assertEquals(Decision.Denied(DenialReason.CircleNotActive), decide(Action.ViewConversation, circleConv, circle.copy(lifecycle = CircleLifecycle.Dissolved), membership(me), mine))
        // Conversation membership ended: denied even though the circle membership is active (reconciliation lag the other way).
        assertEquals(Decision.Denied(DenialReason.ConversationMembershipEnded), decide(Action.ViewConversation, circleConv, circle, membership(me), convMembership(circleConv, me, ConversationMembershipState.Removed)))
        // No conversation membership: an active circle member who was never reconciled in is not in.
        assertEquals(Decision.Denied(DenialReason.NotAConversationMember), decide(Action.ViewConversation, circleConv, circle, membership(me), null))
        // The wrong circle in the context, or no circle at all, is a mismatch.
        assertEquals(Decision.Denied(DenialReason.ResourceMismatch), decide(Action.ViewConversation, circleConv, circle.copy(id = CircleId("other")), membership(me), mine))
        assertEquals(Decision.Denied(DenialReason.ResourceMismatch), decide(Action.ViewConversation, circleConv, null, membership(me), mine))
    }

    @Test
    fun `the circle owner and admins have no bypass into a conversation they are not in`() {
        listOf(Role.Owner, Role.Admin).forEach { role ->
            assertEquals(role.name, Decision.Denied(DenialReason.NotAConversationMember), decide(Action.ViewConversation, circleConv, circle, membership(owner, role), null, subject = owner))
            assertEquals(role.name, Decision.Denied(DenialReason.ConversationMembershipEnded), decide(Action.ViewConversation, circleConv, circle, membership(owner, role), convMembership(circleConv, owner, ConversationMembershipState.Removed), subject = owner))
        }
    }

    @Test
    fun `the resource must be the conversation the context describes`() {
        val other = circleConv.copy(id = ConversationId("cc2"))
        assertEquals(Decision.Denied(DenialReason.ResourceMismatch), decide(Action.ViewConversation, circleConv, circle, membership(me), convMembership(other, me)))
        assertEquals(Decision.Denied(DenialReason.ResourceMismatch), PermissionEvaluator.evaluate(
            me, Action.ViewConversation, Resource.ConversationResource(other.id, circleId),
            AuthorizationContext(circle, membership(me), now = now, conversation = circleConv, conversationMembership = convMembership(circleConv, me))
        ))
        // No conversation in the context at all.
        assertEquals(Decision.Denied(DenialReason.ResourceMismatch), PermissionEvaluator.evaluate(me, Action.ViewConversation, Resource.ConversationResource(direct.id, null), AuthorizationContext(null, null, now = now)))
        // A conversation action on a circle resource is a mismatch, never a circle-role answer — and a circle action on a conversation resource likewise.
        assertEquals(Decision.Denied(DenialReason.ResourceMismatch), PermissionEvaluator.evaluate(owner, Action.SendMessage, Resource.CircleResource(circleId), AuthorizationContext(circle, membership(owner, Role.Owner), now = now)))
        listOf(Action.ViewCircle, Action.ViewMembers, Action.UpdateCircle, Action.DissolveCircle, Action.InviteMember).forEach { action ->
            assertEquals(action.name, Decision.Denied(DenialReason.ResourceMismatch), PermissionEvaluator.evaluate(
                owner, action, Resource.ConversationResource(circleConv.id, circleId),
                AuthorizationContext(circle, membership(owner, Role.Owner), now = now, conversation = circleConv, conversationMembership = convMembership(circleConv, owner))
            ))
        }
    }

    // ---- starting a direct conversation --------------------------------------------------------

    @Test
    fun `starting a direct conversation is the ordinary gate plus an active target, role-blind`() {
        fun start(subject: AccountId, subjectMembership: Membership?, target: AccountId, targetMembership: Membership?, c: Circle = circle) =
            PermissionEvaluator.evaluate(subject, Action.StartDirectConversation, Resource.MemberResource(c.id, target), AuthorizationContext(c, subjectMembership, targetMembership, now))
        assertEquals(Decision.Allowed(Basis.ActiveMembership), start(me, membership(me), sara, membership(sara)))
        assertEquals(Decision.Allowed(Basis.ActiveMembership), start(me, membership(me), owner, membership(owner, Role.Owner)))
        assertEquals(Decision.Denied(DenialReason.TargetNotActiveMember), start(me, membership(me), sara, membership(sara, state = MembershipState.Pending)))
        assertEquals(Decision.Denied(DenialReason.TargetNotActiveMember), start(me, membership(me), sara, membership(sara, state = MembershipState.Removed)))
        assertEquals(Decision.Denied(DenialReason.TargetNotFound), start(me, membership(me), sara, null))
        assertEquals(Decision.Denied(DenialReason.CannotActOnSelf), start(me, membership(me), me, membership(me)))
        assertEquals(Decision.Denied(DenialReason.MembershipNotActive), start(me, membership(me, state = MembershipState.Left), sara, membership(sara)))
        assertEquals(Decision.Denied(DenialReason.CircleNotActive), start(me, membership(me), sara, membership(sara), circle.copy(lifecycle = CircleLifecycle.Dissolved)))
        // The owner gets exactly what a member gets: nothing more.
        assertEquals(Decision.Denied(DenialReason.TargetNotActiveMember), start(owner, membership(owner, Role.Owner), sara, membership(sara, state = MembershipState.Invited)))
    }

    // ---- nothing else widened --------------------------------------------------------------------

    @Test
    fun `a context without a circle denies every circle-gated action as a mismatch`() {
        val noCircle = AuthorizationContext(null, membership(me), now = now)
        listOf(Action.ViewCircle, Action.ViewMembers, Action.UpdateCircle, Action.DissolveCircle, Action.LeaveCircle, Action.InviteMember, Action.ConfirmMember).forEach { action ->
            assertEquals(action.name, Decision.Denied(DenialReason.ResourceMismatch), PermissionEvaluator.evaluate(me, action, Resource.CircleResource(circleId), noCircle))
        }
        assertEquals(Decision.Denied(DenialReason.ResourceMismatch), PermissionEvaluator.evaluate(me, Action.ViewLocation, Resource.MemberResource(circleId, sara), noCircle.copy(targetMembership = membership(sara))))
        assertEquals(Decision.Denied(DenialReason.ResourceMismatch), PermissionEvaluator.evaluate(me, Action.StartSafetySession, Resource.SafetyResource(circleId, me), noCircle))
        // The own-record safety rule still runs before any circle is consulted.
        assertEquals(Decision.Allowed(Basis.SafetySubject), PermissionEvaluator.evaluate(me, Action.CompleteSafetySession, Resource.SafetyResource(circleId, me), noCircle))
    }
}
