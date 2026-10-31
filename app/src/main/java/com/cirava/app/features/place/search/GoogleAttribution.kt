package com.cirava.app.features.place.search

import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import com.google.android.libraries.places.R as PlacesR

/**
 * Google's own "Powered by Google" mark, from the Places SDK's resources — required
 * wherever Places data is shown off a Google map (the search results and the details
 * card). The only other file that references the Places SDK is the data-source adapter;
 * this one touches resources, not types, and exists so no screen imports the vendor.
 */
@Composable
fun PoweredByGoogle(modifier: Modifier = Modifier) {
    val dark = isSystemInDarkTheme()
    Image(
        painter = painterResource(if (dark) PlacesR.drawable.places_powered_by_google_dark else PlacesR.drawable.places_powered_by_google_light),
        contentDescription = stringResource(R.string.google_attribution_powered_by_google),
        modifier = modifier
    )
}
