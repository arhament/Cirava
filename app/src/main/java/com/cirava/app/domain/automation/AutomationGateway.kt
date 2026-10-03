package com.cirava.app.domain.automation

import java.time.Instant

/**
 * The server, as the automation feature needs it (docs/adr/0046).
 *
 * A port rather than a direct Ktor dependency for the reason every other Cirava feature has one: the
 * view model is testable without a network, and a build with no backend configured gets
 * [AutomationSync.Unavailable] rather than a crash or a lie.
 *
 * Rules live **only** on the server. That is a deliberate asymmetry with messaging and safety, which
 * keep an encrypted local record: a rule is not content somebody would lose, it is a setting, and the
 * server is the only place it can be evaluated for a circle anyway. What *is* kept locally is the
 * pending state of a write — see [AutomationSync].
 */
interface AutomationGateway {

    suspend fun mine(): AutomationSync<List<AutomationRule>>

    suspend fun inCircle(circleId: String): AutomationSync<List<AutomationRule>>

    /**
     * Creates a rule. [id] is the client's own, so a retry after a lost response is the same rule
     * rather than a second one — the server answers from what it already has.
     */
    suspend fun create(id: String, draft: AutomationDraft): AutomationSync<AutomationRule>

    /** [ifVersion] is the version the editor read. A stale edit is refused, never merged. */
    suspend fun update(id: String, ifVersion: Int, draft: AutomationDraft): AutomationSync<AutomationRule>

    suspend fun setEnabled(id: String, enabled: Boolean): AutomationSync<AutomationRule>

    suspend fun delete(id: String): AutomationSync<Unit>

    suspend fun executions(id: String): AutomationSync<List<AutomationRun>>
}

/**
 * What came back. Deliberately not a plain `Result`: "offline" and "refused" lead to different
 * sentences and different buttons, and collapsing them is how an app ends up telling somebody their
 * rule was rejected when the lift simply had no signal.
 */
sealed interface AutomationSync<out T> {
    data class Ok<T>(val value: T) : AutomationSync<T>

    /** No route to the service. Nothing changed, and saying so is the whole message. */
    data object Offline : AutomationSync<Nothing>

    /** This build has no backend configured at all. */
    data object Unavailable : AutomationSync<Nothing>

    /** The server refused, with a reason code the UI turns into a sentence. */
    data class Refused(val reason: String) : AutomationSync<Nothing>

    /** The session ended; the gate is about to route away. */
    data object SignedOut : AutomationSync<Nothing>
}

/**
 * A rule as the app holds it: the typed rule, plus the server's own facts about it.
 *
 * The rule itself is the shared [Automation], so the summary the builder previews and the sentence a
 * list row shows come from one generator.
 */
data class AutomationRule(val rule: Automation, val enabled: Boolean, val version: Int, val updatedAt: Instant)

/** What the person is building, before it has an id or a version. */
data class AutomationDraft(
    val circleId: String?,
    val subjectId: String?,
    val trigger: AutomationTrigger,
    val conditions: List<AutomationCondition> = emptyList(),
    val action: AutomationAction,
    val cooldownSeconds: Long? = null
)

/** One thing a rule did, or deliberately did not do. A refusal is a record, never a silence. */
data class AutomationRun(
    val automationId: String,
    val version: Int,
    val factId: String,
    /** "Executed", "Denied", or the engine's own skip reason. */
    val outcome: String,
    val depth: Int,
    val at: Instant
)
