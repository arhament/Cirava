package com.cirava.app.domain.notification

import com.cirava.app.domain.event.CiravaEvent
import com.cirava.app.domain.event.EventCategory
import com.cirava.app.domain.event.EventKind
import com.cirava.app.domain.event.EventPriority
import com.cirava.app.domain.messaging.ConversationId
import java.time.Instant
import java.time.ZoneId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

/** Why the policy decided what it decided. Shown in diagnostics, logged as codes, never as free text. */
enum class DecisionReason {
    CategoryMuted,
    Duplicate,
    Informational,
    AppInForeground,
    QuietPeriod,
    OverBudget,
    Deliver,

    /** Delivered past quiet hours and the budget because it is a safety alert (docs/adr/0022). */
    Urgent,

    /** The person muted this conversation on this phone (docs/adr/0030). */
    ConversationMuted,

    /** The person is looking at this conversation right now; the screen shows the message itself. */
    ConversationOpen
}

/**
 * The policy's answer. Every outcome carries its reason so "why did / didn't I get
 * this?" is always answerable.
 */
sealed interface NotificationDecision {
    val reason: DecisionReason

    /** Post a system notification now. [groupKey] folds it into a per-circle group. */
    data class DeliverNow(val groupKey: String?, override val reason: DecisionReason = DecisionReason.Deliver) : NotificationDecision

    /** Do not add a line; refresh the group summary only. Nothing is lost, it is folded. */
    data class Group(val groupKey: String, override val reason: DecisionReason) : NotificationDecision

    /** Hold until the quiet period ends. Flushed on the next evaluation or foreground; never by an alarm. */
    data class Defer(override val reason: DecisionReason) : NotificationDecision

    /** The person is looking at the app, or the event is only worth a line inside it. */
    data class InAppOnly(override val reason: DecisionReason) : NotificationDecision

    data class Suppress(override val reason: DecisionReason) : NotificationDecision
}

/**
 * Rolling counts of what was delivered, for deduplication and budgets. In memory,
 * process-lifetime, identifiers only.
 */
class DeliveryLedger(private val retain: Duration = 24.hours) {
    private data class Entry(val dedupKey: String, val groupKey: String?, val at: Instant)

    private val entries = ArrayDeque<Entry>()

    @Synchronized
    fun record(event: CiravaEvent, groupKey: String?, at: Instant) {
        entries.addLast(Entry(event.dedupKey, groupKey, at))
        val cutoff = at.minus(retain.toJavaDuration())
        while (entries.isNotEmpty() && entries.first().at.isBefore(cutoff)) entries.removeFirst()
    }

    @Synchronized
    fun deliveredSince(dedupKey: String, since: Instant): Boolean =
        entries.any { it.dedupKey == dedupKey && !it.at.isBefore(since) }

    @Synchronized
    fun countInGroupSince(groupKey: String, since: Instant): Int =
        entries.count { it.groupKey == groupKey && !it.at.isBefore(since) }
}

/**
 * How many routine notifications a circle may produce per window before further
 * ones are folded into its group summary.
 *
 * ## INITIAL POLICY DEFAULTS — SUBJECT TO TELEMETRY / UX VALIDATION
 * Nothing here is measured. Important and Urgent events bypass the budget.
 */
data class NotificationBudgetPolicy(
    val perGroupPerWindow: Int = 5,
    val window: Duration = 1.hours
) {
    init {
        require(perGroupPerWindow >= 1 && window > Duration.ZERO)
    }

    companion object {
        val InitialDefaults = NotificationBudgetPolicy()
    }
}

/** Everything the policy reads. Assembled by the service; the policy itself reads nothing else. */
data class PolicyContext(
    val preferences: NotificationPreferences,
    val now: Instant,
    val zone: ZoneId,
    val appInForeground: Boolean,
    val ledger: DeliveryLedger,
    val budget: NotificationBudgetPolicy = NotificationBudgetPolicy.InitialDefaults,
    val dedupWindow: Duration = DEDUP_WINDOW,
    /** Conversations the person muted on this phone. Read only for Messaging events. */
    val mutedConversations: Set<ConversationId> = emptySet(),
    /** The conversation on screen right now, if any. Read only for Messaging events. */
    val openConversation: ConversationId? = null
) {
    companion object {
        /** INITIAL POLICY DEFAULT — SUBJECT TO TELEMETRY / UX VALIDATION. */
        val DEDUP_WINDOW: Duration = 10.minutes
    }
}

