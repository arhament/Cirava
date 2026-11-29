package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.accounts.ProfileService
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.contract.v1.PeopleResponse
import com.cirava.contract.v1.PersonDto
import com.cirava.contract.v1.ProfileReasons
import com.cirava.contract.v1.ProfileResponse
import com.cirava.contract.v1.UpdateProfileRequest
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.delete
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.time.Duration

/** Display names (docs/adr/0053): your own, and the names of the people you share a circle with. */
fun Route.profileRoutes(backend: Backend) {
    val profiles = backend.profiles
    val limiter = backend.rateLimiter
    val readPolicy = RateLimitPolicy("profile-read", 240, Duration.ofMinutes(10), failClosed = false)
    val writePolicy = RateLimitPolicy("profile-write", 30, Duration.ofHours(1))
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }
    val json = Json { ignoreUnknownKeys = false }

    authenticated(backend.sessions) {
        route("/account/profile") {
            rateLimited(limiter, readPolicy, bySubject) {
                get {
                    val actor = call.actor.accountId
                    call.respond(ProfileResponse(actor.toString(), profiles.own(actor)))
                }
            }
            rateLimited(limiter, writePolicy, bySubject) {
                put {
                    val actor = call.actor.accountId
                    val request = try {
                        json.decodeFromString(UpdateProfileRequest.serializer(), call.receiveText())
                    } catch (e: SerializationException) {
                        throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", cause = e)
                    } catch (e: IllegalArgumentException) {
                        throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", cause = e)
                    }
                    // Clearing your name is always allowed; setting one is content (terms of use, 2026-11-29).
                    if (!request.displayName.isNullOrBlank()) backend.requireTerms(actor)
                    when (val outcome = profiles.set(actor, request.displayName)) {
                        is ProfileService.Outcome.Ok -> call.respond(ProfileResponse(actor.toString(), outcome.displayName))
                        is ProfileService.Outcome.Invalid -> throw ApiException(ErrorCode.ValidationFailed, outcome.message, reason = ProfileReasons.INVALID_NAME)
                    }
                }
                // Your photo (2026-11-29): the raw picture as the body; the server keeps a re-encoded square.
                put("/photo") {
                    val actor = call.actor.accountId
                    backend.requireTerms(actor)
                    val raw = call.receive<ByteArray>()
                    if (raw.size > com.cirava.backend.accounts.ProfilePhotos.MAX_UPLOAD_BYTES) throw ApiException(ErrorCode.PayloadTooLarge, "That photo is too large.")
                    when (val outcome = profiles.setPhoto(actor, raw)) {
                        is ProfileService.PhotoOutcome.Ok -> call.respond(com.cirava.contract.v1.PhotoResponse(actor.toString(), outcome.version))
                        is ProfileService.PhotoOutcome.Invalid -> throw ApiException(ErrorCode.ValidationFailed, outcome.message, reason = ProfileReasons.INVALID_PHOTO)
                    }
                }
                delete("/photo") {
                    profiles.removePhoto(call.actor.accountId)
                    call.respond(io.ktor.http.HttpStatusCode.NoContent)
                }
            }
        }
        rateLimited(limiter, readPolicy, bySubject) {
            get("/people") {
                val names = profiles.visibleNames(call.actor.accountId)
                val photos = profiles.visiblePhotos(call.actor.accountId)
                call.respond(PeopleResponse(
                    names.map { (id, name) -> PersonDto(id.toString(), name) }.sortedBy { it.accountId },
                    photos.mapKeys { it.key.toString() }
                ))
            }
            // Somebody's photo, for exactly the people who may see their name; anyone else gets "not found".
            get("/people/{accountId}/photo") {
                val subject = runCatching { java.util.UUID.fromString(call.parameters["accountId"]) }.getOrNull()
                    ?: throw ApiException(ErrorCode.NotFound, "There is no photo here.")
                val (version, bytes) = profiles.photo(call.actor.accountId, subject) ?: throw ApiException(ErrorCode.NotFound, "There is no photo here.")
                call.response.header(io.ktor.http.HttpHeaders.ETag, "\"p$version\"")
                call.response.header(io.ktor.http.HttpHeaders.CacheControl, "private, no-store")
                call.respondBytes(bytes, io.ktor.http.ContentType.Image.JPEG)
            }
        }
    }
}
