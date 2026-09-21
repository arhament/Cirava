package com.cirava.app.testing

import android.content.Context
import com.cirava.app.data.location.cloud.BackendEndpoint
import com.cirava.app.domain.location.cloud.BatteryBand
import com.cirava.app.data.location.cloud.ContinuousSharingController
import com.cirava.app.data.location.cloud.DeviceSituationSource
import com.cirava.app.data.location.cloud.ForegroundServiceLauncher
import com.cirava.app.data.location.cloud.LocationCloudService
import com.cirava.app.data.location.cloud.MemorySharingSettings
import com.cirava.app.data.location.cloud.RemoteLocationCacheStore
import com.cirava.app.data.location.cloud.RemoteLocationRepository
import com.cirava.app.domain.location.cloud.UploadSituation
import com.cirava.app.data.map.ManifestMapConfiguration
import com.cirava.app.data.place.KeystorePlaceRepository
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.map.MemberLocationSource
import com.cirava.app.domain.map.NoMemberLocations
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.domain.place.PlaceService
import com.cirava.app.features.map.MapViewModel
import com.cirava.app.features.place.PlacesViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import java.time.Clock
import java.util.Optional

/**
 * The real map and place stack — manifest configuration, Keystore place repository,
 * service, ViewModels — wired by hand, with a location cloud that has **no backend**
 * (`BackendEndpoint(null)`, no API): the honest shape of a build without a server, so
 * the map says nobody can share yet. [members] defaults to the production answer for
 * that shape (none); a test that proves the authorization rule supplies its own
 * source, and the marker it produces is labelled as test data by the account id it
 * chooses. The Phase 12 device tests build the stack *with* a backend.
 */
object TestMap {

    class Stack(
        val places: KeystorePlaceRepository,
        val service: PlaceService,
        val remote: RemoteLocationRepository,
        val mapViewModel: MapViewModel,
        val placesViewModel: PlacesViewModel
    )

    private class MemoryLocationCache : RemoteLocationCacheStore {
        private var bytes: ByteArray? = null
        override fun read() = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes }
        override fun clear() { bytes = null }
    }

    private class Online : DeviceSituationSource {
        override val networkAvailable: StateFlow<Boolean> = MutableStateFlow(true)
        override fun battery() = BatteryBand.Normal
        override fun powerSave() = false
        override fun situation(account: AccountId, precision: LocationPrecision, foreground: Boolean): Flow<UploadSituation> =
            flowOf(UploadSituation(precision, false, BatteryBand.Normal, false, false, true, true))
    }

    private class NoService : ForegroundServiceLauncher {
        override fun start() = false
        override fun stop() {}
    }

    /** No backend, so no access token to hand out: every call is "offline", which is what a build without a server is. */
    private object NoAccess : SessionAccess {
        override suspend fun <T> withAccess(call: suspend (Secret) -> ApiResult<T>): AccountOutcome<T> = AccountOutcome.Offline
    }

    fun stack(
        context: Context,
        identity: IdentityRepository,
        clock: Clock,
        location: TestLocation.Stack,
        circles: CircleRepository,
        members: MemberLocationSource = NoMemberLocations
    ): Stack {
        val repository = KeystorePlaceRepository(context.applicationContext)
        val service = PlaceService(repository, clock)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val remote = RemoteLocationRepository(MemoryLocationCache(), clock, scope)
        val foreground = AppForegroundState().apply { set(true) }
        val endpoint = BackendEndpoint(null)
        val cloud = LocationCloudService(
            identity, NoAccess, Optional.empty(), location.repository, circles, MemorySharingSettings(), Online(), foreground,
            remote, ContinuousSharingController(NoService(), foreground), endpoint, clock, scope
        )
        val map = MapViewModel(
            identity = identity,
            configuration = ManifestMapConfiguration(context.applicationContext),
            location = location.presenter,
            placeRepository = repository,
            placeService = service,
            members = members,
            remote = remote,
            cloud = cloud,
            circles = circles,
            backend = endpoint
        )
        val places = PlacesViewModel(identity, repository, service)
        return Stack(repository, service, remote, map, places)
    }
}
