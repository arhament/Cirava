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
 * local.properties). The value is never kept in a variable that outlives the call that
 * needs it and is never logged; the one consumer of the value itself is the Places SDK's
 * initialisation ([withKey]), because Google's Places client takes the key as a string.
 *
 * Absent or blank means the build was made without a key, and the map is not
 * initialised at all — the screen says "Map isn't configured on this build" instead of
 * rendering an unauthenticated grey canvas.
 */
@Singleton
class ManifestMapConfiguration @Inject constructor(
    @param:ApplicationContext private val context: Context
) : MapConfiguration {

    override fun availability(): MapAvailability =
        if (read()?.isNotBlank() == true) MapAvailability.Available else MapAvailability.NotConfigured

    /**
     * Hands the key to one SDK initialisation and to nothing else (Places needs it as a
     * string, Maps reads the manifest itself). The value lives only for the call; it is
     * never returned, stored or logged. Null when the build has no key.
     */
    internal fun <T> withKey(block: (String) -> T): T? = read()?.takeIf { it.isNotBlank() }?.let(block)

    private fun read(): String? {
        val info = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
        return info.metaData?.getString(META_DATA_KEY)
    }

    private companion object {
        const val META_DATA_KEY = "com.google.android.geo.API_KEY"
    }
}
