package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.trust.BlockService
import com.cirava.contract.v1.BlockReasons
import com.cirava.contract.v1.BlockRequest
import com.cirava.contract.v1.BlockResponse
import com.cirava.contract.v1.BlockedPeopleResponse
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.time.Duration
import java.util.UUID

/** Blocking (2026-11-29). Never gated by the terms of use: a person must always be able to protect themselves. */
fun Route.blockRoutes(backend: Backend) {
    val blocks = backend.blocks
    val hub = backend.realtime
    val limiter = backend.rateLimiter
    val writes = RateLimitPolicy("block-write", 60, Duration.ofHours(1))
    val reads = RateLimitPolicy("block-read", 240, Duration.ofMinutes(10), failClosed = false)
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }
    val json = Json { ignoreUnknownKeys = false }

    authenticated(backend.sessions) {
        rateLimited(limiter, writes, bySubject) {
            post("/blocks") {
                val actor = call.actor.accountId
                val request = try {
                    json.decodeFromString(BlockRequest.serializer(), call.receiveText())
                } catch (e: SerializationException) {
                    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", cause = e)
                } catch (e: IllegalArgumentException) {
                    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", cause = e)
                }
                val other = runCatching { UUID.fromString(request.accountId) }.getOrNull()
                    ?: throw ApiException(ErrorCode.NotFound, "There is nobody here by that id.", reason = BlockReasons.BLOCK_TARGET_NOT_FOUND)
                when (val outcome = blocks.block(actor, other)) {
                    is BlockService.Outcome.Blocked -> {
                        // The person no longer sees the blocker's position: the same nudge as an ordinary stop.
                        outcome.endedGrants.forEach { (circleId, recipient) -> hub.publishVisibility(circleId, actor, recipient, "Ended") }
                        call.respond(BlockResponse(other.toString(), blocked = true, stoppedSharingIn = outcome.stoppedSharingIn))
                    }
                    is BlockService.Outcome.Invalid -> throw ApiException(ErrorCode.ValidationFailed, outcome.message, reason = BlockReasons.BLOCK_INVALID)
                    BlockService.Outcome.NotFound -> throw ApiException(ErrorCode.NotFound, "There is nobody here by that id.", reason = BlockReasons.BLOCK_TARGET_NOT_FOUND)
                    BlockService.Outcome.Unblocked -> error("unreachable")
                }
            }
            delete("/blocks/{accountId}") {
                val other = runCatching { UUID.fromString(call.parameters["accountId"]) }.getOrNull()
                    ?: throw ApiException(ErrorCode.NotFound, "There is nobody here by that id.", reason = BlockReasons.BLOCK_TARGET_NOT_FOUND)
                blocks.unblock(call.actor.accountId, other)
                call.respond(BlockResponse(other.toString(), blocked = false))
            }
        }
        rateLimited(limiter, reads, bySubject) {
            get("/blocks") { call.respond(BlockedPeopleResponse(blocks.list(call.actor.accountId))) }
        }
    }
}
