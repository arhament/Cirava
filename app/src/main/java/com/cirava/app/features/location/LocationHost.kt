package com.cirava.app.features.location

import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.location.share.Viewer
import kotlinx.coroutines.flow.StateFlow

/** The outcome of one platform permission dialog, as the screen reported it. */
data class PermissionResult(
    val fineGranted: Boolean,
    val coarseGranted: Boolean,
    /** `shouldShowRequestPermissionRationale` after the result — false after "deny" twice, or "don't ask again". */
    val canAskAgain: Boolean
)

/**
 * What the location screen needs from whoever drives it. `LocationViewModel` is the
 * production implementation; the navigation host depends only on this.
 */
interface LocationHost {
    val presentation: StateFlow<LocationPresentationModel>
    val viewers: StateFlow<List<Viewer>>

    /** The person asked to start collecting. Only ever called from a tap. */
    fun startCollecting()
    fun stopCollecting()

    /** The screen became visible / left the foreground. Collection follows the screen, not the process. */
    fun screenStarted()
    fun screenStopped()

    /** The app resumed: grants and switches may have changed behind it. */
    fun resumed()

    fun onPermissionResult(result: PermissionResult)
}