/**
 * Pure and deterministic: same event, same context, same decision. The order of the
 * rules is the product's order of respect — the person's own switch first, then never
 * twice, then don't interrupt what they can already see, then their quiet time, then
 * their attention budget (docs/adr/0016).
 */
object NotificationPolicy {

    fun groupKey(event: CiravaEvent): String? = when (event.category) {
        EventCategory.Circle, EventCategory.Location, EventCategory.Driving -> "circle:${event.circleId!!.value}"
        // Safety stands apart from circle chatter, per circle, so a folded "3 updates" never hides an alert.
        // An alert or a request to an emergency contact has no circle, and stands alone. It was
        // `circleId!!` (found 2026-11-24): the first contact alert to reach a phone with Cirava in the
        // background would have thrown here instead of being shown.
        EventCategory.Safety -> event.circleId?.let { "safety:${it.value}" }
        EventCategory.Security -> null
        EventCategory.Messaging -> conversationOf(event)?.let { "conversation:${it.value}" }
        // Planner updates fold together per circle, so a busy evening of RSVPs is one line, not six.
        EventCategory.Planner -> event.circleId?.let { "planner:${it.value}" }
    }

    fun conversationOf(event: CiravaEvent): ConversationId? = when (val kind = event.kind) {
        is EventKind.MessageReceived -> kind.conversationId
        is EventKind.ConversationStarted -> kind.conversationId
        else -> null
    }

    fun decide(event: CiravaEvent, context: PolicyContext): NotificationDecision {
        if (!context.preferences.isEnabled(event.category, event.priority)) return NotificationDecision.Suppress(DecisionReason.CategoryMuted)

        // A muted conversation is the person's own choice for routine messages; nothing else is touched (docs/adr/0030).
        val conversation = conversationOf(event)
        if (event.category == EventCategory.Messaging && conversation != null && conversation in context.mutedConversations) {
            return NotificationDecision.Suppress(DecisionReason.ConversationMuted)
        }

        val dedupSince = context.now.minus(context.dedupWindow.toJavaDuration())
        if (context.ledger.deliveredSince(event.dedupKey, dedupSince)) return NotificationDecision.Suppress(DecisionReason.Duplicate)

        // The conversation on screen shows the message itself; a notification or a banner would only repeat it.
        if (event.category == EventCategory.Messaging && conversation != null && conversation == context.openConversation && context.appInForeground) {
            return NotificationDecision.Suppress(DecisionReason.ConversationOpen)
        }

        if (event.priority == EventPriority.Informational) return NotificationDecision.InAppOnly(DecisionReason.Informational)
        if (context.appInForeground) {
            // A person looking at the app already sees a session ending on the auth screen; a
            // banner there would only repeat it. Everything else becomes an in-app line.
            return if (event.category == EventCategory.Security) NotificationDecision.Suppress(DecisionReason.AppInForeground)
            else NotificationDecision.InAppOnly(DecisionReason.AppInForeground)
        }

        // Urgent: someone asked for help, or did not confirm. It crosses quiet hours and the
        // budget (docs/adr/0022); the switch and the dedup above still applied.
        if (event.priority == EventPriority.Urgent) return NotificationDecision.DeliverNow(groupKey(event), DecisionReason.Urgent)

        if (context.preferences.quiet.isActive(context.now, context.zone)) return NotificationDecision.Defer(DecisionReason.QuietPeriod)

        val group = groupKey(event)
        if (group != null && event.priority == EventPriority.Normal) {
            val since = context.now.minus(context.budget.window.toJavaDuration())
            if (context.ledger.countInGroupSince(group, since) >= context.budget.perGroupPerWindow) {
                return NotificationDecision.Group(group, DecisionReason.OverBudget)
            }
        }
        return NotificationDecision.DeliverNow(group)
    }
}
