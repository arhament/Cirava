package com.cirava.app.data.place.address

import android.content.Context
import android.location.Geocoder
import android.os.Build
import com.cirava.app.domain.location.Coordinate
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.math.roundToLong

/**
 * A short description of where a position is, for a person who is not at a saved place (2026-11-29, owner's choice:
 * Android's own geocoder). Asked by the **viewer's** phone, through Google Play services: no key, no billing, nothing
 * on Cirava's server. A position this viewer may not see is never asked about, because only drawn people are.
 */
interface AddressResolver {
    /** The parts of the address at [coordinate], or null when the phone cannot say. */
    suspend fun lookUp(coordinate: Coordinate): AddressParts?

    object None : AddressResolver { override suspend fun lookUp(coordinate: Coordinate): AddressParts? = null }
}

/** The few parts Cirava uses. Kept apart from `android.location.Address` so the wording is tested on the JVM. */
data class AddressParts(val street: String?, val area: String?, val city: String?)

/**
 * The words shown: street and area for a precise position; only the area (or city) for an approximate one, which is
 * blurred to a neighbourhood on purpose and must not be turned back into a street.
 */
fun describe(parts: AddressParts, approximate: Boolean): String? {
    val street = parts.street?.trim()?.takeIf { it.isNotEmpty() && !it.equals("Unnamed Road", ignoreCase = true) }
    val area = parts.area?.trim()?.takeIf { it.isNotEmpty() } ?: parts.city?.trim()?.takeIf { it.isNotEmpty() }
    return if (approximate) area
    else listOfNotNull(street, area).distinct().joinToString(", ").takeIf { it.isNotEmpty() }
}

/**
 * One lookup per place, not per update: positions are rounded (about 11 m precise, about 1 km approximate) and the
 * answer kept, so a person who is not moving costs one lookup. At most [capacity] answers, oldest dropped first;
 * an answer of "nothing" is kept too, so a place the phone cannot name is not asked again and again.
 */
class AddressBook(private val resolver: AddressResolver, private val capacity: Int = 128) {
    private val mutex = Mutex()
    private val answers = object : LinkedHashMap<String, String?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>?) = size > capacity
    }
    var lookups = 0
        private set

    suspend fun describe(coordinate: Coordinate, approximate: Boolean): String? {
        val key = keyOf(coordinate, approximate)
        mutex.withLock { if (answers.containsKey(key)) return answers[key] }
        val words = resolver.lookUp(coordinate)?.let { describe(it, approximate) }
        mutex.withLock { lookups++; answers[key] = words }
        return words
    }

    companion object {
        fun keyOf(c: Coordinate, approximate: Boolean): String {
            val scale = if (approximate) 100.0 else 10_000.0
            return (if (approximate) "a:" else "p:") + (c.latitude * scale).roundToLong() + "," + (c.longitude * scale).roundToLong()
        }
    }
}

@Singleton
class AndroidGeocoderAddresses @Inject constructor(@ApplicationContext private val context: Context) : AddressResolver {
    override suspend fun lookUp(coordinate: Coordinate): AddressParts? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(context, Locale.getDefault())
        val address = withTimeoutOrNull(8_000) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) suspendCancellableCoroutine { cont ->
                geocoder.getFromLocation(coordinate.latitude, coordinate.longitude, 1, object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<android.location.Address>) { if (cont.isActive) cont.resume(addresses.firstOrNull()) }
                    override fun onError(errorMessage: String?) { if (cont.isActive) cont.resume(null) }
                })
            } else withContext(Dispatchers.IO) {
                @Suppress("DEPRECATION")
                runCatching { geocoder.getFromLocation(coordinate.latitude, coordinate.longitude, 1)?.firstOrNull() }.getOrNull()
            }
        } ?: return null
        return AddressParts(street = address.thoroughfare, area = address.subLocality, city = address.locality ?: address.subAdminArea)
    }
}
