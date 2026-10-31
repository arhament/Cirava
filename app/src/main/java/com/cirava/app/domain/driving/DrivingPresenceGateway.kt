package com.cirava.app.domain.driving

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import java.time.Instant

/** Somebody in a circle who lets it see their driving mode, as the server answered. */
data class MemberDriving(val accountId: AccountId, val active: Boolean, val since: Instant?)

/**
 * Driving mode across phones (2026-10-31).
 *
 * The share grant used to stay on the driver's phone, so the circle it named was never told anything.
 * This carries the person's own current state — the circle they chose and whether they are driving —
 * and reads a circle's. Nothing about where, how fast or how a drive went crosses it (ADR 0025).
 */
interface DrivingPresenceGateway {
    /** Replaces this person's presence. True only when the server accepted it. */
    suspend fun publish(circleId: CircleId?, active: Boolean, since: Instant?): Boolean

    /** The other members of [circleId] who share driving mode with it. Null when the server could not be asked. */
    suspend fun circle(circleId: CircleId): List<MemberDriving>?
}
