package com.cirava.app.data.map

import android.content.Context
import android.content.pm.PackageManager
import com.cirava.app.domain.map.MapAvailability
import com.cirava.app.domain.map.MapConfiguration
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads whether a Maps key was injected into the manifest at build time
 * (`com.google.android.geo.API_KEY`, from `MAPS_API_KEY` in the developer's
 * local.properties). The value itself is never read into a variable that outlives this
 * check and is never logged; only its presence matters here.
 *
 * Absent or blank means the build was made without a key, and the map is not
 * initialised at all — the screen says "Map isn't configured on this build" instead of
 * rendering an unauthenticated grey canvas.
 */
@Singleton
class ManifestMapConfiguration @Inject constructor(
    @param:ApplicationContext private val context: Context
) : MapConfiguration {

    override fun availability(): MapAvailability {
        val info = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
        val configured = info.metaData?.getString(META_DATA_KEY)?.isNotBlank() == true
        return if (configured) MapAvailability.Available else MapAvailability.NotConfigured
    }

    private companion object {
        const val META_DATA_KEY = "com.google.android.geo.API_KEY"
    }
}
