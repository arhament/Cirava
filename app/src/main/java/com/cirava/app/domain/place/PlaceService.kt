package com.cirava.app.domain.place

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import java.time.Clock
import java.util.UUID
import javax.inject.Inject

/**
 * Every change to a place goes through here, so the ownership rule is applied in one
 * place and every refusal carries its reason. There is no role: a place belongs to the
 * person who made it, full stop.
 */
class PlaceService @Inject constructor(
    private val repository: PlaceRepository,
    private val clock: Clock
) {

    suspend fun create(actor: AccountId, name: String, coordinate: Coordinate, address: String? = null): PlaceOutcome<Place> {
        val trimmed = name.trim()
        if (!Place.isValidName(trimmed)) return PlaceOutcome.Err(PlaceError.InvalidInput("Give the place a name of up to ${Place.MAX_NAME_LENGTH} characters."))
        val cleanAddress = address?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanAddress != null && cleanAddress.length > Place.MAX_ADDRESS_LENGTH) {
            return PlaceOutcome.Err(PlaceError.InvalidInput("Keep the address under ${Place.MAX_ADDRESS_LENGTH} characters."))
        }
        val now = clock.instant()
        val place = Place(
            id = PlaceId(UUID.randomUUID().toString()),
            owner = actor,
            scope = PlaceScope.Private,
            name = trimmed,
            coordinate = coordinate,
            address = cleanAddress,
            source = PlaceSource.UserCreated,
            createdAt = now,
            updatedAt = now
        )
        return store { repository.savePlace(place); place }
    }

    suspend fun rename(actor: AccountId, id: PlaceId, name: String): PlaceOutcome<Place> = edit(actor, id) { place ->
        val trimmed = name.trim()
        if (!Place.isValidName(trimmed)) return PlaceOutcome.Err(PlaceError.InvalidInput("Give the place a name of up to ${Place.MAX_NAME_LENGTH} characters."))
        place.copy(name = trimmed)
    }

    suspend fun move(actor: AccountId, id: PlaceId, coordinate: Coordinate): PlaceOutcome<Place> =
        edit(actor, id) { it.copy(coordinate = coordinate, address = null) }

    suspend fun delete(actor: AccountId, id: PlaceId): PlaceOutcome<Unit> {
        val place = repository.getPlace(id) ?: return PlaceOutcome.Err(PlaceError.NotFound)
        if (!PlaceVisibility.canEdit(actor, place)) return PlaceOutcome.Err(PlaceError.NotOwner)
        return store { repository.deletePlace(id) }
    }

    /** What [subject] may see. The only route from "all places" to "these places". */
    fun visibleTo(subject: AccountId, places: List<Place>): List<Place> = places.filter { PlaceVisibility.canView(subject, it) }

    private suspend inline fun edit(actor: AccountId, id: PlaceId, change: (Place) -> Place): PlaceOutcome<Place> {
        val place = repository.getPlace(id) ?: return PlaceOutcome.Err(PlaceError.NotFound)
        if (!PlaceVisibility.canEdit(actor, place)) return PlaceOutcome.Err(PlaceError.NotOwner)
        val updated = change(place).copy(updatedAt = clock.instant())
        return store { repository.savePlace(updated); updated }
    }

    private suspend inline fun <T> store(operation: () -> T): PlaceOutcome<T> = try {
        PlaceOutcome.Ok(operation())
    } catch (_: PlaceStorageException) {
        PlaceOutcome.Err(PlaceError.StorageUnavailable)
    }
}
