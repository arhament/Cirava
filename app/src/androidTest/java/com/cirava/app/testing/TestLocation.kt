package com.cirava.app.testing

import android.content.Context
import com.cirava.app.data.location.AndroidLocationDataSource
import com.cirava.app.data.location.DeviceLocationRepository
import com.cirava.app.data.location.LocalLocationShareRepository
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.location.SamplingPolicy
import com.cirava.app.domain.location.TimestampPolicy
import com.cirava.app.domain.location.share.LocationSharingService
import com.cirava.app.features.location.LocationViewModel
import com.cirava.app.features.location.OwnLocationPresenter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.time.Clock

/**
 * The real location stack on real hardware: the Android data source, the engine
 * repository and the ViewModel. Nothing is faked below the identity boundary, so a
 * test that sees a position saw one the platform produced.
 */
object TestLocation {

    class Stack(
        val dataSource: AndroidLocationDataSource,
        val repository: DeviceLocationRepository,
        val presenter: OwnLocationPresenter,
        val viewModel: LocationViewModel
    )

    fun stack(
        context: Context,
        identity: IdentityRepository,
        clock: Clock,
        circles: CircleRepository,
        grants: LocalLocationShareRepository
    ): Stack {
        val dataSource = AndroidLocationDataSource(context.applicationContext, clock, TimestampPolicy.InitialDefaults)
        val repository = DeviceLocationRepository(dataSource, SamplingPolicy.InitialDefaults, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        val presenter = OwnLocationPresenter(repository, FreshnessPolicy.InitialDefaults, clock)
        val viewModel = LocationViewModel(
            identity = identity,
            repository = repository,
            presenter = presenter,
            sharing = LocationSharingService(circles, grants, clock)
        )
        return Stack(dataSource, repository, presenter, viewModel)
    }
}
