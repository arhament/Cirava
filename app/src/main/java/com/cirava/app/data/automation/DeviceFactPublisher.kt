package com.cirava.app.data.automation

import com.cirava.app.domain.activity.ActivityFact
import com.cirava.app.domain.activity.ActivityFacts
import com.cirava.app.domain.activity.ActivityTransition
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Carries this phone's own observations to the server, so the five device-observed triggers can
 * actually fire.
 *
 * ### Why this class exists
 *
 * `EntersPlace`, `LeavesPlace`, `StartsDriving`, `StopsDriving` and `BecomesActivity` were modelled,
 * serialisable, matched by `AutomationEngine`, accepted at the API, offered nowhere in the builder —
 * and **no fact of theirs was ever published**. `LocationCloudService` has computed activity
 * transitions since Phase 17 and exposed them as `transitions: SharedFlow<ActivityTransition>` with
 * no consumer in `src/main` at all: a producer whose only subscriber was a test, which is the mirror
 * of the "engine with no producer" defect this project has hit repeatedly. This is the missing half.
 *
 * ### What it does not do
 *
 * It does not decide what a fact means. The server owns that: which rules match, whether their owner
 * still has the consent the action needs, and whether this rule already ran for this fact. This class
 * observes and reports, which is the only part a device can be authoritative about.
 *
 * It does not choose which circles hear a fact either — it has no `circleId` to send. The server
 * expands over the subject's Active memberships, because membership is its authority.
 *
 * ### Cost
 *
 * Nothing polls. Both sources are event-driven: the classifier's hysteresis is what keeps transitions
 * rare (it exists so a rule cannot fire per location sample), and a fact costs one small POST on a
 * connection the app already keeps. A phone that observes nothing sends nothing.
 */
@Singleton
class DeviceFactPublisher @Inject constructor(
    private val identity: IdentityRepository,
    private val facts: DeviceFactGateway,
    private val scope: CoroutineScope
) {
    private val log = LoggerFactory.getLogger(DeviceFactPublisher::class.java)
    private var job: Job? = null

    /**
     * Starts carrying [activityTransitions] and [placeTransitions] to the server.
     *
     * Both are passed in rather than injected so that the one thing this class must not do — hold a
     * reference to `LocationCloudService` and reach into it — stays impossible. The caller wires the
     * flows; the wiring is visible in one place in `CiravaApplication`.
     */
    fun start(activityTransitions: Flow<ActivityTransition>, placeTransitions: Flow<PlaceTransition>) {
        if (job != null) return
        job = scope.launch {
            // The stored session settles before anything reacts, for the reason `MessagingService`
            // and `CircleSync` both record: `sessionState` begins at a placeholder, and a fact
            // published for "nobody" is a fact addressed to no account.
            identity.awaitSessionState()
            launch { activityTransitions.collect { publishActivity(it) } }
            launch { placeTransitions.collect { publishPlace(it) } }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private fun me(): AccountId? = (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId

    private suspend fun publishActivity(transition: ActivityTransition) {
        val me = me() ?: return
        // One transition can mean two sentences to a rule author -- "started walking" and "stopped
        // driving" -- and `ActivityFacts` already knows which. Each gets its own fact id, because the
        // execution primary key is per fact and two meanings must not collide into one.
        val base = factId(transition.at.toEpochMilli(), transition.from.name + "-" + transition.to.name)
        listOfNotNull(
            ActivityFacts.of(transition, me, circleId = null, factId = "$base:to"),
            ActivityFacts.endedDriving(transition, me, circleId = null, factId = "$base:from")
        ).forEach { send(it) }
    }

    private suspend fun publishPlace(transition: PlaceTransition) {
        val me = me() ?: return
        send(
            ActivityFact(
                factId = factId(transition.at.toEpochMilli(), transition.placeId + "-" + transition.kind.name),
                kind = transition.kind.factKind,
                subject = me,
                circleId = null,
                at = transition.at,
                // The place's id, never its coordinate. That distinction is the whole privacy claim
                // of a place rule: the server learns that Mum reached a place she named, not where it is.
                referenceId = transition.placeId
            )
        )
    }

    private suspend fun send(fact: ActivityFact) {
        when (val outcome = facts.publish(fact)) {
            is DeviceFactGateway.Result.Published ->
                log.info("fact.published kind={} executed={}", fact.kind, outcome.executed)
            // Dropped on purpose, and this is the one design decision worth defending. A fact is a
            // statement about a moment; replaying it from a queue an hour later would fire "tell me
            // when Dad gets home" long after he arrived, and the person reading that notification
            // cannot tell it is stale. Not firing is the lesser failure, and `PlaceLeft`/`PlaceEntered`
            // will be observed again on the next crossing.
            DeviceFactGateway.Result.Offline ->
                log.info("fact.dropped_offline kind={}", fact.kind)
            is DeviceFactGateway.Result.Refused ->
                log.info("fact.refused kind={} reason={}", fact.kind, outcome.reason)
        }
    }

    private fun factId(epochMillis: Long, discriminator: String): String =
        "device:$epochMillis:${UUID.nameUUIDFromBytes(discriminator.toByteArray())}"
}

/** Entering or leaving a place this phone holds, as the evaluator concluded it. */
data class PlaceTransition(
    val placeId: String,
    val kind: Kind,
    val at: java.time.Instant
) {
    enum class Kind(val factKind: com.cirava.app.domain.activity.FactKind) {
        Entered(com.cirava.app.domain.activity.FactKind.PlaceEntered),
        Left(com.cirava.app.domain.activity.FactKind.PlaceLeft)
    }
}

/** The one call this needs from a backend, kept separate so the publisher can be tested without one. */
interface DeviceFactGateway {
    suspend fun publish(fact: ActivityFact): Result

    sealed interface Result {
        data class Published(val executed: Int) : Result
        data object Offline : Result
        data class Refused(val reason: String) : Result
    }
}
