package com.cirava.backend.trips

import com.cirava.app.domain.identity.AccountId

/**
 * Where a trip's arrival is told to whoever cares that the journey ended (Phase 18, 18-A).
 *
 * Exists so `TripService` does not have to know what safety is. The trip system is the authority on
 * whether somebody arrived; what that *means* — a check-in that can stop waiting, and later a
 * monitored journey that no longer needs watching — belongs to safety, and the two are connected in
 * one visible place in `Application` rather than by a reach across packages.
 *
 * Exactly the shape `AutomationFacts` already uses for the same problem, and for the same reason:
 * the alternative is a dependency edge that makes trips un-testable without safety.
 */
interface TripArrivals {
    suspend fun onTripArrived(subject: AccountId, tripId: String)

    /** The default. A deployment or a test without safety behaves exactly as it did before. */
    object None : TripArrivals {
        override suspend fun onTripArrived(subject: AccountId, tripId: String) = Unit
    }
}

/**
 * A [TripArrivals] that is handed out before the thing it delegates to exists.
 *
 * `TripService` is constructed before `SafetyService` in `Application`, so trips cannot be given
 * safety directly. This is the same answer `FactBus` gives to the identical ordering problem: hand
 * out the bus, connect it a few lines later, and keep both dependencies pointing one way.
 *
 * Until connected it does nothing, which is also the correct behaviour for a deployment that has no
 * safety service at all.
 */
class ArrivalBus : TripArrivals {
    @Volatile private var delegate: TripArrivals? = null
    fun connect(to: TripArrivals) { delegate = to }
    override suspend fun onTripArrived(subject: AccountId, tripId: String) {
        delegate?.onTripArrived(subject, tripId)
    }
}
