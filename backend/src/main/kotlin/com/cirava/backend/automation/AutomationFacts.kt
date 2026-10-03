package com.cirava.backend.automation

import com.cirava.app.domain.activity.ActivityFact
import java.time.Duration

/**
 * Where something that happened becomes something the automation engine can see (docs/adr/0046).
 *
 * Checkpoint F built the engine and nothing fed it: the only caller of `AutomationService.onFact`
 * outside the tests was the scheduled pass, so every reactive trigger — a trip starting, a gathering
 * being cancelled — was a rule that could be written, saved, shown as enabled, and never fire. This
 * interface is the seam that closes that, and it exists as an interface for two reasons.
 *
 * The first is the dependency direction. `BackendAutomationActions` dispatches **into** the planner
 * and messaging services, so a planner that depended on `AutomationService` directly would close a
 * cycle. The second is that the services that emit facts have no business knowing whether automation
 * is configured at all: with [None] they carry on exactly as before.
 */
interface AutomationFacts {

    /**
     * Hands over one fact. Returns nothing, deliberately: an emitter must not branch on what a rule
     * did, because then the thing that happened would depend on somebody's automation.
     *
     * [untilSubject] is how long until the thing the fact is about happens — a gathering starting, a
     * trip arriving — measured by the emitter at the moment of emitting. It is what makes
     * `GatheringSoon(30 minutes)` mean thirty minutes rather than "any lead at all".
     */
    suspend fun publish(fact: ActivityFact, untilSubject: Duration? = null)

    /** A deployment with no automation service. Nothing is emitted and nothing fails. */
    object None : AutomationFacts {
        override suspend fun publish(fact: ActivityFact, untilSubject: Duration?) = Unit
    }
}

/**
 * The late-bound seam, resolved once at startup.
 *
 * The dependency genuinely runs both ways — the planner emits facts, and a rule's action creates a
 * task through the planner — so one end has to be connected after construction. A mutable field set
 * exactly once in `AppServices` is the smallest honest way to say that; the alternative is a
 * container, which would hide the cycle rather than state it.
 *
 * Unconnected it is a no-op, which is also what a `/health` probe before wiring would see, so a fact
 * emitted in that window is dropped rather than queued. That is correct: a fact is about a moment,
 * and replaying one later would act on something that has already stopped being true.
 */
class FactBus : AutomationFacts {

    @Volatile
    private var delegate: AutomationFacts? = null

    fun connect(to: AutomationFacts) {
        delegate = to
    }

    override suspend fun publish(fact: ActivityFact, untilSubject: Duration?) {
        delegate?.publish(fact, untilSubject)
    }
}
