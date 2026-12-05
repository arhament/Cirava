package com.cirava.app.data.safety

import android.content.Context
import com.cirava.app.R
import com.cirava.app.core.text.UiText
import com.cirava.app.core.text.res
import com.cirava.app.core.text.resolve
import com.cirava.app.data.automation.PlaceGeofenceWatcher
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.MessagingOutcome
import com.cirava.app.domain.messaging.SendResult
import com.cirava.app.domain.messaging.service.MessagingService
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceOccupancy
import com.cirava.app.domain.place.PlaceRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One tap: "I'm at Home" (or just "I'm here and okay") into the circle's chat (5 Dec 2026,
 * `docs/product/cirava-vs-life360.md` gap 4).
 *
 * A check-in on Cirava used to mean only the timed kind, "check on me if I'm not back by ten". The everyday
 * kind, letting family know you got somewhere, had no button: people typed it. This is that button.
 *
 * ### What it sends, and what it does not
 *
 * A chat message, through the messaging system everything else uses, so it is delivered, queued offline and
 * retried like any message and can be answered. It names a saved place only when this phone has *watched*
 * itself arrive there (`PlaceGeofenceWatcher`, which never reconstructs a position it did not see); otherwise
 * it says no place at all. It never puts a coordinate in the text and never turns on location sharing: a
 * person who wants the circle to see where they are shares that separately, where it can be stopped.
 */
@Singleton
class ImHereCheckIn @Inject constructor(
    @ApplicationContext private val context: Context,
    private val messaging: MessagingService,
    private val places: PlaceRepository,
    private val geofence: PlaceGeofenceWatcher
) {
    sealed interface Outcome {
        /** Posted (or queued to post) to the chat. [text] is exactly what the circle sees. */
        data class Posted(val text: String) : Outcome
        data object Failed : Outcome
    }

    suspend fun post(me: AccountId, circle: CircleId): Outcome {
        val inside = runCatching { places.observePlacesFor(me).first() }.getOrDefault(emptyList())
        val text = message(placeHere(inside, geofence.known)).resolve(context)
        val conversation = when (val opened = messaging.openCircleConversation(me, circle)) {
            is MessagingOutcome.Ok -> opened.value
            is MessagingOutcome.Err -> return Outcome.Failed
        }
        return when (val sent = messaging.send(me, conversation.id, text)) {
            is MessagingOutcome.Ok -> if (sent.value is SendResult.Failed) Outcome.Failed else Outcome.Posted(text)
            is MessagingOutcome.Err -> Outcome.Failed
        }
    }

    companion object {
        /**
         * The saved place this phone has watched itself arrive at, if any. When more than one holds (a place
         * inside another), a named kind (Home, School, Work) is preferred, then the first by name.
         */
        fun placeHere(mine: List<Place>, occupancy: Map<PlaceId, PlaceOccupancy>): Place? =
            mine.filter { occupancy[it.id] == PlaceOccupancy.Inside }
                .sortedWith(compareBy<Place>({ !it.kind.isSingular }, { it.name }))
                .firstOrNull()

        fun message(place: Place?): UiText =
            if (place == null) res(R.string.im_here_message_no_place) else res(R.string.im_here_message_at_place, place.name)
    }
}
