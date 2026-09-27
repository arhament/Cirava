package com.cirava.app.domain.safety

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId

/**
 * What the server knows about a circle's safety state right now.
 *
 * Both lists are bounded and this reader's own: the server has already decided what they may see,
 * so nothing here is filtered again on the phone.
 */
data class RemoteSafetyState(val sessions: List<SafetySession>, val alerts: List<SafetyAlert>)

/**
 * The boundary a backend fills in (docs/adr/0021, extended in docs/adr/0045).
 *
 * **This interface grew in Phase 16, and the reason is worth stating.** It had one method —
 * `publish` — which could carry an alert out and report a per-person status, and nothing else. That
 * was the right shape while there was no server: the only question was "did it leave the phone".
 *
 * It is the wrong shape for a synchronised feature. An acknowledgement is made on *somebody else's*
 * device, so a delivery boundary cannot bring it back; a subject with a flat battery has to be able
 * to learn on waking that three people saw their alert; and a phone that missed a realtime frame has
 * to be able to catch up. None of that is expressible as "publish and report". So it gained a read
 * and the acts that only a server can carry — and the change is written down here rather than
 * discovered later by somebody wondering why safety alone had no way home.
 *
 * What it deliberately still cannot do: escalate, contact anybody outside Cirava, or decide anything
 * about an emergency. Those need their own product and legal review, and Phase 16 does not open them.
 *
 * With no backend there is no implementation and nothing is bound. Every audience delivery then reads
 * [DeliveryStatus.AwaitingRemoteCapability] and every surface says so; nothing on the phone simulates
 * the other side.
 */
interface SafetySyncGateway {

    /** Asks the backend to carry [alert] to [recipients]; the answer per person is the only source of Sent/Delivered/Failed. */
    suspend fun publish(alert: SafetyAlert, recipients: Set<AccountId>): Map<AccountId, DeliveryStatus>

    /**
     * Records a session the subject started, so the audience can see it and the *server* can notice a
     * missed deadline. Until now only the subject's own device could notice, which meant a flat phone
     * meant nobody was told at all.
     *
     * Idempotent on the session's own id.
     */
    suspend fun publishSession(session: SafetySession): Boolean

    /** Records that the subject ended their own session: confirmed, or withdrawn. Idempotent. */
    suspend fun publishSessionEnd(session: SafetySession): Boolean

    /**
     * "I have seen this", sent for **this** device's account. The audience's act, and the only one
     * they have — and the only thing that may ever produce an acknowledgement on the subject's phone.
     */
    suspend fun acknowledge(alertId: SafetyAlertId): Boolean

    /** The subject says how their own alert ended. Theirs alone; the audience cannot. */
    suspend fun resolve(alertId: SafetyAlertId, resolution: SafetyAlertResolution): Boolean

    /**
     * What the server holds for this circle. The authoritative catch-up: a device that missed a frame,
     * or was off, learns everything it is entitled to by exactly this call.
     *
     * Null when the server could not be reached, which is different from an empty answer and must
     * stay so — "nothing is happening" and "I could not ask" are not the same thing to tell a family.
     */
    suspend fun state(circleId: CircleId): RemoteSafetyState?
}
