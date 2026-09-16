package com.cirava.app.testing

import android.content.Context
import com.cirava.app.data.map.ManifestMapConfiguration
import com.cirava.app.data.place.KeystorePlaceRepository
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.map.MemberLocationSource
import com.cirava.app.domain.map.NoMemberLocations
import com.cirava.app.domain.place.PlaceService
import com.cirava.app.features.map.MapViewModel
import com.cirava.app.features.place.PlacesViewModel
import java.time.Clock

/**
 * The real map and place stack — manifest configuration, Keystore place repository,
 * service, ViewModels — wired by hand. [members] defaults to the production answer
 * (none); a test that proves the authorization rule supplies its own source, and the
 * marker it produces is labelled as test data by the account id it chooses.
 */
object TestMap {

    class Stack(
        val places: KeystorePlaceRepository,
        val service: PlaceService,
        val mapViewModel: MapViewModel,
        val placesViewModel: PlacesViewModel
    )

    fun stack(
        context: Context,
        identity: IdentityRepository,
        clock: Clock,
        location: TestLocation.Stack,
        members: MemberLocationSource = NoMemberLocations
    ): Stack {
        val repository = KeystorePlaceRepository(context.applicationContext)
        val service = PlaceService(repository, clock)
        val map = MapViewModel(
            identity = identity,
            configuration = ManifestMapConfiguration(context.applicationContext),
            location = location.presenter,
            placeRepository = repository,
            placeService = service,
            members = members
        )
        val places = PlacesViewModel(identity, repository, service)
        return Stack(repository, service, map, places)
    }
}
