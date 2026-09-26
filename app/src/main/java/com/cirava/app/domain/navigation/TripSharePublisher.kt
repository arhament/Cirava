package com.cirava.app.domain.navigation

import com.cirava.app.domain.circle.CircleId

/**
 * Who is following a trip, and the whole of what Cirava does about it (docs/adr/0043).
 *
 * Pulled out of the view model so the promises can be tested rather than trusted:
 *
 * - **Nothing is shared by default.** The audience starts empty; a trip with no chosen
 *   circle sends nothing at all, and no call is made. The single exception is a trip to a
 *   gathering the traveller agreed to be seen on the way to, which is reported so that
 *   agreement can mean something — and even then no circle share is created, because who
 *   may look is decided by the gathering's own grant (docs/adr/0044).
 * - **A failure is never reported as success.** If the server refuses a share, the choice
 *   is rolled back, so the surface cannot tell someone their family can see them when
 *   nobody can.
 * - **A withdrawal is immediate, and only claimed when it happened.** Unchoosing a circle
 *   revokes on the server; if that call fails the circle stays chosen and the person is
 *   told, because a withdrawal that silently did not happen is the worst outcome here.
 * - **Progress goes only to circles that were actually told.** A report is never the thing
 *   that starts a share.
 */
class TripSharePublisher(private val gateway: TripSharingGateway) {

    private var chosen: Set<CircleId> = emptySet()
    private var told: Set<CircleId> = emptySet()
    private var onTheServer: Boolean = false

    /** The circles the person picked for this trip, shared or not yet. */
    val audience: Set<CircleId> get() = chosen

    /** The circles that have actually been told, which is what "being followed" means. */
    val sharedWith: Set<CircleId> get() = told

    val isSharing: Boolean get() = told.isNotEmpty()

    /** What the surface should say, if anything. Null means the thing the person asked for happened. */
    enum class Complaint { ShareFailed, RevokeFailed }

    /**
     * A meaningful trip event. A start opens the chosen shares; anything else is a progress
     * report to the circles already told. A terminal state ends the sharing, because the
     * server ends the shares — a viewer's screen closes rather than freezing on a last ETA.
     */
    suspend fun onEvent(event: TripEvent, trip: Trip, eta: EtaSnapshot?, progress: TripProgress?): Complaint? {
        if (event == TripEvent.Started) {
            val audience = chosen.toList()
            // A trip with no audience is normally not reported at all — there is nobody to report
            // it to, and uploading a journey nobody may see would be collection for its own sake.
            // A trip to a gathering is the one exception, and only because the traveller already
            // said yes to it: the destination carries a gathering id only where they turned on
            // "let them see you on the way", and the people who may then see it are decided by
            // that grant on the server, not by any circle audience here (docs/adr/0044).
            if (audience.isEmpty() && trip.destination.gatheringId == null) return null
            return when (gateway.start(trip, audience)) {
                is TripShareOutcome.Ok -> { told = audience.toSet(); onTheServer = true; null }
                is TripShareOutcome.Err -> { chosen = emptySet(); Complaint.ShareFailed }
            }
        }
        // Progress is reported when the server holds this trip, which is not the same as being
        // followed by a circle: a journey to a gathering has no circle audience and still owes
        // the people expecting them an honest ETA.
        if (!onTheServer) return null
        val reported = gateway.report(trip, eta, progress)
        if (trip.state.isTerminal) { told = emptySet(); onTheServer = false }
        return if (reported is TripShareOutcome.Err) Complaint.ShareFailed else null
    }

    /**
     * Chooses or unchooses one circle. Before the trip is live this only records the choice —
     * there is nothing to share yet. Once it is live the change is made on the server at once,
     * and a refusal rolls the choice back rather than leaving the two disagreeing.
     */
    suspend fun toggle(circleId: CircleId, liveTrip: Trip?): Complaint? {
        val wasChosen = circleId in chosen
        chosen = if (wasChosen) chosen - circleId else chosen + circleId
        val trip = liveTrip?.takeIf { it.state.isLive } ?: return null
        if (wasChosen) {
            if (circleId !in told) return null
            return when (gateway.revoke(trip.id, circleId)) {
                is TripShareOutcome.Ok -> { told = told - circleId; null }
                // The sharing is still on, so the choice must still look on.
                is TripShareOutcome.Err -> { chosen = chosen + circleId; Complaint.RevokeFailed }
            }
        }
        return when (gateway.start(trip, listOf(circleId))) {
            is TripShareOutcome.Ok -> { told = told + circleId; onTheServer = true; null }
            is TripShareOutcome.Err -> { chosen = chosen - circleId; Complaint.ShareFailed }
        }
    }

    /** A new trip starts from nobody, whatever the last one was shared with. */
    fun reset() {
        chosen = emptySet()
        told = emptySet()
        onTheServer = false
    }
}
