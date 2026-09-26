package com.cirava.app.domain.planner

import com.cirava.app.domain.circle.CircleId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Something in a circle's planner changed, somewhere else.
 *
 * The signal carries **what kind** and **which id**, and nothing more, because the frame
 * that produced it carries nothing more (docs/adr/0044). The reader fetches the object
 * through the ordinary authorized read, so a realtime message can never become a way past
 * a permission — which is also why this is a notification to go and look, not a payload.
 */
data class PlannerChange(val circleId: CircleId, val kind: String, val id: String)

/**
 * The planner's view of the realtime connection.
 *
 * Deliberately a *view* and not a connection: Cirava has one realtime stack (ADR 0039),
 * one socket, and one subscription per circle. This rides it rather than opening a second
 * one, which is the difference between a feature and a battery complaint.
 */
interface PlannerRealtime {
    val changes: Flow<PlannerChange>
}

/** No backend, no socket, no changes — and the planner's screens already say why. */
object NoPlannerRealtime : PlannerRealtime {
    override val changes: Flow<PlannerChange> = emptyFlow()
}
