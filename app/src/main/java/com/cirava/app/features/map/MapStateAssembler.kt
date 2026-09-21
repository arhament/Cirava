package com.cirava.app.features.map

import com.cirava.app.data.location.cloud.CircleLocations
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.location.cloud.LocationPublicationState
import com.cirava.app.domain.map.CameraMode
import com.cirava.app.domain.map.MapAvailability
import com.cirava.app.domain.map.MapCameraPolicy
import com.cirava.app.domain.map.MapPresenter
import com.cirava.app.domain.map.MemberLocation
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceStoreStatus

/**
 * Everything the map screen shows, assembled from sources that already decided the
 * truth: the Phase 5 presenter for this device, the place repository (visibility
 * applied), the Phase 12 cache of what the server said this person may see, and the
 * person's own choices (scope, camera, selection). Pure — the ViewModel only wires
 * flows into [assemble] — so the rules below are tested without Android:
 *
 * - a member is drawn only through [MapPresenter] (Allowed + coordinate + not stale);
 * - scoping to a circle keeps only the people the server listed *for that circle*, so a
 *   grant given in another circle never leaks into this one's view;
 * - everyone in scope who is not drawn is listed with a reason ([MapPresenter.hidden]);
 * - a problem reaching the server dates the picture instead of erasing it;
 * - the camera follows [MapCameraPolicy], never the arrival of data.
 */
object MapStateAssembler {

    data class Inputs(
        val subject: AccountId?,
        val availability: MapAvailability,
        val storeStatus: PlaceStoreStatus,
        val own: LocationPresentationModel,
        val publication: LocationPublicationState,
        val hasBackend: Boolean,
        val places: List<Place>,
        val members: List<MemberLocation>,
        val circles: List<Circle>,
        val circleData: Map<CircleId, CircleLocations>,
        val scope: MapScope,
        val cameraMode: CameraMode,
        val mapLoaded: Boolean,
        val selectedMarkerId: String?,
        val pickTarget: PickTarget?
    )

    fun assemble(i: Inputs): MapScreenState {
        val choices = i.circles.map { CircleChoice(it.id, it.displayName) }
        // A scope naming a circle the person is no longer in falls back to everyone.
        val scope = (i.scope as? MapScope.Circle)?.takeIf { s -> choices.any { it.id == s.id } } ?: MapScope.Everyone
        val inScope: Map<CircleId, CircleLocations> = when (scope) {
            MapScope.Everyone -> i.circleData
            is MapScope.Circle -> i.circleData.filterKeys { it == scope.id }
        }
        val members = when (scope) {
            MapScope.Everyone -> i.members
            is MapScope.Circle -> {
                val listed = inScope.values.flatMap { it.visible.keys }.toSet()
                i.members.filter { it.account in listed }
            }
        }
        val markers = MapPresenter.markers(i.own, i.places, members)
        val unavailable = inScope.values.flatMap { c -> c.unavailable.map { it.account to it.reason } }
            .filter { (account, _) -> account != i.subject }
            .distinctBy { it.first }
        val hidden = MapPresenter.hidden(members, unavailable)
        val note = note(inScope, hasCircles = choices.isNotEmpty() && i.hasBackend)
        return MapScreenState(
            availability = i.availability,
            storeStatus = i.storeStatus,
            own = i.own,
            publication = i.publication,
            hasBackend = i.hasBackend,
            circles = choices,
            scope = scope,
            markers = markers,
            hidden = hidden,
            note = note,
            cameraMode = i.cameraMode,
            camera = MapCameraPolicy.target(i.cameraMode, i.own, markers, i.places),
            mapLoaded = i.mapLoaded,
            selectedMarkerId = i.selectedMarkerId?.takeIf { id -> markers.any { it.id == id } },
            pickTarget = i.pickTarget
        )
    }

    /**
     * Something to say about how current the picture is: the latest failure to confirm
     * it (with the oldest confirmation in scope, the honest date of what is shown), or
     * "not confirmed yet" while circles exist but nothing has been fetched. Silence when
     * everything is confirmed and nothing failed.
     */
    private fun note(inScope: Map<CircleId, CircleLocations>, hasCircles: Boolean): ConfirmationNote? {
        if (!hasCircles) return null
        val problem = inScope.values.firstNotNullOfOrNull { it.problem }
        val oldest = inScope.values.mapNotNull { it.confirmedAt }.minOrNull()
        val unconfirmed = inScope.isEmpty() || inScope.values.any { it.confirmedAt == null }
        return when {
            problem != null -> ConfirmationNote(oldest, problem)
            unconfirmed -> ConfirmationNote(null, null)
            else -> null
        }
    }
}
