package com.cirava.app.core.navigation

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.cirava.app.R
import com.cirava.app.domain.location.Coordinate
import java.net.URLEncoder
import java.util.Locale

/**
 * Turn-by-turn directions from wherever the phone is now, by handing the destination to the phone's
 * maps app (2026-11-23).
 *
 * "Route here" and every Navigate button used to plan the route through Cirava's backend, which asks
 * Google's Routes API — a paid service the production server has no key for. Every request answered
 * 503 and the buttons did nothing useful. A maps app already does live, rerouting, voice turn-by-turn
 * from the current GPS position, at no cost to anybody, and asks for its own location permission; so
 * Cirava gives it the destination and nothing else. No position of the person leaves through this.
 *
 * Tried in order, so it works on a phone with Google Maps, with another maps app, or with neither:
 * Google Maps' own navigation, then any app that understands a `geo:` address, then the browser.
 */
object ExternalDirections {

    data class Candidate(val uri: String, val packageName: String?)

    const val GOOGLE_MAPS = "com.google.android.apps.maps"

    fun candidates(destination: Coordinate, label: String?): List<Candidate> {
        // Always a dot for the decimal point: a phone in a comma-decimal language must not send
        // "31,52" to an app that reads it as two numbers.
        val lat = String.format(Locale.US, "%.6f", destination.latitude)
        val lng = String.format(Locale.US, "%.6f", destination.longitude)
        val name = label?.trim()?.takeIf { it.isNotEmpty() }?.let { "(" + encode(it) + ")" }.orEmpty()
        return listOf(
            Candidate("google.navigation:q=$lat,$lng&mode=d", GOOGLE_MAPS),
            Candidate("geo:$lat,$lng?q=$lat,$lng$name", null),
            Candidate("https://www.google.com/maps/dir/?api=1&destination=$lat,$lng&travelmode=driving", null)
        )
    }

    /** Opens the first that something on the phone can handle. False when nothing could. */
    fun open(context: Context, destination: Coordinate, label: String?): Boolean {
        for (c in candidates(destination, label)) {
            val intent = Intent(Intent.ACTION_VIEW, c.uri.toUri()).apply {
                c.packageName?.let(::setPackage)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(intent)
                return true
            } catch (e: ActivityNotFoundException) {
                continue
            } catch (e: SecurityException) {
                continue
            }
        }
        return false
    }

    private fun encode(text: String): String = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
}

/** [ExternalDirections.open], saying so when the phone has nothing that can give directions. */
@Composable
fun rememberOpenDirections(): (Coordinate, String?) -> Unit {
    val context = LocalContext.current
    val noApp = androidx.compose.ui.res.stringResource(R.string.directions_no_app)
    return remember(context, noApp) {
        { destination, label ->
            if (!ExternalDirections.open(context, destination, label)) {
                Toast.makeText(context, noApp, Toast.LENGTH_LONG).show()
            }
        }
    }
}
