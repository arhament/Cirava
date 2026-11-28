package com.cirava.app.data.place.search

import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.data.location.cloud.DeviceSituationSource
import com.cirava.app.data.map.ManifestMapConfiguration
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.location.cloud.BatteryBand
import com.cirava.app.domain.location.cloud.UploadSituation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import com.cirava.app.domain.map.MapAvailability
import com.cirava.app.domain.place.search.PlaceSearchOutcome
import com.cirava.app.domain.place.search.PlaceSearchQuery
import com.cirava.app.domain.place.search.PlaceSearchSessionToken
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * **Live integration test: needs a real Maps key in `local.properties`**, and it spends
 * real quota — one autocomplete and one details request per run, in one billing session.
 * Skipped (assumption) on a build without a key.
 *
 * Proves the Places SDK (New) path end to end on the device: the SDK initialises with
 * the manifest key, Google answers a real query, and the adapter reduces the answer to
 * Cirava's four modelled fields. Nothing is printed except counts and lengths — no
 * coordinate, no address, no place id.
 */
class GooglePlacesLiveTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    /** This test is about the provider, not about power: the network is simply reported as present. */
    private object Online : DeviceSituationSource {
        override val networkAvailable: StateFlow<Boolean> = MutableStateFlow(true)
        override fun battery() = BatteryBand.Normal
        override fun powerSave() = false
        override fun situation(account: AccountId, precision: LocationPrecision, foreground: Boolean): Flow<UploadSituation> =
            flowOf(UploadSituation(precision, false, BatteryBand.Normal, false, false, true, true))
    }

    @Test
    fun aRealQueryReachesGoogleAndComesBackAsCiravaFields(): Unit = runBlocking {
        val configuration = ManifestMapConfiguration(context.applicationContext)
        assumeTrue(
            "a real Maps key must be configured in local.properties for the live gate",
            configuration.availability() == MapAvailability.Available
        )
        val source = GooglePlacesDataSource(context.applicationContext, configuration, Online)
        val session = PlaceSearchSessionToken.generate()

        val predictions = source.autocomplete(PlaceSearchQuery("school", null), session)
        assertTrue("autocomplete failed: $predictions", predictions is PlaceSearchOutcome.Ok)
        val results = (predictions as PlaceSearchOutcome.Ok).value
        assertTrue("Google returned no prediction for a generic query", results.isNotEmpty())
        assertTrue("a prediction must carry text to show", results.all { it.primaryText.isNotBlank() })
        assertTrue("a prediction must carry a provider id", results.all { it.ref.value.isNotBlank() })
        println("CIRAVA-LIVE places autocomplete predictions=" + results.size)

        // The same session pays for the details of the chosen one, as the coordinator would.
        val details = source.details(results.first(), session)
        assertTrue("details failed: $details", details is PlaceSearchOutcome.Ok)
        val place = (details as PlaceSearchOutcome.Ok).value
        assertEquals("the name is the chosen suggestion's text", results.first().primaryText, place.name)
        assertTrue(place.ref.value.isNotBlank())
        assertNotNull(place.coordinate)
        assertTrue("a real coordinate, not the null island", place.coordinate.latitude != 0.0 || place.coordinate.longitude != 0.0)
        assertTrue("latitude must be a real latitude", place.coordinate.latitude in -90.0..90.0)
        println(
            "CIRAVA-LIVE places details name=" + place.name.length + "ch address=" +
                (place.formattedAddress?.length ?: 0) + "ch attributions=" + place.attributions.size
        )
        // Only the three Essentials fields were requested; nothing else can arrive to be stored or billed higher.
        assertEquals(3, GooglePlacesDataSource.FIELDS.size)
    }
}
